package com.jiejie.exam.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.jiejie.exam.domain.dto.ExamScoreStats;
import com.jiejie.exam.domain.dto.QuestionAccuracy;
import com.jiejie.exam.domain.dto.ScoreBucket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 成绩统计缓存 —— 两级：本地 Caffeine（L1）+ Redis（L2）。
 *
 * <p>它是 {@link PaperCache} 的姊妹类，但两者面对的数据性质相反，所以有四处<b>故意</b>不同：
 *
 * <ol>
 *   <li><b>靠主动失效，不靠 TTL 保新鲜</b>。卷面发布后就不变了，等它过期没有代价；
 *       成绩统计在一场考试判分期间<b>一直在变</b>，只靠 TTL 就意味着老师看到的永远是
 *       一个 TTL 之前的数。所以判分成功的那一处（{@code GradingService}）就调
 *       {@link #evict} 把三类统计一起清掉，TTL 只是兜底（比如 evict 时 Redis 恰好连不上）。</li>
 *   <li><b>L1 只有 10 秒</b>。{@code evict} 只清得掉<b>本实例</b>的 L1；别的实例判完分，
 *       本进程收不到通知，只能等 L1 自己过期。10 秒是「跨实例最坏陈旧窗口」的上界，
 *       比卷面缓存的 30 秒更短 —— 分数比卷面更新得勤。</li>
 *   <li><b>不抢重建锁</b>。卷面重建要查好几张表、再组一次卷，击穿一次的代价很大；
 *       统计只是几条聚合 SQL。而且它 miss 的时刻往往是「刚判完一批分、一堆请求同时来」，
 *       这时候让它们各自查一次库，比排队等锁更快，也不会把 Redis 变成串行瓶颈。
 *       代价是击穿瞬间可能多打几条相同的 SQL，这是明确接受的取舍，不是遗漏。</li>
 *   <li><b>不需要空值哨兵</b>。统计查询一定返回一个对象或一个列表，「查不到」这个状态
 *       在语义上不存在 —— 不存在的 examId 在更前面就被归属校验挡掉（403），
 *       根本走不到缓存。所以这里没有 {@code __NULL__} 那套穿透防护。
 *       但要小心另一件事：本类里 {@code null} <b>只</b>表示「未缓存」，不能拿它表示
 *       「结果为空」—— 空结果就是合法的 {@code []} 或 total=0 的对象，要正常存下来，
 *       否则刚开考那段时间每次刷新都会打库。</li>
 * </ol>
 *
 * <p>还有一个<b>不</b>缓存的东西：交卷进度。它是学生的实时行为（正在答题的人数每几秒就变），
 * 缓存它等于让老师盯着一个不动的进度条；而且它的变化主要由定时收卷任务推动，
 * 那里没有请求线程可以挂失效调用。所以进度永远直查库，代价是三条走索引的 count。
 */
@Component
public class StatsCache {

    private static final Logger log = LoggerFactory.getLogger(StatsCache.class);

    /**
     * 三种统计各自一个 key 前缀，而不是塞进一个 map。
     * 它们体量、刷新节奏都不同，本来就该各自过期；更实际的原因是 evict 必须能把
     * 「这场考试的统计」一次清干净，分散的 key 会让「漏删一个」变成很容易犯的错。
     */
    static final String OVERVIEW_PREFIX = "exam:stats:overview:";
    static final String DISTRIBUTION_PREFIX = "exam:stats:distribution:";
    static final String ACCURACY_PREFIX = "exam:stats:accuracy:";

    private static final List<String> ALL_PREFIXES =
            List.of(OVERVIEW_PREFIX, DISTRIBUTION_PREFIX, ACCURACY_PREFIX);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    /** L1：key 直接用完整的 Redis key，省掉一层「前缀/类型」到 key 的换算 */
    private final Cache<String, Object> local;

    private final long baseTtlSeconds;
    private final double jitterRatio;

    /**
     * 只保留这一个构造函数。多个构造函数且都没标 {@code @Autowired} 时，
     * Spring 会去找默认构造函数，找不到就启动失败，参见 {@link PaperCache} 里同一处注释。
     */
    public StatsCache(StringRedisTemplate redis,
                      ObjectMapper objectMapper,
                      @Value("${exam.cache.stats-ttl-seconds:60}") long baseTtlSeconds,
                      @Value("${exam.cache.jitter-ratio:0.2}") double jitterRatio,
                      @Value("${exam.cache.stats-local-ttl-seconds:10}") long localTtlSeconds,
                      @Value("${exam.cache.stats-local-max-size:200}") long localMaxSize) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.baseTtlSeconds = baseTtlSeconds;
        this.jitterRatio = jitterRatio;
        // maximumSize 必须有：考试 id 会一直增长，没有上界的本地缓存等于内存泄漏
        this.local = Caffeine.newBuilder()
                .maximumSize(localMaxSize)
                .expireAfterWrite(Duration.ofSeconds(localTtlSeconds))
                .build();
    }

    /** 成绩概览。返回 null 表示没缓存，调用方要自己查库并回填 */
    public ExamScoreStats getOverview(Long examId) {
        return get(OVERVIEW_PREFIX, examId, new TypeReference<ExamScoreStats>() {
        });
    }

    public void putOverview(Long examId, ExamScoreStats stats) {
        put(OVERVIEW_PREFIX, examId, stats);
    }

    public List<ScoreBucket> getDistribution(Long examId) {
        return get(DISTRIBUTION_PREFIX, examId, new TypeReference<List<ScoreBucket>>() {
        });
    }

    public void putDistribution(Long examId, List<ScoreBucket> buckets) {
        put(DISTRIBUTION_PREFIX, examId, buckets);
    }

    public List<QuestionAccuracy> getAccuracy(Long examId) {
        return get(ACCURACY_PREFIX, examId, new TypeReference<List<QuestionAccuracy>>() {
        });
    }

    public void putAccuracy(Long examId, List<QuestionAccuracy> rows) {
        put(ACCURACY_PREFIX, examId, rows);
    }

    /**
     * 让这场考试的三类统计一起失效。
     *
     * <p>必须三类一起清：一次判分同时改变概览（平均分/及格数）、分布（某个分数段多一人）
     * 和逐题正确率（某道题多一次作答记录）。只清其中一个是最容易犯的错 ——
     * 表现是「分布刷新了但平均分没变」，很难查。
     *
     * <p>和 {@link PaperCache#evict} 一样，L1 和 L2 都要清。只清 Redis 会让本实例
     * 在 L1 过期前继续返回旧数，而这恰恰是「老师点了刷新还是老数字」的直接原因。
     */
    public void evict(Long examId) {
        for (String prefix : ALL_PREFIXES) {
            String key = key(prefix, examId);
            local.invalidate(key);
            safe(() -> redis.delete(key), "evict");
        }
    }

    @SuppressWarnings("unchecked")
    private <T> T get(String prefix, Long examId, TypeReference<T> type) {
        String key = key(prefix, examId);
        Object hit = local.getIfPresent(key);
        if (hit != null) {
            return (T) hit;
        }
        String raw = safe(() -> redis.opsForValue().get(key), "get");
        if (raw == null) {
            return null;
        }
        try {
            T value = objectMapper.readValue(raw, type);
            local.put(key, value);
            return value;
        } catch (JsonProcessingException e) {
            // 缓存里的 JSON 解析不动了（DTO 改过字段、或者写坏了）。
            // 当成未缓存处理并删掉它，让下一次读重建 —— 不能让一条脏缓存把接口变成 500。
            log.warn("stats cache is not readable, drop it, key={}", key, e);
            safe(() -> redis.delete(key), "delete-broken");
            return null;
        }
    }

    private void put(String prefix, Long examId, Object value) {
        if (value == null) {
            // 不存 null：本类里 null 是「未缓存」，存进去就等于「永远不查库了」
            return;
        }
        String key = key(prefix, examId);
        // 先写 L1：Redis 写失败时本地仍然命中，这一次请求的收益还是拿到了
        local.put(key, value);
        String payload;
        try {
            payload = objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            // 序列化失败不必让接口失败：缓存写不进去，下一次照旧查库，功能不受影响
            log.warn("serialize stats failed, key={}", key, e);
            return;
        }
        safeRun(() -> redis.opsForValue()
                .set(key, payload, jitteredTtl(baseTtlSeconds, jitterRatio, Math.random()), TimeUnit.SECONDS), "put");
    }

    private static String key(String prefix, Long examId) {
        return prefix + examId;
    }

    /** Redis 出问题只降级，不把异常抛给业务：缓存是加速用的，不是数据的来源 */
    private <T> T safe(Supplier<T> action, String actionName) {
        try {
            return action.get();
        } catch (RuntimeException e) {
            log.warn("redis {} failed, degrade to db", actionName, e);
            return null;
        }
    }

    private void safeRun(Runnable action, String actionName) {
        try {
            action.run();
        } catch (RuntimeException e) {
            log.warn("redis {} failed, degrade to db", actionName, e);
        }
    }

    /**
     * 给 TTL 加 ±ratio 的随机抖动，避免一批 key 在同一秒集体过期把库打穿（雪崩）。
     *
     * <p>写成纯函数（random 由调用方给）是为了能被单测钉住边界。
     * 算法和 {@link PaperCache#jitteredTtl} 一致；没有抽公共类是因为它只有三行、
     * 且只被两个缓存使用 —— 出现第三个再合并，比现在就多一层间接更划算。
     */
    static long jitteredTtl(long baseSeconds, double ratio, double random01) {
        long span = (long) (baseSeconds * ratio);
        return baseSeconds - span + (long) (random01 * (2L * span + 1));
    }
}
