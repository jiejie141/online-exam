# Java 面试高频 60 题

> 用法：先看「一句话」，能自己讲出来再去看「展开」。面试官追问时，主动说出边界或项目里的对应代码，比背定义更加分。
>
> 配套：[STUDY-JAVA-BACKEND.md](STUDY-JAVA-BACKEND.md) 是逐章教材，[STUDY-JAVA-GAPS.md](STUDY-JAVA-GAPS.md) 是补漏题。本文件只保留最高频的 60 题，适合面试前一周每天过 10 题。
>
> 约定：每题按「题目 → 答题要点 → 追问」组织；「项目落点」指 online-exam 里能指给面试官看的地方。

## 一、Java 基础（1–14）

### Q1. == 和 equals 有什么区别？
- **一句话**：== 比较的是引用（基本类型是值），equals 是 Object 的方法、默认也是引用比较，String 等类重写了它做内容比较。
- **展开**：Integer 等包装类用 == 比会因缓存（-128~127）时真时假；重写 equals 必须同时重写 hashCode，否则放进 HashMap/HashSet 会查不到。
- **追问**：new String("a") == "a" 是 false（一个堆对象一个常量池）；Integer a = 127, b = 127; a == b 是 true，128 则为 false。
- **项目落点**：枚举统一用 == 比较（ExamStatus、QuestionType），switch 也依赖枚举身份。

### Q2. String、StringBuilder、StringBuffer 怎么选？
- **一句话**：String 不可变；StringBuilder 可变、非线程安全、最快；StringBuffer 可变、方法同步、线程安全。
- **展开**：String 不可变的收益是常量池复用、hashCode 可缓存、可安全共享；字符串拼接在循环里会产生大量中间对象，用 StringBuilder。
- **追问**：String s = "a" + "b" 编译期会合并成常量；final 修饰的 String 不是可变。
- **项目落点**：拼接 SQL 片段、算 contentHash 时用 StringBuilder；日志里不要拼接敏感信息。

### Q3. final、finally、finalize 的区别？
- **一句话**：final 修饰类/方法/变量（不可继承/不可重写/只赋一次）；finally 是 try 块收尾；finalize 是对象被 GC 前的老钩子，已废弃不要用。
- **展开**：finally 通常一定执行，除非 try 里 System.exit；不要在 finally 里 return，会吞掉 try 的返回值和异常。
- **追问**：finally 里关资源应改用 try-with-resources；final 局部变量可被 lambda/匿名类捕获。
- **项目落点**：final 字段让 Spring 构造注入的依赖不可变；finally 里恢复 ThreadLocal/释放锁。

### Q4. 重载和重写有什么区别？
- **一句话**：重载（overload）同名不同参数，编译期按签名选；重写（override）子类改写父类同签名方法，运行期按对象实际类型选。
- **展开**：重写要求方法名、参数、返回类型兼容（可协变）、访问权限不能缩小、不能抛更宽检查异常；static/private/final 方法不能被重写。
- **追问**：返回类型不同但参数相同不是重载，编译报错；@Override 是让编译器帮你查。
- **项目落点**：ExamService 的重载方法名相同参数不同；接口实现就是重写。

### Q5. 接口和抽象类怎么选？
- **一句话**：接口描述「能做什么」、可多实现，抽象类描述「是什么」、只能单继承；接口可以放 default/static/private 方法，抽象类可以有字段和构造器。
- **展开**：Java 8 的 default 方法让接口还能演化；模板方法模式通常放抽象类，行为契约通常放接口。
- **追问**：为什么要接口？为了依赖倒置、可替换、可测试（Mock）；项目里所有 Mapper/Service 都是接口 + 实现。
- **项目落点**：GradingService、ExamAccess 用具体类，但依赖全部走接口/构造注入，测试能 mock。

### Q6. 深拷贝和浅拷贝的区别？
- **一句话**：浅拷贝只复制对象本身和基本字段，引用类型字段还指向同一个对象；深拷贝递归复制所有可达对象。
- **展开**：Object.clone() 默认是浅拷贝；深拷贝要自己逐层 clone、序列化反序列化，或写拷贝构造器。record 的拷贝构造器很适合做深拷贝。
- **追问**：List.copyOf() 只复制列表本身，元素还是同一个对象；不可变对象「共享」才安全。
- **项目落点**：StartResult 里的 StudentAnswer 用 record，创建后不可变，答案不会因后续修改串掉。

### Q7. Java 是值传递还是引用传递？
- **一句话**：Java 只有值传递。基本类型传值；对象传的是对象引用的副本，所以方法里改字段生效，但 reassign 不影响调用方。
- **展开**：void f(List list) { list.add(1); } 能看到改动；list = new ArrayList() 后调用方看不见。要返回新数组就靠返回值。
- **追问**：swap(a,b) 在 Java 里写不出来（只能交换副本）；想改要传容器或返回对象。
- **项目落点**：toStudentAnswers 返回新 List，避免把带答案的 ExamAnswer 实体直接暴露给前端。

### Q8. Java 的异常体系是什么样的？
- **一句话**：Throwable 分 Error（OOM、StackOverflow，不可恢复）和 Exception；Exception 又分受检（编译期要求处理）和非受检（RuntimeException，如空指针）。
- **展开**：受检异常要 try-catch 或 throws；业务异常通常继承 RuntimeException 并带 code，交给统一异常处理器翻译成 HTTP 状态码。
- **追问**：finally 里的异常会覆盖 try 的；catch 里不要 e.printStackTrace()，要打日志并带上下文。
- **项目落点**：BusinessException(code,msg) 由 GlobalExceptionHandler 按 code 映射 400/401/403/404；AlreadyGradedException 是幂等信号，不映射成错误。

### Q9. try-with-resources 和 finally 的区别？
- **一句话**：try-with-resources 会在退出时自动关闭实现了 AutoCloseable 的资源，并把关闭异常挂在主异常的 suppressed 上，不会吞主异常。
- **展开**：多资源按声明逆序关闭；关闭过程中抛出的异常不会掩盖第一个异常。finally 更原始，要判 null、自己处理异常。
- **追问**：finally 里 return 会吞异常（被坑过就记得）；try-with-resources 也可能抛异常，要处理。
- **项目落点**：读文件/流的代码统一 try-with-resources；数据库连接由 Spring 管。

