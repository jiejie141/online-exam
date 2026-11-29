package com.jiejie.exam.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiejie.exam.domain.dto.ExamScoreStats;
import com.jiejie.exam.domain.dto.ScoreBucket;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 成绩统计缓存的两级读写、失效与降级。
 *
 * <p>这个类最要紧的两条不是「能缓住」，而是：
 * <ol>
 *   <li>{@code evict} 必须一次清掉三类统计，且 L1 和 L2 都清。只清一个的表现是
 *       「老师点了刷新还是老数字」，而单看代码又找不出哪里错。</li>
 *   <li>缓存坏掉（Redis 连不上、JSON 解析不了）时只能降级成直查库，不能把异常抛给接口。
 *       统计页打不开比数字慢 10 秒严重得多。</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class StatsCacheTest {

    private static final String OVERVIEW_KEY = "exam:stats:overview:1";
    private static final String DISTRIBUTION_KEY = "exam:stats:distribution:1";
    private static final String ACCURACY_KEY = "exam:stats:accuracy:1";

    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> ops;

    private StatsCache cache;

    @BeforeEach
    void setUp() {
        // 与 PaperCacheTest 同样的理由：纯函数测试不碰 Redis，
        // 在 setUp 里统一 stub opsForValue() 会被 Mockito 严格模式判成 UnnecessaryStubbing
        // 参数顺序：baseTtl=60、jitter=0.2、L1 TTL=10、L1 容量=200
        cache = new StatsCache(redis, new ObjectMapper(), 60, 0.2, 10, 200);
    }

    /** 需要走 Redis 的测试显式接上 opsForValue() */
    private void withRedis() {
        when(redis.opsForValue()).thenReturn(ops);
    }

    private static ExamScoreStats overview(int total, double avg) {
        ExamScoreStats stats = new ExamScoreStats();
        stats.setTotal(total);
        stats.setAvgScore(avg);
        stats.setPassCount(total / 2);
        return stats;
    }

    private static ScoreBucket bucket(int bucket, int cnt) {
        ScoreBucket b = new ScoreBucket();
        b.setBucket(bucket);
        b.setCnt(cnt);
        return b;
    }

    // ---------------- TTL 抖动（防雪崩）----------------

    @Test
    void 抖动的取值范围是base的正负ratio之间() {
        int base = 60;
        int span = 12;
        for (int i = 0; i < 100; i++) {
            long ttl = StatsCache.jitteredTtl(base, 0.2, i / 100.0);
            assertTrue(ttl >= base - span, "TTL 不该低于下界: " + ttl);
            assertTrue(ttl <= base + span, "TTL 不该高于上界: " + ttl);
        }
    }

    @Test
    void 随机数取两端时正好落在边界上() {
        assertEquals(48, StatsCache.jitteredTtl(60, 0.2, 0.0));
        assertEquals(72, StatsCache.jitteredTtl(60, 0.2, 0.999));
    }

    @Test
    void 抖动比例为0时TTL就是base() {
        assertEquals(60, StatsCache.jitteredTtl(60, 0.0, 0.37));
    }

    // ---------------- 两级读 ----------------

    @Test
    void L1命中时连Redis都不问() {
        withRedis();

        cache.putOverview(1L, overview(20, 66.0));
        ExamScoreStats hit = cache.getOverview(1L);

        assertEquals(20, hit.getTotal());
        // 每次统计请求都去问一次 Redis，等于把缓存的好处削掉一半
        verify(ops, never()).get(anyString());
    }

    @Test
    void Redis命中后要回填L1() {
        withRedis();
        when(ops.get(OVERVIEW_KEY))
                .thenReturn("{\"total\":12,\"avgScore\":71.5,\"passCount\":9}");

        cache.getOverview(1L);
        cache.getOverview(1L);

        // 第二次必须命中 L1：否则「回填」这件事根本没发生，每个请求都还在走网络
        verify(ops, times(1)).get(OVERVIEW_KEY);
    }

    @Test
    void 没缓存时返回null而不是空对象() {
        withRedis();
        when(ops.get(OVERVIEW_KEY)).thenReturn(null);

        // null 是「未缓存」这个信号本身。若在这里造一个 total=0 的对象，
        // 调用方就再也不会去查库了 —— 那会变成永远显示 0 分
        assertNull(cache.getOverview(1L));
    }

    // ---------------- 写 ----------------

    @Test
    void 写L2时带上抖动后的TTL() {
        withRedis();

        cache.putOverview(1L, overview(5, 60.0));

        ArgumentCaptor<Long> ttl = ArgumentCaptor.forClass(Long.class);
        verify(ops).set(eq(OVERVIEW_KEY), anyString(), ttl.capture(), eq(TimeUnit.SECONDS));
        assertTrue(ttl.getValue() >= 48 && ttl.getValue() <= 72,
                "TTL 应带 ±20% 抖动，实际: " + ttl.getValue());
    }

    @Test
    void 空结果也是合法结果要缓存下来() {
        withRedis();

        cache.putDistribution(1L, List.of());

        // 刚开考时分布就是空的。若把它当「没查到」不缓存，
        // 那段时间每一次刷新都会打一次库 —— 而那时正是全班同时在看统计的时候
        assertEquals(List.of(), cache.getDistribution(1L));
        verify(ops, never()).get(anyString());
    }

    @Test
    void null不写进缓存() {
        cache.putOverview(1L, null);

        // 本类里 null 就是「未缓存」，存进去等于宣布「这场考试永远不用查库了」
        verifyNoInteractions(redis);
    }

    // ---------------- 失效 ----------------

    @Test
    void evict要一次清掉三类统计() {
        // 这里不 withRedis()：evict 只调 redis.delete，根本不碰 opsForValue()
        cache.evict(1L);

        // 一次判分同时改变概览、分布和正确率。只清其中一个的表现是
        // 「分布刷新了但平均分没变」，很难查 —— 所以三个 key 必须一起走
        verify(redis).delete(OVERVIEW_KEY);
        verify(redis).delete(DISTRIBUTION_KEY);
        verify(redis).delete(ACCURACY_KEY);
    }

    @Test
    void evict必须同时清本地缓存() {
        withRedis();
        cache.putOverview(1L, overview(3, 55.0));
        when(ops.get(OVERVIEW_KEY)).thenReturn(null);

        cache.evict(1L);

        // 只删 Redis 是这里最容易犯的错：本实例的 L1 还在，老师点刷新照样看到旧数，
        // 而且要等到 L1 自己过期才恢复 —— 用户感知就是「缓存清了但没用」
        assertNull(cache.getOverview(1L));
        verify(ops).get(OVERVIEW_KEY);
    }

    @Test
    void 别的实例的L1收不到evict只能等它过期() {
        withRedis();
        // 只在 putOverview 里用到 opsForValue()；后面读本实例的 L1 完全不经过 Redis，
        // 所以不能再给 ops.get() 加 stub，否则 Mockito 严格模式会判成 UnnecessaryStubbing
        StatsCache other = new StatsCache(redis, new ObjectMapper(), 60, 0.2, 10, 200);
        cache.putOverview(1L, overview(7, 50.0));

        other.evict(1L);

        // 这条不是缺陷，而是 L1 只有 10 秒的原因：跨实例时 evict 传不到对方的进程里，
        // 对方最多再错 10 秒。这个用例把这个窗口钉住，改大它就会红
        assertEquals(7, cache.getOverview(1L).getTotal());
    }

    // ---------------- 降级 ----------------

    @Test
    void 缓存里的JSON坏了就删掉当没缓存() {
        withRedis();
        when(ops.get(OVERVIEW_KEY)).thenReturn("{not-json");

        assertNull(cache.getOverview(1L));
        // 不删的话，这条脏数据会在 TTL 内被反复读到、反复解析失败
        verify(redis).delete(OVERVIEW_KEY);
    }

    @Test
    void Redis读挂了就降级成直查库() {
        withRedis();
        when(ops.get(OVERVIEW_KEY)).thenThrow(new RuntimeException("connection refused"));

        // 缓存是加速用的，不是数据的来源：Redis 挂了统计页还得能开
        assertNull(cache.getOverview(1L));
    }

    @Test
    void Redis写挂了不能影响这次请求() {
        withRedis();
        doThrow(new RuntimeException("connection refused"))
                .when(ops).set(eq(OVERVIEW_KEY), anyString(), anyLong(), eq(TimeUnit.SECONDS));

        cache.putOverview(1L, overview(4, 61.0));

        // 写失败只该让缓存不热，不该让老师看到 500
        assertEquals(4, cache.getOverview(1L).getTotal());
    }
}
