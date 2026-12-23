# 故障演练记录：判分链路卡住

> 本文是一次**演练记录**，不是计划书。演练的意思是：沿着真实代码把「指标 → 告警 → 定位 → 止损/回滚」走一遍，把每一步会看到什么、该做什么写死到可以照着做。
>
> **先说清楚这次没有做什么**：本轮**没有**启动 Prometheus，**没有**把 `deploy/prometheus-alerts.yml` 加载到任何真实 Prometheus 实例上，**没有**人为注入过一次真实故障（没杀消费者、没停 RabbitMQ、没造一份判分失败的答卷），也**没有**真的重投过一条 MQ 消息。所有「你会看到 X」都是**从代码读出来的**，不是**从监控上看出来的**。下面每一节都标了证据强度，完整的强弱对照见第 0 节。
>
> **事后更新（2026-12-23，第二轮修复）**：本文记录的是首轮演练时点。当时列为缺口的死信队列后来已补上：`GradingConsumer` 对真失败抛 `AmqpRejectAndDontRequeueException`（不 requeue），`exam.grading.queue` 经 `x-dead-letter-exchange=exam.grading.dlx` 路由到 `exam.grading.dead.queue`；`GradingSweepJob` 每 30 秒最多重判 20 条 `submitted` 且 `score IS NULL` 的记录。正文里「没有死信队列」「消息已 ack 掉」等表述都是首轮时点的状态，以本注为准。

---

## 0. 证据强度对照表

这是本文最该先看的一张表。后面所有内容都可以怀疑，但请不要怀疑这张表的诚实度。

| 环节 | 本轮实际做到 | 强度 |
| --- | --- | --- |
| 指标真的存在、名字真的是这个 | `AlertRulesTest` 用真实 `PrometheusMeterRegistry` 注册 `GradingMetrics` 并 `scrape()`，断言 `exam_grading_unscored`、`exam_grading_failed_total` 出现在渲染出来的文本里 | **真跑**（JVM 内） |
| 告警规则引用的指标名真实存在 | `AlertRulesTest` 用 SnakeYAML 解析 `deploy/prometheus-alerts.yml`，把 expr 里的 `exam_*` 抽出来与源码注册的指标名比对；并有一条「故意写错的名字必须被判缺失」的自检 | **真跑**（离线解析） |
| 规则本身语法/语义正确、能在 Prometheus 里加载 | 没做。没有 promtool，也没有 Prometheus 实例 | **未验证** |
| 阈值（5m / 3 次 / 2m）调对了 | 没做。三个阈值都是从机制推出来的，不是从历史数据调出来的 | **推断** |
| 告警真的会响、for 计时真的生效 | 没做。只写过规则，没跑过 `promtool test rules`，也没有 expr 在真数据上的求值记录 | **未验证** |
| 定位四步里的日志文案 | 从源码逐行抄的（`GradingSweepJob` / `GradingConsumer` / `GradingProducer`），文案准确；但**没有**在真实故障里对着这些日志走过一遍 | **文案真实 / 流程推演** |
| RabbitMQ 管理台上的队列指标 | 从 `docker-compose.yml` 确认管理台在 15672、guest/guest；**没有**登录看过一次真实积压 | **配置真实 / 现场推演** |
| 止损动作（切 async、重投、回滚镜像） | 每个动作都能在代码/CI 里找到对应实现，没有一条是编的；但**没有一个**在本次演练里被执行过 | **可执行性已核实 / 未实操** |

一句话：**本轮交付的是规则文件和演练脚本，不是演练结果。** 谁要在本文上签「已验证」，得先补第 10 节那三件事。

---

## 1. 场景：判分链路卡住，`exam_grading_unscored` 涨上去

### 链路先摆出来