### Q10. 反射和动态代理是什么？
- **一句话**：反射是运行期拿 Class 对象、构造实例、调用方法、读注解；动态代理是运行期生成一个实现接口的代理类，在方法前后插逻辑（JDK 代理基于接口，CGLIB 基于子类）。
- **展开**：反射慢在方法调用和类型检查，能缓存 Method 会好一些；JDK 动态代理通过 InvocationHandler，Spring AOP 的代理就是这么来的。
- **追问**：为什么 JDK 代理只能代理接口？因为生成的是 $Proxy0 implements 接口；CGLIB 生成子类，所以 final 类代理不了。
- **项目落点**：@Transactional 和 @Cacheable 等注解都是通过代理生效的；@Value 注入也是反射/属性绑定。

### Q11. 泛型擦除是什么？通配符 PECS 怎么记？
- **一句话**：Java 泛型只在编译期存在，字节码里是 Object 或上界，这叫类型擦除（为了兼容老代码）；所以不能 new T[]、不能 instanceof List<String>。
- **展开**：PECS = Producer Extends, Consumer Super：只读用 ? extends T，只写用 ? super T；编译器会插桥方法保证多态。
- **追问**：List<String> 和 List<Integer> 的运行期 Class 是同一个；反射可以绕过泛型检查。
- **项目落点**：List<ExamQuestion> 在运行期就是 List，但接口 DTO 上字段类型是 document 用的。

### Q12. Java 17 的 record、sealed、switch 表达式用得上吗？
- **一句话**：record 是浅不可变的数据载体（自动 equals/hashCode/toString，compact constructor 里可校验）；sealed 限定谁能继承；switch 表达式要穷尽并返回值。
- **展开**：record 是 final class、字段 final、只给 accessor（name() 不是 getName()）；适合 DTO、事件、多返回值。switch 配合模式匹配可以代替 if-else。
- **追问**：record 不能继承类但可实现接口、可 nest；它有 canonical constructor 能写校验。
- **项目落点**：StartResult、SubmitResult、ExamResultView 等接口返回体都是 record；ExamStatus 是带 code 的枚举 + switch。

### Q13. Integer 缓存和 == 的坑？
- **一句话**：Java 缓存 -128~127 的 Integer 对象（Integer.valueOf 的缓存），在这个范围内 == 为 true，超出为 false；比较包装类永远用 equals。
- **展开**：自动装箱走 valueOf；Integer a = 127 和 Integer b = 127 同一对象；Float/Double 没有这个缓存。Long 也有 -128~127。
- **追问**：为什么设计缓存？小数字热点，减少对象；用 Objects.equals 更稳。
- **项目落点**：判分总分是 int，返回用 Integer（允许 null 表示未出分）；判等用 equals。

### Q14. 为什么重写 equals 必须重写 hashCode？
- **一句话**：契约要求 equals 相等则 hashCode 必相等；只重 equals 会让 HashMap 算到不同的桶里，看起来「放进去了却查不到」。
- **展开**：hashCode 先定位桶，再用 equals 比。相等对象 hash 相同（冲突允许）。反过来 hash 相同不一定 equals。
- **追问**：HashMap key 可变会怎样？hashCode 变了就找不回，所以 key 要用不可变类型（String、枚举）。
- **项目落点**：枚举当 Map key 天然安全；record 自动生成两者的组合，不用手写。

## 二、集合（15–19）

### Q15. ArrayList 和 LinkedList 的区别？
- **一句话**：ArrayList 底层可变数组，随机访问 O(1)、尾部追加均摊 O(1)、中间插入 O(n)；LinkedList 是双向链表，头尾插 O(1)、随机访问 O(n)。
- **展开**：实际几乎总选 ArrayList（CPU 缓存友好、内存紧凑）；只有大量在头尾增删才考虑 LinkedList（还有 ArrayDeque 更合适）。
- **追问**：ArrayList 扩容是 1.5 倍（old + old >> 1），知道容量就 new ArrayList<>(n)；subList 是视图。
- **项目落点**：Collections.shuffle 前先收集候选题目到 List；试卷列表的分页用 MyBatis-Plus 的 Page。

### Q16. HashMap 的底层结构，JDK 8 改了什么？
- **一句话**：数组（Node[]）+ 链表；JDK 8 起链表长度 ≥8 且容量 ≥64 转红黑树、缩到 6 退链表。容量是 2 的幂，默认 16，负载因子 0.75。
- **展开**：hash 扰动是 (h = key.hashCode()) ^ (h >>> 16)； (n-1) & hash 定桶；扩容翻倍后做高低位拆分，避免重新计算。JDK8 用尾插（JDK7 头插并发会成环）。
- **追问**：为什么 2 的幂？取模变位运算、拆分方便；为什么 0.75？空间与冲突折中；树化阈值 8 因为泊松分布下几乎不会碰到。
- **项目落点**：统计模块用 HashMap 聚合各题得分；并发统计用 ConcurrentHashMap（若有）。

### Q17. ConcurrentHashMap 怎么做到线程安全？
- **一句话**：JDK 7 用 Segment 分段锁；JDK 8 去掉 Segment，改为「CAS 插入空桶 + synchronized 锁桶头」+ 自旋扩容，锁粒度细到桶。
- **展开**：size 用 baseCount + 多个 CounterCell 分散计数；不接受 null key/value，因为无法区分「没有值」和「值为 null」。读大多无锁（Node 的 val 是 volatile）。
- **追问**：和 Hashtable 区别（全局锁 vs 桶锁）；为什么 size() 是弱一致（并发下只是估算）。
- **项目落点**：如果有并发缓存统计，用 Caffeine 或 ConcurrentHashMap；不要用 HashMap 装共享可变状态。

