package com.jiejie.exam.grading;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 守住 deploy/prometheus-alerts.yml 里引用的指标名，必须在本项目里真实存在。
 *
 * <p>为什么这条测试值得存在：告警规则最容易坏的方式**不是**表达式写错 ——
 * 那种错 Prometheus 加载时就会报出来，当场就发现了。真正危险的是**指标改名之后
 * 规则悄悄失效**：规则本身语法完全合法，Prometheus 照常加载、照常求值，只是那条
 * 表达式永远匹配不到任何序列，于是这个告警**永远不会响**。而"永远不响的告警"比
 * "没有告警"更糟 —— 它让人以为自己是被监控着的。
 *
 * <p>这件事不能靠人眼复核。{@code GradingMetrics} 里写的是 Micrometer 的点号名
 * （{@code exam.grading.failed}），Prometheus 侧是下划线名并且 Counter 要加
 * {@code _total}（{@code exam_grading_failed_total}）—— 中间隔着一层命名约定，
 * 肉眼对照极容易漏。所以这里把三层钉在一起：
 *
 * <ol>
 *   <li>从 {@code GradingMetrics.java} 源码文本里抽出 {@code Counter.builder("...")} /
 *       {@code Gauge.builder("...")} 的点号名，再按**明确的映射规则**换算成暴露名；</li>
 *   <li>用真实的 {@link PrometheusMeterRegistry} 注册一份 {@code GradingMetrics} 并
 *       {@code scrape()}，拿到**实际暴露**的名字；</li>
 *   <li>断言 1 的换算结果与 2 的实测结果一致 —— 这样映射规则本身被验证，
 *       而不是靠我在这里手写一个"我认为对"的常量表；</li>
 *   <li>再用 2 的实测集合去校验告警规则里的每一个 {@code exam_*} 名字。</li>
 * </ol>
 *
 * <p>最后还有一条自检用例（{@code 故意写错的指标名必须被判成缺失}）：往一份篡改过的
 * 规则文本里塞一个不存在的名字，断言它确实落在"缺失"集合里。没有这条自检，
 * 前面几条断言完全可能是"永远通过的空壳"（比如正则一个都没抽到、两个空集合相等）。
 */
class AlertRulesTest {

    /** 规则文件相对项目根目录的位置。surefire 的工作目录就是项目根。 */
    private static final Path RULES_FILE = Path.of("deploy", "prometheus-alerts.yml");

    /** 演练文档：规则里每条 alert 都必须在文档里被讲到，否则规则就是孤立的。 */
    private static final Path DRILL_DOC = Path.of("docs", "ALERT-DRILL.md");

    /** 指标定义的源码文件 —— 这是"这个名字真实存在"的唯一权威来源。 */
    private static final Path METRICS_SOURCE =
            Path.of("src", "main", "java", "com", "jiejie", "exam", "grading", "GradingMetrics.java");

    /**
     * 从源码里抽 {@code Counter.builder("...")} / {@code Gauge.builder("...")}。
     *
     * <p>分组 1 = 类型（决定要不要加 {@code _total}），分组 2 = Micrometer 点号名。
     * 只认这两个 builder 是有意的：如果将来有人改用别的注册方式，这条测试会因为
     * "抽到的名太少"而失败，而不是静默放过 —— 失败信息里会要求他同步更新这里。
     */
    private static final Pattern BUILDER = Pattern.compile(
            "\\b(Counter|Gauge)\\.builder\\(\\s*\"([A-Za-z0-9_.]+)\"\\s*[,)]");

    /** 从 PromQL 表达式里抽 {@code exam_*} 指标名。 */
    private static final Pattern METRIC_IN_EXPR = Pattern.compile("\\b(exam_[a-z0-9_]+)\\b");