```
学生交卷  POST /api/student/exams/{id}/submit
   → ExamSessionService.submit()
       → markSubmitted()  把 status 从 IN_PROGRESS 改成 submitted（幂等，影响 0 行就返回先到者状态）
       → if (exam.grading.async && gradingProducer.trySend(recordId))   ① 异步
             交给 MQ，立刻返回 score=null
         else
             gradingService.grade(recordId)                              ② 同步降级
   → GradingProducer.trySend()  → exam.grading.exchange / exam.grading
   → GradingConsumer.onGradingMessage(recordId)  ← @RabbitListener(queues = "exam.grading.queue")
       → GradingService.grade(recordId)
           → recordMapper.markGraded(recordId, total)   WHERE status='submitted'，影响 0 行 = 已被判过
   → GradingSweepJob 每 30s：SELECT COUNT(*) FROM exam_record
                                  WHERE status='submitted' AND score IS NULL
                              → metrics.refreshUnscored(n) → exam_grading_unscored
```

关键在最后两行：**判分成功会让 `unscored` 自己降下去，不需要任何人干预；判分失败则会把它顶住不降。** 所以 `unscored` 是这条链路唯一一个「结果量」—— 它不告诉你失败了几次，它只告诉你**现在还有几份卷子没有分**。

### 演练设定的事故

> 一场 200 人的随堂测验结束，`AutoSubmitJob` 到点统一收卷，同时刷进 200 条判分消息。
> 消费者在处理期间开始抛异常（本次设定为「答案 key 没导入导致业务拒绝」这类数据问题；换成「消费者进程整个没起来」也可以，第 7 节的指纹表能区分）。

---

## 2. 第一段：指标变成什么样

| 指标 | 类型 | 正常值 | 事故中的形状 |
| --- | --- | --- | --- |
| `exam_grading_unscored` | Gauge（`GradingSweepJob` 每 30s 刷） | **恒等于 0** | 从 0 抬到几十/上百，**并且不回来**。这是主信号 |
| `exam_grading_failed_total` | Counter（只增不减，重启归零） | 长时间水平 | 5 分钟窗口内阶梯式上台阶（`increase(...[5m])` > 0） |
| `up{job="online-exam"}` | Prometheus 自产 | 1 | 本例保持 1。若变 0，说明你连指标都看不到了，先修抓取 |

**为什么主信号选 `unscored` 而不是 `failed_total`：**

- `failed_total` 是过程量。它涨了不代表有卷子没分（可能后面重投补上了），它不涨也不代表没事（消费者压根没收到消息就一次都不会失败）。用它做主告警，你得先知道「正常多久涨一次」，而这个项目还没有那段历史。
- `unscored` 是结果量，正常基线是**一个不需要讨论的常数 0**。它 > 0 就是「有人交了卷没分」，语义上没有歧义，也不需要历史数据来定基线。
- 两个指标配合起来才有诊断力：`unscored` 涨 + `failed_total` 不涨 = 消息没到消费者；`unscored` 涨 + `failed_total` 在涨 = 消息到了但判分失败。第 7 节展开。

⚠️ 一个容易看错的地方：`unscored` 是**进程内** Gauge，由本实例的 `GradingSweepJob` 扫表刷新。多副本部署时每个副本各扫同一张表、算出来的是同一个数，用 `max()` 取一个就行；如果 `GradingSweepJob` 因为 JobLock 没抢到锁而跳过执行，这个值可能短暂陈旧（`JobLock` 的注释写得很清楚：Redis 不可用时它照常执行，锁只是优化，不是正确性前提 —— 所以这条路径不会导致「扫不动」）。

---

## 3. 第二段：哪条规则、for 多久后响

对应 `deploy/prometheus-alerts.yml` 的三条规则：

| 规则 | 表达式 | for | severity | 在本场景里的角色 |
| --- | --- | --- | --- | --- |
| `ExamGradingUnscoredStuck` | `max(exam_grading_unscored) > 0` | 5m | warning | **主告警**。事故发生约 5 分钟后响 |
| `ExamGradingFailedBurst` | `sum(increase(exam_grading_failed_total[5m])) >= 3` | 2m | critical | 若失败成批出现，约 2 分钟后先响，比主告警更早 |
| `ExamDown` | `up{job="online-exam"} == 0` | 2m | critical | 本场景不响。响的时候先怀疑抓取鉴权 |

### 时间线（按机制推算，不是实测）