### Q18. HashSet 和 TreeSet 分别依赖什么？Comparable 和 Comparator 区别？
- **一句话**：HashSet 底层是 HashMap（元素当 key），O(1) 无序；TreeSet 底层是 TreeMap（红黑树），O(log n) 有序，用 Comparable 自然序或构造器传 Comparator 自定义。
- **展开**：TreeSet 判重看 compareTo 返回 0 而不是 equals；Comparator 更灵活，可以链式 thenComparing；Collections.sort 快排稳定版。
- **追问**：LinkedHashSet 保证插入顺序（额外链表）；TreeMap 的 floorKey/ceilingKey 很好用。
- **项目落点**：考试题目顺序靠 exam_question.seq 排序字段而不依赖 Set；排行若有则用 TreeSet。

### Q19. fail-fast 和 fail-safe 是什么？
- **一句话**：fail-fast 在遍历时集合被结构性修改立刻抛 ConcurrentModificationException（ArrayList/HashMap 用 modCount 检测）；fail-safe 遍历的是快照，不抛，但可能读旧数据（CopyOnWriteArrayList）。
- **展开**：增强 for 的迭代器 checkForComodification；解决方法是用迭代器自己的 remove()。并发修改异常是「检测到」而不是一定能检测到。
- **追问**：为什么 for-each 中删元素会炸？modCount 变了；COW 适合读多写少，但每次修改拷贝整个数组。
- **项目落点**：遍历 Map 时删元素用 Iterator.remove 或 removeIf；遍历时读共享配置用不可变快照。

## 三、并发（20–35）

### Q20. 线程有哪几个状态？start 和 run 的区别？
- **一句话**：NEW → RUNNABLE → BLOCKED / WAITING / TIMED_WAITING → TERMINATED。start 让 JVM 启新线程并回调 run；直接调 run 只是当前线程里的普通方法。
- **展开**：Java 的 RUNNABLE 含「就绪+运行」；BLOCKED 等 monitor，WAITING 等 wait/join/park，TIMED_WAITING 带超时。不能重复 start（IllegalThreadStateException）。
- **追问**：sleep 和 wait 的区别：sleep 不释放锁、wait 释放监视器并要重新抢；sleep 不抛中断。
- **项目落点**：定时任务用 Spring @Scheduled（线程池）；不会手 new 大量 Thread。

### Q21. synchronized 的锁升级过程？
- **一句话**：无锁 → 偏向锁（标记线程、无竞争不释放）→ 轻量级锁（CAS 自旋）→ 重量级锁（内核互斥量）；JDK 15 起偏向锁默认关闭/废弃。
- **展开**：锁状态在对象头 Mark Word；同步方法是 ACC_SYNCHRONIZED 标记，代码块是 monitorenter/monitorexit，异常由编译器生成 finally 释放。可重入靠计数器。
- **追问**：锁升级不可逆（老版本）；为什么自旋会失败进入阻塞；synchronized 是不可中断的。
- **项目落点**：JobLock 用 DB 行锁/租约而不是单机 synchronized（多实例）；单机场景 synchronized 足够。

### Q22. volatile 的作用和原理？
- **一句话**：保证可见性（写后立刻刷主存、读强制从主存取）和禁止指令重排，但不保证原子性（i++ 仍会丢更新）。
- **展开**：字节码带 ACC_VOLATILE；写前插 StoreStore 屏障、读后 LoadLoad 等内存屏障。经典用法 DCL 单例的 instance 必须 volatile。要原子用 AtomicInteger 或锁。
- **追问**：volatile 能替代锁吗？不能，只对单个写操作生效；volatile 适合标志位、状态发布。
- **项目落点**：可配开关类配置（是否 async）启动期读；运行状态交给 DB 的状态机。

### Q23. 什么是 happens-before？JMM 都规定哪些？
- **一句话**：happens-before 是 JMM 给程序员的偏序规则：A happens-before B，则 A 的结果对 B 可见。不满足就要自己同步。
- **展开**：常见规则：程序次序、监视器锁（解锁 hb 后续加锁）、volatile 写 hb 后续读、线程 start hb 子线程、子线程结束 hb join 返回、传递性。
- **追问**：重排序的三种：编译器、指令级、内存级（store buffer）；happens-before 是逻辑规则不要求真的按顺序执行。
- **项目落点**：ThreadLocal、异步任务传递 traceId 等要显式传递，不要依赖隐式内存可见性。

### Q24. CAS、ABA、Atomic 类怎么讲？
- **一句话**：CAS（Compare-And-Swap）用「预期值→新值」一次原子更新，底层 Unsafe 的 cmpxchg 指令；ABA 是一个值改了又改回来，CAS 看不出来（用 AtomicStampedReference 加版本）。Atomic 包用 CAS 实现无锁自增。
- **展开**：自旋 CAS 高竞争会空转，可用 LongAdder（分段累加再求和）；AtomicInteger 的 getAndIncrement 是循环 CAS。CAS 只能保证单个变量的原子性。
- **追问**：CAS 缺点？CPU 开销、ABA、只能一个变量（多个用 AtomicReference 打包）。
- **项目落点**：JobLock / 状态更新用数据库条件 UPDATE（相同思想：WHERE status=... 影响 0 行即冲突）。

### Q25. AQS 是什么？说说它的原理。
- **一句话**：AbstractQueuedSynchronizer 是一个双向队列 + 一个 volatile int state：抢不到就用 LockSupport.park 排队，释放时 unpark 唤醒（或传播）。队列是 CLH 变体。
- **展开**：子类只实现 tryAcquire/tryRelease（独占）或 tryAcquireShared/tryReleaseShared（共享）；ReentrantLock、Semaphore、CountDownLatch 都基于它。ConditionObject 是条件队列。
- **追问**：公平锁 vs 非公平锁（hasQueuedPredecessors）；Condition.await 会释放锁再排队。
- **项目落点**：读完 AQS 就能解释 ReentrantLock；项目里用 @Scheduled + JobLock 的分布式锁（DB 租约）。