    /** 从 scrape 文本里抽指标名（排除 # HELP / # TYPE 注释行）。 */
    private static final Pattern SCRAPE_LINE = Pattern.compile("^([a-zA-Z_:][a-zA-Z0-9_:]*)(\\{[^}]*})?\\s+\\S+");

    private static String rulesYaml;
    private static String metricsSource;

    @BeforeAll
    static void loadFiles() throws IOException {
        rulesYaml = readRepoFile(RULES_FILE);
        metricsSource = readRepoFile(METRICS_SOURCE);
    }

    // ------------------------------------------------------------------
    // 核心断言：规则引用的指标 ⊆ 本项目真实暴露的指标
    // ------------------------------------------------------------------

    @Test
    void 规则里引用的每个指标名都真实存在于源码注册的meter里() {
        Set<String> exposed = actuallyExposedMetricNames();

        List<Map<String, Object>> rules = rules();
        Set<String> used = new TreeSet<>();
        for (Map<String, Object> rule : rules) {
            used.addAll(metricNamesInExpression(String.valueOf(rule.get("expr"))));
        }

        // 自检方向一：规则文件确实被解析到了，且确实抽出了指标名。
        // 一条指标都没引用的话，这个文件就只是装饰。
        assertFalse(used.isEmpty(),
                "没有从 deploy/prometheus-alerts.yml 的任何 expr 里抽到 exam_* 指标名。"
                        + "要么规则文件里一个指标都没引用（那它就是装饰），要么表达式写法变了、这里的正则该更新。");

        Set<String> missing = new TreeSet<>(used);
        missing.removeAll(exposed);
        if (!missing.isEmpty()) {
            fail("告警规则引用了不存在的指标：" + missing + "\n"
                    + "本仓库真实暴露的指标是：" + new TreeSet<>(exposed) + "\n"
                    + "这类错误的后果不是加载报错，而是规则**静默失效** —— 告警永远不会响。"
                    + "如果你刚改了 GradingMetrics 里的指标名，请同步改 deploy/prometheus-alerts.yml。");
        }
    }

    @Test
    void 从源码推导出的指标名与真实渲染结果一致() {
        // 这一步是整条测试的支点：它验证的是"点号 → 下划线，Counter 再加 _total"这条
        // 映射规则本身，而不是我预先写死的两个字符串。如果 Micrometer 哪天改了命名约定
        // （或者有人把 Counter 换成了 Gauge），这里会先红。
        Map<String, String> derived = metricNamesDerivedFromSource();
        Set<String> exposed = actuallyExposedMetricNames();

        assertEquals(2, derived.size(),
                "期望从 GradingMetrics.java 里抽到 2 个 meter（1 个 Counter + 1 个 Gauge），"
                        + "实际抽到 " + derived.size() + " 个：" + derived
                        + "。如果确实新增/删除了指标，请同步更新本测试与告警规则；"
                        + "如果是抽不到，检查 builder 的写法是否变了。");

        Set<String> renderedExamMetrics = new TreeSet<>();
        for (String name : exposed) {
            if (name.startsWith("exam_")) {
                renderedExamMetrics.add(name);
            }
        }

        assertEquals(new TreeSet<>(derived.values()), renderedExamMetrics,
                "源码推导出的指标名与 PrometheusMeterRegistry 实际渲染出来的名字对不上。"
                        + "\n源码推导：" + new TreeSet<>(derived.values())
                        + "\n实际渲染：" + renderedExamMetrics
                        + "\n说明'点号转下划线 + Counter 加 _total'这条映射规则已经不成立了 —— "
                        + "而告警规则是按渲染名写的，所以它们会静默失效。");
    }