```
T+0s      200 份答卷 markSubmitted 完成，score 仍为 NULL
T+0s~     GradingConsumer 开始消费，逐份抛异常 → failed_total 每次 +1
T+30s     GradingSweepJob 第一次扫到 unscored ≈ 190 → log.warn("found 190 unscored ...")
T+120s    sum(increase(failed_total[5m])) 已 ≥ 3，且持续 2m → ExamGradingFailedBurst 进入 pending
T+240s    ExamGradingFailedBurst firing（critical）
T+300s    unscored > 0 已持续 5m → ExamGradingUnscoredStuck firing（warning）
```

注意这两条的时间关系是**故意**的：`failed_total` 那条有 2 分钟 `for`、阈值只有 3 次，所以它会**先**响，替人争取到那 3 分钟去看日志。而 `unscored` 那条 `for: 5m` 是在确认「不是一段抖动，是真的卡住了」。如果只留一条，会丢掉一半信息。

**这也是本次演练唯一一处「两条规则抢着说话」的地方**，它不算问题：一个说「失败在发生」（critical，快），一个说「后果在累积」（warning，慢但确定）。真上线后如果发现两封信总是一起发，可以把 warning 那条的 `for` 再延长，而不是删掉它 —— 因为有些卡住根本不伴随失败计数（见第 7 节指纹 B/C）。

---
## 4. 第三段：定位（按顺序，别跳）

定位的核心不是「猜原因」，是**用四个观察点把三种可能的故障指纹分开**。顺序是从「最便宜、信息量最大」到「最贵」。

### 第 1 步：`GradingSweepJob` 的 warn 日志 —— 先确认是持续还是抖动

```bash
grep "unscored submitted record(s)" app.log | tail -20
```

源码里的原文是（`GradingSweepJob.sweep()`）：

```java
if (unscored > 0) {
    log.warn("found {} unscored submitted record(s), see exam_grading_unscored", unscored);
}
```

判读：

- **每 30 秒稳定出现、数字不降** → 真的卡住了，往下走。
- **只出现一两次、数字在降** → MQ 只是延迟，属于正常波动，不用动。这也是为什么告警要 `for: 5m`（10 个周期）而不是 1m。
- **一条都没有，但 `unscored` 在图上很高** → 说明你看的是**陈旧值**，或者 `GradingSweepJob` 没在跑（它每 30s 必然刷一次，>0 必然打 warn）。这种情况先确认定时任务是否被禁用。

这一条的价值在于：它是**唯一一个会主动说话**的地方。`GradingSweepJob` 的类注释写得很直白 —— 它「负责让问题可见，不负责解决问题」。别指望它修数据。

### 第 2 步：`exam_grading_failed_total` 的增量 —— 分清「没送到」还是「送到了判不了」

```promql
sum(increase(exam_grading_failed_total[5m]))
```

判读：

- **> 0 且在涨** → 消息到了消费者，判分抛了异常。往下走第 3 步。
- **恒为 0** → 消费者**根本没在判**。要么消息没进队列，要么消费者没起来。直接跳到第 4 步看队列。

这一步是整个定位的**分水岭**，也是最容易被跳过的一步。很多人看到 `unscored` 高就直接去翻判分代码，但有一半的可能是代码压根没被调用。

### 第 3 步：消费者 error 日志 —— 三类结局，三种含义

```bash
grep -E "grading (failed|rejected), recordId=" app.log | tail -50
grep "grading skipped (already graded)" app.log | tail -20
```

`GradingConsumer.onGradingMessage` 只有三种结局，日志各不相同：

| 结局 | 日志（原文） | 是否计指标 | 含义 |
| --- | --- | --- | --- |
| `AlreadyGradedException` | `grading skipped (already graded), recordId={}`（debug） | **否** | 并发下的正常重复判分。**不用管**，它不该出现在告警里 —— 这也是当初把两种异常拆开的原因 |
| `BusinessException` | `grading rejected, recordId={}, reason={}`（error） | 是 | 数据/状态问题。看 `reason`：`答卷不存在: 123` / `答卷尚未交卷，不能判分` |
| 其它 `Exception` | `grading failed, recordId={}`（error，带堆栈） | 是 | 代码/依赖问题。看堆栈 |

还有一个成功路径的日志，定位时特别有用：`graded recordId={} score={}`（info）。**如果它完全消失**，说明消费者停止工作了，比任何 error 都更能说明问题。