### Q26. ReentrantLock 和 synchronized 有什么区别？
- **一句话**：都是可重入互斥锁。synchronized 自动加解锁（代码块/方法），ReentrantLock 要 try/finally lock/unlock；后者支持超时、可中断、公平锁、多 Condition。
- **展开**：synchronized 由 JVM 优化（锁升级）；ReentrantLock 由 AQS 在 Java 层实现。用 tryLock(timeout) 可以避免死锁。Condition 的 await/signal 像 wait/notify 但可多个条件队列。
- **追问**：公平锁一般慢一点；ReadWriteLock 读共享写独占。
- **项目落点**：需要重入/条件队列时用 Lock；数据库行锁则靠 SELECT ... FOR UPDATE。

### Q27. ThreadLocal 为什么会内存泄漏？
- **一句话**：ThreadLocalMap 的 key 是弱引用（ThreadLocal 对象可被回收），但 value 是强引用且挂在 Thread 上；线程池里线程不死，value 不释放就泄漏。
- **展开**：ThreadLocalMap 存在 Thread 上；用 remove() 清理，最好是 try/finally 里。InheritableThreadLocal 可以传子线程，但线程池不生效（用阿里 TransmittableThreadLocal）。
- **追问**：为什么 key 用弱引用？防止 ThreadLocal 对象不能被回收；但 key 被回收会留 value（value=null 前是强引）。
- **项目落点**：MDC 的 traceId 基于 ThreadLocal/ThreadLocalMap，在 TraceIdFilter 的 finally 里 remove。

### Q28. 线程池的核心参数和拒绝策略？
- **一句话**：corePoolSize、maximumPoolSize、keepAliveTime、unit、workQueue、threadFactory、rejectedExecutionHandler。先占核心线程 → 入队 → 满队再扩到最大 → 再拒。
- **展开**：4 种拒绝：AbortPolicy（抛异常）、CallerRunsPolicy（调用线程自己执行）、DiscardOldestPolicy、DiscardPolicy。拒绝策略用哪个看是否需要背压。线程数参考：CPU 密集 N+1，IO 密集 2N，最终靠压测。
- **追问**：为什么不推荐 Executors.newFixedThreadPool？它的队列无界（OOM 风险）；newCachedThreadPool 线程数无界。要手写 ThreadPoolExecutor 并命名线程。
- **项目落点**：@Scheduled 默认单线程（部署后注意定时任务不要互相拖死）；Web 请求线程池由 Tomcat 管。

### Q29. CompletableFuture 怎么用？
- **一句话**：异步编排工具。runAsync/supplyAsync 起任务（可传自定义 Executor）；thenApply 转换、thenCompose 串行嵌套、thenCombine 并行合并、handle/exceptionally 处理异常。
- **展开**：默认用 ForkJoinPool.commonPool()（IO 任务要自建线程池）；join 抛 CompletionException，get 要包 ExecutionException。allOf 等全部完成、anyOf 任一个。
- **追问**：thenApply 和 thenCompose 的区别（先 map 再 flatMap）；不会自动传播上下文（traceId 要手动）。
- **项目落点**：异步判分就是 producer.trySend 回 false 就降级同步 grade，没有用 CF。

### Q30. CountDownLatch、CyclicBarrier、Semaphore 的区别？
- **一句话**：CountDownLatch 一次性的「等 N 个事件」（countDown，await）；CyclicBarrier 可重用的「N 个线程都到齐再一起走」（await，可执行 barrierAction）；Semaphore 是许可池（acquire/release），控制并发数。
- **展开**：Latch 的计数不可重置；Barrier 到 0 后自动重置；Semaphore 不要求同一线程 release（Latch也是）。
- **追问**：都是一个计数器 + AQS state（Semaphore/CountDownLatch）；可用来限流（Semaphore）。
- **项目落点**：限流/并发控制不要用单机 Semaphore 挡全集群，要 Redis 或网关限流。

### Q31. 死锁的四个条件和排查？
- **一句话**：互斥、持有并等待、不可抢占、循环等待。破坏任意一个就能防（最实用：给锁排序、tryLock 带超时）。排查用 jstack 看线程 BLOCKED 和「等待获取的锁」环，或用 ThreadMXBean.findDeadlockedThreads。
- **展开**：数据库死锁同理（InnoDB 有死锁检测，回滚代价小的事务；看 SHOW ENGINE INNODB STATUS 的 LATEST DETECTED DEADLOCK）。锁粒度过粗会放大。
- **追问**：活锁 vs 饥饿（都活着但一直让/一直轮不到）；怎么避免数据库死锁？固定更新顺序、短事务、索引命中。
- **项目落点**：selectByIdForUpdate 只锁一行；ExamService.close 用 findOngoingByExamId 包在同事务里；尽量避免一条事务锁多个。

### Q32. 乐观锁和悲观锁怎么选？
- **一句话**：悲观锁假定会冲突，先加锁再改（DB SELECT ... FOR UPDATE、synchronized）；乐观锁假定少冲突，不改锁，带版本号/CAS 条件更新，影响 0 行说明被别人改了。
- **展开**：冲突低、读多写少用乐观锁；冲突高或改复杂状态用悲观锁。MyBatis-Plus 的 @Version 是乐观锁。版本字段要在 UPDATE 的 WHERE 条件里，而不是在内存比。
- **追问**：乐观锁失败要重查重试（有限次数）；ABA 用版本号防。
- **项目落点**：markSubmitted 的 WHERE id=? AND status='ongoing' 就是乐观条件更新；saveAnswer 用 selectByIdForUpdate 悲观锁。

### Q33. 读写锁、StampedLock 说说。
- **一句话**：ReentrantReadWriteLock：读共享、写独占，适合读多写少；写锁能降级为读锁，读锁不能升级。StampedLock 用戳（long stamp）做乐观读，吞吐更高但不可重入、不是 Lock 接口。
- **展开**：读写锁的读锁不是真正的只读（keySet 弱一致）；写多的时候性能反而比互斥锁差（AQS 线程唤醒）。
- **追问**：Doug Lea 的 StampedLock 缺点？不支持重入、需要自己处理 stamp 无效。
- **项目落点**：论文统计的缓存（Caffeine）自带并发控制，不用自己写读写锁。