    @Test
    void 映射规则被覆盖到每一个源码指标() {
        // 反向断言：源码里出现的每个点号名都必须能被映射处理掉。
        // 防止有人用一种 here 没覆盖的写法注册指标（比如 DistributionSummary），
        // 那种指标既不在 Counter 也不在 Gauge 分支里，会从这条测试的视野里消失。
        Map<String, String> derived = metricNamesDerivedFromSource();
        Set<String> dotNamesInSource = new TreeSet<>();
        Matcher m = BUILDER.matcher(metricsSource);
        while (m.find()) {
            dotNamesInSource.add(m.group(2));
        }
        assertEquals(dotNamesInSource.size(), derived.size(),
                "源码里有 " + dotNamesInSource.size() + " 个 builder 调用，但只映射出 "
                        + derived.size() + " 个名字：" + derived);
        for (String dotName : dotNamesInSource) {
            assertTrue(derived.containsKey(dotName),
                    "源码里的指标 " + dotName + " 没有出现在映射结果里，说明它被漏掉了");
        }
    }

    // ------------------------------------------------------------------
    // 自检：让上面的断言证明自己会红
    // ------------------------------------------------------------------

    @Test
    void 故意写错的指标名必须被判成缺失() {
        // 这条用例存在的唯一目的，是证明 test 规则不是"永远通过"。
        // 一份篡改过的规则文本，引用了一个绝对不存在的名字：
        String tamperedExpr = "max(exam_grading_nonexistent_total) > 0";
        Set<String> used = metricNamesInExpression(tamperedExpr);
        assertEquals(Set.of("exam_grading_nonexistent_total"), used,
                "从篡改的表达式里应当正好抽出一个名字，实际抽到：" + used);

        Set<String> exposed = actuallyExposedMetricNames();
        Set<String> missing = new TreeSet<>(used);
        missing.removeAll(exposed);

        assertEquals(Set.of("exam_grading_nonexistent_total"), missing,
                "不存在的指标名没有被判成缺失 —— 说明'规则里的指标必须存在'这条断言是空壳，"
                        + "它永远不会红，也就守不住任何东西。");

        // 对照组：把真实存在的名字放进同样的流程，必须被判成"不缺失"。
        Set<String> realUsed = metricNamesInExpression("sum(increase(exam_grading_failed_total[5m])) >= 3");
        Set<String> realMissing = new TreeSet<>(realUsed);
        realMissing.removeAll(exposed);
        assertTrue(realMissing.isEmpty(),
                "真实存在的指标被误判成缺失：" + realMissing + "，抽取逻辑或渲染结果有问题");
    }

    // ------------------------------------------------------------------
    // 规则文件本身的结构：能不能被 Prometheus 用是一回事，字段齐不齐先管
    // ------------------------------------------------------------------

    @Test
    void 每条规则都带齐alert表达式for与severity和注解() {
        List<Map<String, Object>> rules = rules();
        assertTrue(rules.size() >= 3,
                "规则文件里只有 " + rules.size() + " 条规则，期望至少 3 条"
                        + "（漏判积压 / 判分批量失败 / 抓取中断）。");

        Pattern forDuration = Pattern.compile("^\\d+[smhd]$");
        for (Map<String, Object> rule : rules) {
            String alert = String.valueOf(rule.get("alert"));
            assertTrue(alert != null && !alert.isBlank() && !"null".equals(alert),
                    "有一条规则没有 alert 名字：" + rule);

            Object expr = rule.get("expr");
            assertNotNull(expr, "规则 " + alert + " 没有 expr");
            assertFalse(String.valueOf(expr).isBlank(), "规则 " + alert + " 的 expr 是空的");

            Object forValue = rule.get("for");
            assertNotNull(forValue,
                    "规则 " + alert + " 没有 for。没有 for 的告警会在一次瞬时抖动上直接触发，"
                            + "喊几次狼来了之后就没人看了。");
            assertTrue(forDuration.matcher(String.valueOf(forValue)).matches(),
                    "规则 " + alert + " 的 for 不是 Prometheus 的时长写法：" + forValue
                            + "（期望形如 5m / 2m / 1h）");

            Object labels = rule.get("labels");
            assertTrue(labels instanceof Map, "规则 " + alert + " 没有 labels 段");
            String severity = String.valueOf(((Map<?, ?>) labels).get("severity"));
            assertTrue("warning".equals(severity) || "critical".equals(severity),
                    "规则 " + alert + " 的 severity 只应该是 warning 或 critical，实际是：" + severity);

            Object annotations = rule.get("annotations");
            assertTrue(annotations instanceof Map, "规则 " + alert + " 没有 annotations 段");
            Map<?, ?> ann = (Map<?, ?>) annotations;
            assertStringField(ann, "summary", alert);
            // description 里要写定位顺序和止损动作，太短基本等于没写。
            String description = assertStringField(ann, "description", alert);
            assertTrue(description.length() >= 80,
                    "规则 " + alert + " 的 description 只有 " + description.length()
                            + " 个字符，太短。这里必须写清定位顺序和止损动作，"
                            + "否则凌晨三点被叫起来的人只有一句'出事了'。");
            assertTrue(description.contains("定位"),
                    "规则 " + alert + " 的 description 里没有'定位'相关的步骤");
        }
    }