> ⚠️ 重要机制（首轮时点，第二轮已改为抛 `AmqpRejectAndDontRequeueException` 进死信队列）：消费者**不会**把异常抛回 Broker。类注释写明了原因 —— AUTO 确认模式下抛回去会无限重投，把消费者打满。代价是：**消息已经被 ack 掉了，队列里不会留痕。** 所以失败之后队列深度是 0，你看队列看不出任何异常。这就是为什么必须有 `failed_total` 这个指标 —— 它是这条链路上唯一记录「曾经有过消息且判失败了」的地方。下一步（死信队列）还没做，这是已知缺口。（第二轮已补，见文首更新注。）

### 第 4 步：RabbitMQ 队列深度 —— 分清「消费者死了」还是「消息没进来」

打开管理台 `http://<host>:15672`（`docker-compose.yml` 里 `exam-rabbitmq`，guest/guest），看 `exam.grading.queue`：

| Ready（积压） | Consumers（在线消费者） | 说明 |
| --- | --- | --- |
| 0 | > 0 | 消息都被消费了。若有失败，失败已 ack 掉，看第 3 步的日志 |
| **> 0** | **0** | 消费者没起来 —— 最常见。看应用启动日志有没有 `@RabbitListener` 容器启动失败 / 连不上 Broker |
| > 0 | > 0 | 消费者在，但处理速度跟不上（或卡在某份消息上）。看是不是刚刷进一大批 |
| 0 | 0 | 队列没人消费也没积压：要么压根没发过消息（看 `GradingProducer` 的 fallback 日志），要么发到了别的 routing key |

配一份命令行的等价做法（容器内）：

```bash
docker exec exam-rabbitmq rabbitmqctl list_queues name messages consumers
```

---

## 5. 第四段：止损与回滚（按代价从低到高）

原则：**先恢复正常，再查根因。** 判分链路的问题有个特殊性质 —— 它是幂等的（`markGraded` 的 `WHERE status='submitted'`），所以「多做一次」比「少做一次」安全，重投不会把分判错。这给了止损很大的腾挪空间。

### (a) 切同步判分（不动代码、不动数据，一次重启）

```yaml
exam.grading.async: false
```

改完**必须重启**。原因在代码里：`asyncGrading` 是 `ExamSessionService` 构造器上的 `@Value` 注入参数（键名 `exam.grading.async`），启动期注入，全仓库没有 `@RefreshScope`。

切了之后 `submit()` 走 `gradingService.grade(recordId)` 直接同步判分（`ExamSessionService.java:284`），`AutoSubmitJob.java:89` 的降级分支同理。链路不再依赖 MQ。

**代价**：交卷接口会变慢（原来是「丢进队列就返回」），并且判分失败会直接变成交卷请求的 HTTP 错误 —— 好事，它不再静默了；坏事，学生那边会看到失败。

**这一步不解决存量**：已经卡在 `submitted + score IS NULL` 的那些记录，不会因为切了开关就自动被判。它们需要 (b) 或 (c)。

### (b) 人工重投 MQ 消息

在管理台把消息重新 `Publish` 到 `exam.grading.exchange`，routing key `exam.grading`，payload 是 `recordId`。

> ⚠️ **这里有个真实的坑，必须写下来**：本项目没有配置任何 `MessageConverter`，也没有自定义 `RabbitListenerContainerFactory`。Spring AMQP 因此用默认的 `SimpleMessageConverter`，而 `Long` 类型不在它的转换范围内，会走 **JDK 序列化**，content_type 是 `application/x-java-serialized-object`。
>
> 所以**不能**在管理台里手打一个 `123` 发出去 —— 消费者会反序列化失败。正确做法是从队列里拿一条**已有的、格式正确的**消息改 payload 重发，或者用一小段 Java 代码调 `GradingProducer.trySend(recordId)`。
>
> 这条注意事项在写本文时是从代码确认的（`pom.xml` 无 converter 配置、`GradingMq` 只声明 exchange/queue、`GradingProducer` 直接用 `rabbitTemplate.convertAndSend`），但**没有真的重投过一次**验证。

### (c) 兜底：直接调 `GradingService.grade(recordId)`