### Q34. Java 21 虚拟线程值得讲什么？
- **一句话**：虚拟线程是 JVM 调度的轻量线程（几十 KB 级），阻塞时把载体线程让出去；适合 IO 密集；用 Executors.newVirtualThreadPerTaskExecutor()。Java 21 正式发布。
- **展开**：不要用线程池池化它（池化失去意义）；ThreadLocal 内存成本高；synchronized 阻塞时会钉住（pin）载体线程（JDK 24 才修）；用 ReentrantLock 替。
- **追问**：虚拟线程能加速 CPU 密集型任务吗？不能；能提高并发吞吐（大量阻塞等待）。
- **项目落点**：本项目 Java 17（pom 17/CI 同时测 21）；面试可讲升级到 21 的收益，但别吹已经在用。

### Q35. 常见 BlockingQueue 有哪些？怎么选？
- **一句话**：ArrayBlockingQueue（有界数组，公平可选）、LinkedBlockingQueue（默认无界，可设容量）、PriorityBlockingQueue（优先队列，无界）、DelayQueue（延迟）、SynchronousQueue（不存储，直接交付）。
- **展开**：生产者-消费者用有界 ArrayBlockingQueue 做背压；SynchronousQueue 配 newCachedThreadPool；DelayQueue 做定时（元素实现 Delayed）。
- **追问**：阻塞队列的 put/take 什么时候阻塞？offer/poll 带超时；BlockingQueue 接口的方法都线程安全。
- **项目落点**：异步判分没有用内存队列（重启会丢），用的是 RabbitMQ 持久队列。

## 四、JVM（36–40）

### Q36. JVM 运行时数据区有哪几块？
- **一句话**：线程共享：堆、元空间（方法区，存类的元信息）、直接内存；线程私有：虚拟机栈（栈帧：局部变量表/操作数栈/动态链接）、本地方法栈、程序计数器。
- **展开**：JDK 8 起方法区用元空间（本地内存，不受 -Xmx），静态变量在堆（JDK7 起）；字符串常量池在堆。栈溢出 StackOverflowError；堆 OOM。
- **追问**：Java 运行时栈帧和栈；栈大小 -Xss。
- **项目落点**：JVM 参数在 scripts 里；-Xmx 管堆，-XX:MaxDirectMemorySize 管直接内存。

### Q37. 类加载的过程和双亲委派？
- **一句话**：加载 → 验证 → 准备 → 解析 → 初始化（<clinit>）；类加载器先把请求给父加载器，父没有才自己加载（保证核心类不被篡改）。三层：Bootstrap → Extension/Platform → Application。
- **展开**：什么时候初始化？new、静态方法/字段、反射、子类初始化；静态代码块只在初始化执行一次。打破：SPI 用线程上下文类加载器、Tomcat 每个应用自己加载。
- **追问**：双亲委派怎么打破？自己重写 loadClass；为什么要有？安全/不重复加载。
- **项目落点**：自定义类加载器没见过，但 Spring Boot 的 fat jar 用 LaunchedURLClassLoader 加载嵌套 jar。

### Q38. 对象创建过程、内存布局和逃逸分析。
- **一句话**：类加载检查 → 分配内存（指针碰撞/空闲列表）→ 零值初始化 → 设置对象头 → 构造方法；布局：对象头（Mark Word 8B + 类型指针 4B）、实例数据、对齐填充。
- **展开**：Mark Word 放 hash/GC 年龄/锁状态；指针压缩 (-XX:+UseCompressedOops) 把 8B 变 4B。逃逸分析可标量替换/栈上分配/锁消除（是 JIT 优化不是语言规范）。
- **追问**：对象一定在堆上吗？逃逸分析后可能栈上分配或在寄存器拆成字段；堆不是唯一答案。
- **项目落点**：实体类不加 unnecessary 字段；短命 DTO 用 record 小对象，少 GC 压力。

### Q39. GC 怎么分代？G1 和 CMS 的区别？
- **一句话**：新生代（Eden + 两个 Survivor，minor GC 用复制算法）→ 老年代（mark-sweep/compact）；大对象直接进老年代。G1 把堆分成 Region，可预测停顿、并行/并发；CMS 是老年代并发标记清除，已废弃（JDK14 移除）。
- **展开**：对象先 Eden，一次 minor 活着才进 Survivor，年龄到阈值（默认 15）晋升；G1 的 Remembered Set + SATB。常用 -XX:+UseG1GC，Java 9 默认。
- **追问**：Full GC 的触发？老年代满、元空间满、System.gc；GC 停顿时间影响；方法：JVM 参数、避免大对象、少分配。
- **项目落点**：学生答卷的统计用计数器/缓存，不把整批成绩放堆里。

### Q40. 内存溢出有哪些类型？怎么排查？
- **一句话**：java.lang.OutOfMemoryError: Java heap space、Metaspace、Direct buffer、GC overhead limit exceeded、unable to create native thread；StackOverflow 是栈溢出。工具：jps/jstat/jmap（堆 dump）、jstack（线程栈）、MAT/VisualVM、Arthas。
- **展开**：heap OOM：先 -XX:+HeapDumpOnOutOfMemoryError 留现场，MAT 看 dominator tree；内存泄漏典型：静态集合只增不减、ThreadLocal 没 remove、监听器没注销。频繁 Full GC 用 jstat -gcutil。
- **追问**：CPU 100% 怎么查？top -Hp 找线程号 → printf 0x → jstack 找 nid；Arthas 的 thread。
- **项目落点**：GradingSweepJob 的 batch=20 就是「有界内存」；分页查询不要一次 select 全表。

## 五、Spring / Spring Boot（41–50）

### Q41. 什么是 IoC 和 DI？
- **一句话**：IoC 把对象的创建/依赖交给容器（控制反转）；DI 是容器把依赖注入进去（构造器/字段/setter 三法）。好处：解耦、可替换、可测试。
- **展开**：构造器注入的必修课：字段 final、依赖不为空、循环依赖暴露早；Spring 官方推荐。Bean 默认单例——所以 Service 要无状态（不能留请求字段）。
- **追问**：@Autowired vs @Resource？前者按类型、后者按名称（JSR-250）；@Qualifier 同名多实现消歧。
- **项目落点**：ExamService 依赖通过构造器注入，测试可 new（不用 Spring 容器）；所有依赖都是接口/可 mock。