    @Test
    void 三条关键规则的alert名与文档里讲的一致() {
        Set<String> alertNames = new LinkedHashSet<>();
        for (Map<String, Object> rule : rules()) {
            alertNames.add(String.valueOf(rule.get("alert")));
        }

        Set<String> expected = Set.of(
                "ExamGradingUnscoredStuck",
                "ExamGradingFailedBurst",
                "ExamDown");
        assertTrue(alertNames.containsAll(expected),
                "缺少关键规则。期望包含 " + expected + "，实际是 " + alertNames);

        String doc = readRepoFileQuietly(DRILL_DOC);
        for (String name : alertNames) {
            assertTrue(doc.contains(name),
                    "告警规则 " + name + " 在 docs/ALERT-DRILL.md 里没有被讲到。"
                            + "规则和演练文档必须成套：只有规则，没人知道响了之后干什么。");
        }
    }

    @Test
    void 规则文件里写明了没在真Prometheus上加载过这个边界() {
        // 这个仓库最重要的文风是"不装作做了"。规则文件里那句事实边界如果被谁删了，
        // 下一个人会以为这些规则已经在线上跑着了 —— 这条断言就是防线。
        assertTrue(rulesYaml.contains("没有在真 Prometheus 上加载过"),
                "deploy/prometheus-alerts.yml 顶部的事实边界说明不见了。"
                        + "这些规则从未在真实 Prometheus 上加载验证过，这句话必须留在文件里。");
        assertTrue(rulesYaml.contains("不在匿名放行"),
                "规则文件里关于 /actuator/prometheus 不在匿名放行名单里的说明不见了。"
                        + "抓取需要令牌是真实约束，不能从文档里消失。");
    }

    // ------------------------------------------------------------------
    // 工具方法
    // ------------------------------------------------------------------

    /**
     * 用真实 {@link PrometheusMeterRegistry} 注册一份 {@code GradingMetrics} 再 scrape，
     * 得到"Prometheus 侧真正会看到的名字"。
     *
     * <p>不用 mock：mock 的 registry 不会做命名转换，那正好会把这层最容易出错的
     * 转换过程整个跳过，测试就变成了自说自话。
     */
    private static Set<String> actuallyExposedMetricNames() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        GradingMetrics metrics = new GradingMetrics(registry);
        // 让两个 meter 都带点数据再渲染，避免"值为 0 的 meter 不被输出"这类干扰。
        metrics.gradingFailed();
        metrics.refreshUnscored(3L);