这是最稳的一条，但**目前需要一个临时入口** —— 因为全仓库**没有**任何 regrade / 重判端点：

- `StudentExamController` 只有 `/records/{id}/submit`、`/answers`、`/result`；
- `TeacherController` 只有题库/组卷/发布/统计。

`GradingService.grade()` 只有三个调用点（`ExamSessionService.java:284`、`GradingConsumer.java:50`、`AutoSubmitJob.java:89`），全部是「交卷时判一次」。所以「重判一批存量」这件事，当前只能通过临时加一个接口，或者连数据库手工改状态再让它被重扫（**不推荐**，会破坏状态机）。这是本次演练发现的**最实质的一个缺口**，已经写进第 9 节。

### (d) 回滚镜像版本

若这一波异常与发布相关（告警起点和发布时间对齐）：

```bash
# 镜像 tag 由部署侧维护 —— CI 只 build 不 push registry（.github/workflows/ci.yml 里没有 push 步骤）
docker pull <your-registry>/online-exam:<上一个 tag>
# 然后按你们的部署方式切换
```

回滚前先确认上一个 tag 真的还在 registry 里 —— 因为 CI 不 push，tag 是部署侧手工打的，可能只有最新的那个。

---
## 6. 这次演练里，哪一步是真的

单独再列一遍，免得前面写得太顺让人以为是现场记录。

**真跑的：**

1. 读完了 `GradingMetrics` / `GradingSweepJob` / `GradingConsumer` / `GradingProducer` / `GradingService` / `ExamSessionService` / `AutoSubmitJob` 的源码，本文引用的所有日志文案、行号、行为分支都是从源码抄的。
2. `AlertRulesTest` 用**真实的** `PrometheusMeterRegistry` 注册 `GradingMetrics` 再 `scrape()`，确认 `exam_grading_unscored` 和 `exam_grading_failed_total` 确实以这两个名字被暴露出来 —— 「点号 → 下划线 + Counter 加 `_total`」这条命名映射不是猜的，是被渲染结果钉住的。
3. `AlertRulesTest` 解析 `deploy/prometheus-alerts.yml`，确认三条规则引用的每个 `exam_*` 指标都在源码里注册过。并且有一条自检用例：往一份篡改过的规则文本里塞 `exam_grading_nonexistent`，断言它会被判成「不存在」—— 证明这个断言真的能红，不是永远通过的空壳。
4. 确认了 `/actuator/prometheus` **不在**匿名放行名单（`SecurityConfig.java:46` 只放行 `/actuator/health`、`/actuator/info` 等），所以所有「用 curl 抓一下」的地方都得带令牌。
5. 确认了仓库里**没有** regrade 端点、**没有**死信队列、**没有** MessageConverter 配置（首轮时点；第二轮已加死信队列，见文首更新注）。

**没跑的（推断/文档推演）：**

1. 没起 Prometheus，规则**没被加载过**。PromQL 写错、`for` 不生效、标签冲突 —— 这些都要等真加载才知道。
2. 没注入故障。第 3 节的时间线（T+120s 进 pending、T+240s firing）是**按机制推的**，不是实测的。真实 `for` 计时还依赖 `scrape_interval` 和 `evaluation_interval`，本文件没有交付 `prometheus.yml`。
3. 没上 RabbitMQ 管理台看过一次真实积压，第 4 节的表格是「按 AMQP 语义应该这样」的推演。
4. 没重投过消息，第 5 节 (b) 里关于 `application/x-java-serialized-object` 的警告是从「没有 converter 配置」推出来的，没实测。
5. 没有一次 HTTP 请求是打在这个项目上的。`scripts/e2e.sh` 在本轮没有执行（它要起 MySQL/Redis/RabbitMQ，然后 `mvn spring-boot:run`，本轮没做）。

---

## 7. 三种故障指纹对照（本节是本文最该被复用的部分）

把「`unscored` 高」这个现象拆成三种成因，每种在四个观察点上的指纹都不一样。**这才是把「监控」变成「定位」的东西**：