### Q42. Spring Bean 的生命周期？
- **一句话**：实例化 → 属性注入 → 各种 Aware → BeanPostProcessor 前置 → 初始化（@PostConstruct / InitializingBean / init-method）→ 后置（AOP 代理在这里生成）→ 使用 → 销毁（@PreDestroy / DisposableBean）。
- **展开**：单例 Bean 放单例池（带作用域代理的除外）；@Lazy 可延迟初始化；ApplicationContext 启动时就实例化单例。
- **追问**：Bean 是线程安全的吗？无状态才安全（Spring 不加锁）。Prototype 每次 getBean 新建，容器不管理销毁。
- **项目落点**：PaperCache 的 @PostConstruct/销毁？看代码；定时任务 bean 的初始化用 @Scheduled 注册。

### Q43. Spring 三级缓存解决什么问题？
- **一句话**：解决单例 bean 的循环依赖（A 依赖 B，B 又依赖 A）：一级 singletons（成品）、二级 early singletons（半成品）、三级 singletonFactories（提前暴露的 ObjectFactory 拿代理）。
- **展开**：创建 A 时先放 A 的工厂到三级；A 注入 B → 创建 B → B 要 A，从三级拿 A 的早期引用（或代理）→ B 完成 → A 完成。为什么三级而不是二级：若有 AOP，早期引用需要是代理，不能提前确定。构造器循环依赖和 prototype 循环 Spring 解决不了。
- **追问**：@Async 循环依赖？用 @Lazy。Spring Boot 2.6 默认禁止循环依赖，要开允许。
- **项目落点**：构造器注入天然暴露循环依赖（启动就报），比字段注入好；本项目都是构造器。

### Q44. Spring AOP 的原理？什么情况下失效？
- **一句话**：AOP 是运行期动态代理：有接口用 JDK Proxy，没有/强制 CGLIB 子类；切面 = pointcut + advice。同一个类内部 this 调用不走代理 → @Transactional/@Cacheable 失效。
- **展开**：还有 private/protected final 方法、对象不是 Spring 容器管理、异常被 catch 了、@Transactional 没 rollbackFor、传播属性不对。
- **追问**：AOP 和 AspectJ 区别？Spring AOP 是运行期代理，AspectJ 是编译期/织入更强；@Transactional 就是 AOP。
- **项目落点**：@Transactional addQuestions 只在通过 Spring 代理调用时生效——AutoComposeService 注入的是 ExamService bean（代理）所以可以；自己 new 就不行。

### Q45. @Transactional 的核心属性和失效场景。
- **一句话**：核心：propagation（REQUIRED 默认 / REQUIRES_NEW 新事务 / NESTED 嵌套保存点 / SUPPORTS...）、isolation、rollbackFor、readOnly、timeout。默认只回滚 RuntimeException/Error，受检要 rollbackFor=Exception.class。
- **展开**：失效十大：自调用、非public、final、异常被吞、rollbackFor 不对、多线程（事务 ThreadLocal 不传）、新起线程、类没被代理、数据库引擎不支持事务、传播设 NOT_SUPPORTED。
- **追问**：大事务危害？锁时间、连接占用、回滚慢；拆分 + 异步。事务里不要发 MQ/HTTP（消息发了可能回滚）。
- **项目落点**：判分重试 GradingService.grade 是 @Transactional；ExamService.addQuestions @Transactional 保护逐条插入；提交里同步 grade 要异常后回退。

### Q46. Spring Boot 自动装配原理？
- **一句话**：@SpringBootApplication = @SpringBootConfiguration + @EnableAutoConfiguration + @ComponentScan；@EnableAutoConfiguration 走 META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports 读候选配置类，按 @Conditional（OnClass/OnMissingBean/OnProperty）筛。
- **展开**：@ConditionalOnMissingBean 让用户自定义优先级更高；starter 就是依赖 + 自动配置；可在 application.yml 用 spring.autoconfigure.exclude 排除。
- **追问**：为什么启动慢？扫描/条件评估；自己写 starter 要放 imports 文件。
- **项目落点**：spring-boot-starter-* 给数据源/Redis/Rabbit 的自动装配；application.yml 的 spring.management 配置暴露 actuator。

### Q47. Filter、Interceptor、AOP 的区别和请求流程？
- **一句话**：Filter（Servlet 规范，管所有请求，在 DispatcherServlet 前后）→ Interceptor（Spring MVC 的 HandlerInterceptor，preHandle/postHandle/afterCompletion，能拿 Handler）→ AOP（最外层、方法级，拿不到 HTTP 参数）。DispatcherServlet → HandlerMapping → HandlerAdapter → 参数解析 → Controller → @ResponseBody 序列化。
- **展开**：Filter 里能做编码、CORS、认证；Interceptor 里做权限、日志；AOP 做事务/缓存/指标。异常走 HandlerExceptionResolver → @RestControllerAdvice。
- **追问**：拦截器的 postHandle 在 Controller 之后、视图渲染之前；afterCompletion 无论抛不抛都会调。
- **项目落点**：JwtAuthenticationFilter 是 Security 过滤链里的 Filter；TraceIdFilter 也是 Filter；GlobalExceptionHandler 的 @RestControllerAdvice 接异常。

### Q48. Bean 的作用域有哪些？单例 bean 线程安全吗？
- **一句话**：singleton（默认）、prototype、request、session、application、websocket。单例容器只建一次；有可变成员就线程不安全——Spring 不像 Struts 那样每请求 new。
- **展开**：无状态 Service 最安全：不要往成员变量塞请求数据（用户 A 会串给用户 B）。需要就用方法局部变量或 ThreadLocal。
- **追问**：单例里注入 request scope 会怎样？需要 ScopedProxy（代理）。@Scope("prototype") 的依赖注入每次新。
- **项目落点**：ExamSessionService 是单例无状态；状态全在数据库/Redis，不在字段里。