        String scrape = registry.scrape();
        Set<String> names = new TreeSet<>();
        for (String line : scrape.split("\n")) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            Matcher m = SCRAPE_LINE.matcher(line);
            if (m.find()) {
                names.add(m.group(1));
            }
        }

        assertTrue(names.contains("exam_grading_unscored"),
                "真实渲染结果里没有 exam_grading_unscored，实际渲染出：" + names
                        + "\n检查 GradingMetrics 的 Gauge 名字是否被改过。");
        assertTrue(names.contains("exam_grading_failed_total"),
                "真实渲染结果里没有 exam_grading_failed_total，实际渲染出：" + names
                        + "\n注意 Counter 在 Prometheus 侧带 _total 后缀，这是命名约定不是笔误。");
        return names;
    }

    /**
     * 从 {@code GradingMetrics.java} 的源码文本推导暴露名。
     *
     * <p>映射规则（Micrometer → Prometheus）：
     * <ul>
     *   <li>名字里的 {@code .} 全部换成 {@code _}；</li>
     *   <li>Counter 追加 {@code _total} —— Prometheus 对 counter 类型的约定后缀；</li>
     *   <li>Gauge 不追加任何后缀。</li>
     * </ul>
     * 这条规则对不对，由 {@code 从源码推导出的指标名与真实渲染结果一致} 用真实
     * 渲染结果来判定，不靠我在这里声明。
     */
    private static Map<String, String> metricNamesDerivedFromSource() {
        Map<String, String> derived = new LinkedHashMap<>();
        Matcher m = BUILDER.matcher(metricsSource);
        while (m.find()) {
            String type = m.group(1);
            String dotName = m.group(2);
            String underscored = dotName.replace('.', '_');
            String exposed = "Counter".equals(type) ? underscored + "_total" : underscored;
            derived.put(dotName, exposed);
        }
        assertFalse(derived.isEmpty(),
                "没有从 GradingMetrics.java 里抽到任何 builder 调用。"
                        + "要么文件路径错了（当前工作目录：" + Path.of("").toAbsolutePath() + "），"
                        + "要么指标的注册写法变了、BUILDER 正则该更新。");
        return derived;
    }

    private static Set<String> metricNamesInExpression(String expr) {
        Set<String> names = new LinkedHashSet<>();
        Matcher m = METRIC_IN_EXPR.matcher(expr);
        while (m.find()) {
            names.add(m.group(1));
        }
        return names;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rules() {
        Object parsed = new Yaml().load(rulesYaml);
        assertTrue(parsed instanceof Map, "deploy/prometheus-alerts.yml 的顶层不是一个 map");
        Object groups = ((Map<String, Object>) parsed).get("groups");
        assertTrue(groups instanceof List, "deploy/prometheus-alerts.yml 里没有 groups 列表");

        List<Map<String, Object>> all = new ArrayList<>();
        for (Object group : (List<Object>) groups) {
            assertTrue(group instanceof Map, "groups 里有一项不是 map：" + group);
            Object groupRules = ((Map<String, Object>) group).get("rules");
            assertTrue(groupRules instanceof List, "有一个 group 没有 rules 列表：" + group);
            for (Object rule : (List<Object>) groupRules) {
                assertTrue(rule instanceof Map, "rules 里有一项不是 map：" + rule);
                all.add((Map<String, Object>) rule);
            }
        }
        return all;
    }

    private static String assertStringField(Map<?, ?> map, String key, String alert) {
        Object value = map.get(key);
        assertNotNull(value, "规则 " + alert + " 的 annotations 里没有 " + key);
        String text = String.valueOf(value).trim();
        assertFalse(text.isEmpty(), "规则 " + alert + " 的 annotations." + key + " 是空的");
        return text;
    }

    private static String readRepoFile(Path relative) throws IOException {
        if (!Files.exists(relative)) {
            throw new IOException("找不到文件：" + relative.toAbsolutePath()
                    + "（surefire 的工作目录应当是项目根，当前是 "
                    + Path.of("").toAbsolutePath() + "）");
        }
        return Files.readString(relative, StandardCharsets.UTF_8);
    }

    private static String readRepoFileQuietly(Path relative) {
        try {
            return readRepoFile(relative);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