| 观察点 | A. 消费者判分失败 | B. MQ / Broker 不可用 | C. 消费者没起来 |
| --- | --- | --- | --- |
| `exam_grading_unscored` | 涨，不降 | **大概率不涨** | 涨，不降 |
| `exam_grading_failed_total` | 涨 | 不动 | 不动 |
| 队列 Ready / Consumers | 0 / >0（消息被 ack 掉了） | 队列可能整个连不上 | **>0 / 0** |
| 应用日志关键字 | `grading failed, recordId=` 或 `grading rejected` | `send grading message failed, recordId=..., fallback to sync grading` | `graded recordId=` 静默消失；启动日志有监听容器错误 |
| 交卷接口表现 | 正常返回 score=null | **变慢但仍然成功**（`trySend` 返回 false，走同步判分） | 正常返回 score=null |

**B 那一行是整个表里最反直觉的，也是最值钱的：** `GradingProducer.trySend()` 在 Broker 不可用时 `catch` 住异常、打一行 error、返回 `false`；调用方（`ExamSessionService.java:280` / `AutoSubmitJob.java:87`）看到 false 就**降级成同步判分**。也就是说 MQ 挂了的时候，**系统是能自己判完的**，`unscored` 根本上不去，你只会看到交卷接口变慢 + 一行 `fallback to sync grading` 的日志。

所以：**如果 `unscored` 涨了，先排除「MQ 挂了」这个假设** —— 它不是这个症状的成因。真正的成因只有 A 和 C。这条推理省掉的时间，就是写这份文档的理由。

---

## 8. 与 `scripts/e2e.sh` 的关系

`scripts/e2e.sh` 已经在守一半了。它的 `scripts/e2e_check.py` 第 `[12] 漏判指标` 段会：

- 带老师令牌请求 `/actuator/prometheus`（注释里明说「该端点不在匿名放行名单里，不带令牌会 401/403」）；
- 用正则 `^exam_grading_unscored\s+([0-9.]+)$` 断言这个 Gauge 已暴露；
- 断言刚交完卷的库上 **`unscored == 0`**（检查项名就是「刚交完卷的库上漏判数为 0」）；
- 断言 `exam_grading_failed_total` 存在。

也就是说，e2e 保证的是**「指标存在 + 健康态下为 0」**，即链路的下半截。它**不**保证：

- 规则文件能被 Prometheus 加载（那是 `AlertRulesTest` 管的，且只管指标名，不管 PromQL 语义）；
- 故障时指标真的会变（没有任何故障注入）；
- 有人收到告警（没有 Alertmanager）。

三者的分工可以这么记：

| 谁 | 守什么 | 不管什么 |
| --- | --- | --- |
| `scripts/e2e.sh` | 指标暴露 + 健康态为 0 | 告警规则、故障态 |
| `AlertRulesTest` | 规则引用的指标名真实存在 | PromQL 语义、阈值 |
| （缺） | 故障态指标真的会变 | —— |

第三行是空的，这就是第 9 节第 2 条。

---
## 9. 复盘：这次演练暴露的真问题

按「会不会咬人」排序，不按「好不好修」。