### Q49. 参数校验和全局异常处理怎么做？
- **一句话**：请求体加 @Valid + jakarta.validation 注解（@NotBlank、@NotNull、@Size 等）；参数不合法抛 MethodArgumentNotValidException，@RestControllerAdvice 里 @ExceptionHandler 统一转成 JSON。自定义业务异常带 code，switch 到 HTTP 状态。
- **展开**：@Validated 在 Controller 上可校验 @RequestParam 的约束；分组校验用 group；嵌套对象要标 @Valid 才级联。
- **追问**：校验应该放在哪层？边界（Controller DTO）先挡，领域层仍要兜底（服务层可复用）。错误信息用 field + message。
- **项目落点**：AuthController/TeacherController 的 DTO 上 @Size 对齐数据库列宽；GlobalExceptionHandler 把 BusinessException 的 401/403/404/400/429 映射。

### Q50. Spring Security + JWT 的请求流程？
- **一句话**：请求进 SecurityFilterChain：JwtAuthenticationFilter 从 Authorization: Bearer 取 token → 解析 → 放入 SecurityContext → 授权（hasRole('teacher')）。无状态 session：STATELESS。登录 /api/auth/login 放行，校验 BCrypt 后发 token。
- **展开**：JWT 三段 header.payload.signature，payload 可读不能放敏感信息，靠签名防改；过期时间短 + Redis 存黑名单/会话可实现注销。密码用 BCrypt（加盐、慢哈希），不要 MD5。
- **追问**：JWT 泄漏怎么办？短 TTL、刷新 token、黑名单；为什么 JWT 还要 Redis？能主动失效、单点登出。
- **项目落点**：SecurityConfig 放行 /api/auth/**、/actuator/health/info；/actuator/metrics 要 teacher；JwtUtil 验签；登录失败 5 次锁 15 分钟（LoginAttemptGuard）。

## 六、MySQL（51–55）

### Q51. 为什么 MySQL 索引用 B+ 树？
- **一句话**：B+ 树只有叶子存数据、叶子有双向链表、非叶子只存键，扇出大、树矮（3~4 层就够几百万行），所有查询到叶子、范围扫描顺链。B 树非叶子也存数据扇出小；哈希只等值；红黑树层级高磁盘 IO 多。
- **展开**：InnoDB 页默认 16KB。聚簇索引叶子就是整行（主键索引）；二级索引叶子存主键值，要回表。自增主键避免页分裂。
- **追问**：为什么不用 B 树？为什么不用 hash？为什么主键要自增/短？（页分裂、二级索引存主键大就胖）
- **项目落点**：所有表有 BIGINT 自增主键 id；schema 每个索引都注释服务哪条查询。

### Q52. 索引失效的常见场景和覆盖索引？
- **一句话**：最左前缀（复合索引从最左列开始、跳过列就停）；列上做函数/运算/隐式类型转换→失效；前导 % 的 LIKE；OR 一边没索引；IS NOT NULL 大量值；优化器觉得回表太贵就走全表。
- **展开**：覆盖索引：查询的列全在二级索引里，不用回表（Extra: Using index）。索引下推 ICP 让补过滤在索引层做。回表=查二级索引拿主键再查聚簇索引。
- **追问**：索引越多越好吗？写入/存储成本；区分度低的列（性别）单独建没意义。什么时候建复合索引？把高区分度放前。
- **项目落点**：exam_record 的 status/score 索引；question 的 (owner_id, subject, type, difficulty) 供组卷；idx_exam_created_start (created_by,start_at) 供老师列表。

### Q53. MVCC 和事务隔离级别。
- **一句话**：MVCC = undo 版本链 + ReadView：每行有隐藏 trx_id/rollback pointer；读时看 ReadView（m_ids、min、max）判断哪个版本可见。RC 每条语句新建视图（看到别人的提交），RR 事务第一次读建一次（可重复读）。MySQL 默认 RR。
- **展开**：读已提交 RC、读未提交 RU（脏读）、可重复读 RR（幻读由 Next-Key Lock 防）、串行化 SERIALIZABLE。快照读（普通 select）走 MVCC，当前读（for update / update）读最新 + 加锁。
- **追问**：为什么 RR 下还存在「读已提交才看到」的坑？select for update 是当前读；RR 用间隙锁。undo purge 靠 ReadView 最老的。
- **项目落点**：saveAnswer 用 SELECT ... FOR UPDATE（当前读）防并发覆盖；markSubmitted 条件 UPDATE 是原子状态转换。

### Q54. InnoDB 的锁和死锁？
- **一句话**：行锁（Record Lock）、间隙锁（Gap Lock）、Next-Key Lock（左开右闭）、排他/共享锁。加锁基于索引：不命中索引会锁很多；写操作默认加排他锁。死锁检测 throw error → 回滚较小事务。
- **展开**：意向锁是表级标识（IS/IX）；insert intention；乐观 no lock。SHOW ENGINE INNODB STATUS 看最近死锁；information_schema.innodb_trx。减少：固定加锁顺序、事务小、命中索引。
- **追问**：幻读怎么来的？快照读只是 MVCC 的假象；当前读靠 next-key。间隙锁之间可共存。
- **项目落点**：selectByIdForUpdate 用主键命中只锁一行；findOngoingByExamId 若无索引会锁全表。

### Q55. 慢 SQL 怎么定位和优化？
- **一句话**：开慢查询日志（long_query_time）→ mysqldumpslow/pt-query-digest 找最重；EXPLAIN 看 type（const/ref/range/index/ALL）、key、rows、Extra（Using index/Using filesort/Using temporary）。优化：合适索引、覆盖索引、避免 select *、limit 深分页改游标、子查询改 join、拆分大事务。
- **展开**：深分页 LIMIT 100000,20 会扫 10 万行 → 先查最小 id（WHERE id > ? ORDER BY id LIMIT 20）或延迟关联。Using index condition 是索引下推，Using where 是过滤。EXPLAIN ANALYZE 看实际耗时。
- **追问**：有索引还是慢？区分度低/统计信息过期（ANALYZE TABLE）/回表多/索引失效。JOIN 驱动表选择。
- **项目落点**：countUnscored 和 findUnscoredSubmittedIds 都走 status/score 索引；分页 API 用 MyBatis-Plus Page。

## 七、Redis（56–58）

### Q56. Redis 为什么快？数据类型和底层结构。
- **一句话**：纯内存、单线程事件循环（无锁无上下文切换）、IO 多路复用、高效数据结构（SDS、quicklist、skiplist、listpack、哈希表）。常用 String/List/Hash/Set/ZSet + GEO/Bitmap/Stream。
- **展开**：ZSet 用跳表 + 字典（范围查询 O(logN)）；String 用 SDS（二进制安全、O(1) 取长度）；过期采用惰性 + 定期删除 + 淘汰策略（allkeys-lru/allkeys-lfu/volatile-ttl）。
- **追问**：Redis 6 多线程是什么的多线程？网络 IO，执行命令仍单线程；持久化 RDB/AOF。
- **项目落点**：StatsCache 是 L1 Caffeine + L2 Redis；存 JSON 字符串，NULL_SENTINEL 防穿透。

### Q57. 缓存穿透、击穿、雪崩和一致性的解法。
- **一句话**：穿透=查不存在的 key→空值缓存/布隆过滤器；击穿=热点 key 过期→互斥重建/逻辑过期；雪崩=大批同时过期→TTL 加随机抖动、多级缓存、熔断。一致性=先写库再删缓存（Cache Aside）+ 延迟双删，删失败要重试/订阅 binlog。
- **展开**：缓存更新：先删缓存再写库会读到旧值（并发）；延迟双删；读写一致追求最终一致。缓存中存「空」用哨兵值；缓存空对象 TTL 短。加互斥锁记得过期时间。
- **追问**：为什么不先删缓存再写库？读请求在写前回填旧值；为什么缓存放在 DB 旁边叫 cache-aside。
- **项目落点**：StatsCache 的 jitteredTtl 防雪崩；NULL_SENTINEL 防穿透；GradingService 判分成功后 evict 统计缓存。

### Q58. Redis 分布式锁怎么实现？
- **一句话**：SET lockKey token NX PX 30000 原子占锁 → 业务完用 Lua 比对 token 再删（避免删别人的锁）→ 过期时间要大于业务时间，长业务用 watchdog 续期。Redlock 争议大，一般用 Redisson 成熟实现。
- **展开**：错误做法：SETNX 后 expire 两条命令（中间宕机就死锁）；get 再 del 非原子。锁要带唯一 value（UUID/token）所有权。只保证 AP，主从切换可能丢锁。
- **追问**：锁过期业务还没完怎么办？续期/看门狗。锁和事务谁先？锁外层、事务内层。可重入用计数器。
- **项目落点**：StatsCache 的 RELEASE_LUA 原子放锁；项目没有 Redisson，JobLock 用数据库租约。

## 八、MQ 与项目场景（59–60）

### Q59. RabbitMQ 怎么保证消息不丢？怎么保证幂等？
- **一句话**：不丢三环节：生产者 confirms + 持久化交换机/队列/消息（delivery_mode=2）；消费者手动 ack（处理成功才 ack）；失败走重试/死信队列（DLX）。至少一次（at-least-once）必然重复 → 消费端必须幂等：唯一键、状态条件 UPDATE、唯一索引。
- **展开**：交换机类型 direct/topic/fanout/headers 四种；prefetch 限制预取；死信三来源：reject 不 requeue、TTL 过期、队列满。顺序：单队列单消费者+单线程才行（多消费者乱序）。
- **追问**：消费失败不 ack 会怎样？重投死循环；所以 catch 后抛 AmqpRejectAndDontRequeueException 不 requeue 进死信。
- **项目落点**：GradingMq 的 direct exchange + durable queue；DLX=exam.grading.dlx → exam.grading.dead.queue；GradingService.grade 的 markGraded 影响 0 行抛 AlreadyGradedException（幂等）。

### Q60. 用 online-exam 讲一个并发和一致性场景。
- **一句话**：学生交卷：saveAnswer 先 SELECT ... FOR UPDATE 锁答卷行再 upsert，防旧覆盖新；submit 用 UPDATE ... WHERE status='ongoing' 原子改状态（影响 0 行）后判分；判分幂等（markGraded 0 行=已判）；异步走 RabbitMQ 失败切同步，永久失败进死信 + sweep 每 30 秒最多 20 条重判。
- **展开**：为什么用数据库行锁而不用 synchronized？多实例单机锁无效。为什么不加乐观 version？答卷更新频繁要串行化顺序。异步判分：asyncGrading && gradingProducer.trySend 真才返回 submitted；否则同步 grade，catch 后仍返回 submitted 交给 sweep，不让交卷 500。
- **追问**：还有哪里的并发问题？publish/addQuestions 用 selectByIdForUpdate 锁 exam 行，避免两个老师并改卷；ExamService.close 要收掉该场还在 ongoing 的答卷，否则永远不会被自动收卷；duplicate key 捕获。
- **项目落点**：ExamSessionService.submit、ExamRecordMapper.markSubmitted、GradingService.grade、GradingSweepJob.retryUnscored、GradingMq。

---

### 附：最后 10 条保命话术
1. 不确定的问题先给结论再给边界：「这块我只在项目里用到 X，原理层面……」
2. 被问「为什么」永远答两层：为什么选它 + 为什么不选备选。
3. 讲并发先讲「线程安全性从哪来」（不可变 / 锁 / 单线程 / CAS）再讲 API。
4. 讲缓存先说一致性代价，再说方案。
5. 讲索引先说「服务于哪条查询」，不要背口诀。
6. 讲事务先讲隔离级别和读现象。
7. 讲 JVM 先讲「哪块内存、什么对象、什么工具」。
8. 不知道就说不知道，但要给出排查路径。
9. 项目题的一定要能落到具体类和方法名（见各题「项目落点」）。
10. 每道题的时间控制在 90 秒：结论 → 展开 → 主动说一个坑/项目。