1. **没有重判入口，存量卡住的卷子只能靠手。** 这是最硬的一条。`GradingService.grade()` 幂等、可从任意地方调用，但只有三个「交卷时」的调用点，没有对外端点。一场 200 人的考试卡住 190 份，运维没有一条安全路径把它们补判 —— 只能临时改代码。**建议**：加一个仅 admin 可用的 `POST /api/admin/grading/regrade/{recordId}`（或批量），内部就一行 `gradingService.grade(id)`，把异常映射成明确的状态。这件事**不在本次范围**（本次只交付告警与文档），但它是「回滚/止损」这段能闭环的前提。
2. **故障态没有任何自动化验证。** `AlertRulesTest` 能证明「名字对」，证明不了「数字会变」。要么给 `GradingMetrics` 加一个单测式的「失败一次 → Counter +1、刷一次 → Gauge 变」的断言（这个其实很容易，`GradingSweepJobTest` 已经有类似结构），要么做一次真的故障注入。前者便宜、后者可信，别两个都不做。
3. **`/actuator/prometheus` 需要令牌，抓取配置至今不存在。** README §八 第 2 条自认「指标已经在了，离有人盯着看还差一个抓取配置」。本次也没有交付 `prometheus.yml`（只在规则文件末尾放了段**未实测**的注释示例），因为交付它意味着承诺一个能跑的环境，而本轮跑不了。这条限制必须一直写着，不能因为有了 alerts 文件就假装链路通了。
4. **`up` 告警分不清「没权限」和「进程挂了」。** 这是第 3 条的直接后果。规则里已经写了「定位第一步是手工 curl 一次看 401 还是连接拒绝」，但那是把诊断成本转嫁给深夜被叫起来的人。**根治办法**：给 Prometheus 一个独立的、只读的抓取身份，或把该端点限制在内网放行。这是配置工作，不是代码工作。
5. **没有死信队列（第二轮已补）。** `GradingConsumer` 的类注释自己写着「下一步死信队列」。当时的取舍是「宁可丢消息也不能无限重投」，代价是失败的消息彻底消失、只能靠 `failed_total` 知道「有过」。第 7 节表里 A 行的「队列 0 / Consumers > 0」看起来无害，实际是「消息已经没了」。第二轮已补：真失败抛 `AmqpRejectAndDontRequeueException` 不 requeue → `exam.grading.dead.queue`，`GradingSweepJob` 每 30 秒最多重判 20 条。
6. **`async` 是启动期注入，止损要重启。** 意味着「切同步」这个最便宜的止损动作，实际代价是**一次重启**（几秒到几十秒不可用）。要降到零代价就得上配置中心 + 动态刷新，本项目没有，也不该为了这个演练引入。

---

## 10. 下一步（如果要把本文升级成「已验证」）

三件事，按性价比排：

1. **（半小时）** 补一个 `GradingMetricsTest`：`gradingFailed()` 之后 `failedCount()==1`、`refreshUnscored(7)` 之后 `unscoredCount()==7`、并且 `scrape()` 文本里两个名字都在。这能把第 9 节第 2 条的前半截补上。
2. **（半天）** 起一个真 Prometheus（容器即可），挂上本文件的规则，用 `promtool check rules` 过一遍；再用 `promtool test rules` 造一组时序，验证 `for: 5m` 确实要等 5 分钟才 firing。这一步做完，「规则能被加载」和「for 真的生效」两行从未验证变成已验证。
3. **（一天）** 真注入一次故障：`docker stop exam-rabbitmq` 或停掉消费者，观察 `unscored` 与 `failed_total` 的实际变化，把第 3 节的时间线换成实测值，把第 7 节表格里 A 行与 C 行从推演变成实证。

在第 1、2、3 件都做完之前，本文的定位是：**一份把代码读透了、但没在真实系统上验证过的演练脚本。** 它的价值在于「照着做不会抓瞎」，不在于「已经证明能救火」。

---

## 附：本文引用的源码位置（便于复核）

| 内容 | 位置 |
| --- | --- |
| 两个指标的定义与命名 | `src/main/java/com/jiejie/exam/grading/GradingMetrics.java` |
| `unscored` 的刷新与 warn 日志 | `src/main/java/com/jiejie/exam/job/GradingSweepJob.java` |
| 漏判计数 SQL（`status='submitted' AND score IS NULL`） | `src/main/java/com/jiejie/exam/domain/mapper/ExamRecordMapper.java:104` |
| 消费者三类结局与日志文案 | `src/main/java/com/jiejie/exam/grading/GradingConsumer.java:47-63` |
| 发送失败降级同步 | `src/main/java/com/jiejie/exam/grading/GradingProducer.java` |
| 交卷时的异步/同步分支 | `src/main/java/com/jiejie/exam/exam/ExamSessionService.java:280-284` |
| 自动收卷的同类分支 | `src/main/java/com/jiejie/exam/job/AutoSubmitJob.java:87-91` |
| 判分幂等条件 | `src/main/java/com/jiejie/exam/grading/GradingService.java:48` 及 `recordMapper.markGraded` |
| `/actuator/prometheus` 不放行 | `src/main/java/com/jiejie/exam/security/SecurityConfig.java:46` |
| 配置项默认值 | `src/main/resources/application.yml`（`exam.grading.async`、`exam.grading.sweep-delay-ms`） |
| e2e 的指标校验 | `scripts/e2e_check.py:387-415` |
| README 自认的限制 | `README.md` §八 第 2 条 |