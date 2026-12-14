package ru.lyudvikov.cms;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class RedisAnalyticsTest {
    @Test
    void refusesInvalidLimitsAndIdsBeforeCallingRedis() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RedisAnalytics analytics = new RedisAnalytics(redis);
        assertThrows(IllegalArgumentException.class, () -> analytics.top(0));
        assertThrows(IllegalArgumentException.class, () -> analytics.top(101));
        assertThrows(IllegalArgumentException.class, () -> analytics.recordView(-1));
        verifyNoInteractions(redis);
    }

    @Test
    void parsesRedisRankingInDescendingOrder() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        doReturn(List.of("27", "12", "4", "3")).when(redis)
                .execute(eq(RedisAnalytics.TOP), anyList(), any(Object[].class));
        assertEquals(List.of(new RedisAnalytics.Rank(27, 12), new RedisAnalytics.Rank(4, 3)),
                new RedisAnalytics(redis).top(10));
    }

    @Test
    @SuppressWarnings("unchecked")
    void bulkheadRejectsNinthWaitingCallWithoutWaiting() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String,String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        CountDownLatch entered = new CountDownLatch(8), release = new CountDownLatch(1);
        when(values.get(anyString())).thenAnswer(invocation -> { entered.countDown(); release.await(5, TimeUnit.SECONDS); return "0"; });
        RedisAnalytics analytics = new RedisAnalytics(redis);
        var executor = Executors.newFixedThreadPool(8);
        try {
            for (int i=0;i<8;i++) executor.submit(() -> analytics.views(1));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var failure=assertThrows(ResponseStatusException.class, () -> analytics.views(1));
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE, failure.getStatusCode());
            verify(values, times(8)).get(anyString());
        } finally { release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(6,TimeUnit.SECONDS)); }
        assertEquals(0, analytics.views(1)); // permits returned after completed calls
    }

    /** Real Redis tests: set REDIS_TEST_PORT; isolated random keys, never FLUSHDB. */
    @Nested
    @EnabledIfEnvironmentVariable(named = "REDIS_TEST_PORT", matches = "\\d+")
    class RealRedis {
        LettuceConnectionFactory factory;
        StringRedisTemplate redis;
        RedisAnalytics analytics;
        MutableClock clock;
        String prefix;

        @BeforeEach
        void connect() {
            factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1",
                    Integer.parseInt(System.getenv("REDIS_TEST_PORT"))));
            factory.afterPropertiesSet();
            redis = new StringRedisTemplate(factory);
            clock = new MutableClock();
            prefix = "{cms:test:" + UUID.randomUUID() + "}:";
            analytics = new RedisAnalytics(redis, clock, prefix);
        }

        @AfterEach
        void cleanup() {
            if (redis != null) {
                var keys = redis.keys(prefix + "*");
                if (keys != null && !keys.isEmpty()) redis.delete(keys);
            }
            if (factory != null) factory.destroy();
        }

        @Test
        void exactHourBoundaryExpiresWithoutNewViewButKeepsLifetimeCounter() {
            analytics.recordView(1);
            analytics.recordView(1);
            clock.now += 1;
            analytics.recordView(2);
            assertEquals(1, analytics.top(1).get(0).contentId());
            clock.now += RedisAnalytics.WINDOW_MILLIS - 1;
            assertEquals(List.of(new RedisAnalytics.Rank(2, 1)), analytics.top(10));
            assertEquals(2, analytics.views(1));
            clock.now++;
            assertTrue(analytics.top(10).isEmpty());
            assertEquals(1, analytics.views(2));
        }

        @Test
        void concurrentViewsAreNotLostAndTransientKeysHaveTtl() throws Exception {
            var executor=Executors.newFixedThreadPool(4);
            try {
                var calls=IntStream.range(0,64).mapToObj(i->executor.submit(()->analytics.recordView(3))).toList();
                for(var call:calls) call.get(5,TimeUnit.SECONDS);
            } finally { executor.shutdown(); assertTrue(executor.awaitTermination(6,TimeUnit.SECONDS)); }
            assertEquals(64, analytics.views(3));
            assertEquals(List.of(new RedisAnalytics.Rank(3, 64)), analytics.top(10));
            assertTrue(redis.getExpire(prefix + "events", TimeUnit.SECONDS) > 0);
            assertTrue(redis.getExpire(prefix + "ranking", TimeUnit.SECONDS) > 0);
        }

        @Test
        void deletionUsesTombstoneWithoutScanningEventsAndPreventsResurrection() {
            analytics.recordView(1);
            analytics.recordView(2);
            analytics.evict(1);
            assertEquals(2, redis.opsForZSet().zCard(prefix + "events")); // no whole-history deletion scan
            assertTrue(redis.getExpire(prefix + "deleted:1", TimeUnit.SECONDS) > 0);
            assertEquals(0, analytics.views(1));
            assertEquals(List.of(new RedisAnalytics.Rank(2, 1)), analytics.top(10));
            clock.now += RedisAnalytics.WINDOW_MILLIS;
            assertTrue(analytics.top(10).isEmpty());
            assertEquals(HttpStatus.NOT_FOUND, assertThrows(ResponseStatusException.class, () -> analytics.recordView(1)).getStatusCode());
            analytics.recordView(3);
            assertEquals(List.of(new RedisAnalytics.Rank(3, 1)), analytics.top(10));
        }

        @Test
        void duplicateVisitorContentIsCountedOnceAndCanBeCountedAfterDedupExpires() throws Exception {
            analytics.recordView(1,"visitor-a");
            analytics.recordView(1,"visitor-a");
            analytics.recordView(2,"visitor-a");
            assertEquals(1, analytics.views(1));
            assertEquals(1, analytics.views(2));
            String key=prefix+"dedup:1:"+RedisAnalytics.digest("visitor-a");
            assertTrue(redis.getExpire(key, TimeUnit.SECONDS)>0);
            assertTrue(redis.getExpire(key, TimeUnit.SECONDS)<=60);
            redis.expire(key,1,TimeUnit.MILLISECONDS);
            for(int i=0;i<100 && Boolean.TRUE.equals(redis.hasKey(key));i++) Thread.sleep(5);
            assertFalse(Boolean.TRUE.equals(redis.hasKey(key)));
            analytics.recordView(1,"visitor-a");
            assertEquals(2,analytics.views(1));
        }

        @Test
        void globalRateAllowsOneHundredPerRollingSecondAndRejectsBeforeAllocatingDedup() {
            for(int i=0;i<100;i++) analytics.recordView(1,"visitor-"+i);
            var failure=assertThrows(ResponseStatusException.class,()->analytics.recordView(2,"overflow"));
            assertEquals(HttpStatus.TOO_MANY_REQUESTS,failure.getStatusCode());
            assertEquals(0,analytics.views(2));
            assertFalse(Boolean.TRUE.equals(redis.hasKey(prefix+"dedup:2:"+RedisAnalytics.digest("overflow"))));
            assertEquals(100,redis.opsForZSet().zCard(prefix+"rate"));
            clock.now+=1000;
            analytics.recordView(2,"overflow");
            assertEquals(1,analytics.views(2));
            assertEquals(1,redis.opsForZSet().zCard(prefix+"rate"));
        }

        @Test
        void eventCapacityRejectsWithoutIncrementingCounters() {
            var events=new java.util.HashSet<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>>();
            for(int i=0;i<RedisAnalytics.MAX_EVENTS;i++) events.add(new org.springframework.data.redis.core.DefaultTypedTuple<>("seed:"+i+":1",(double)clock.now));
            redis.opsForZSet().add(prefix+"events",events);
            redis.opsForZSet().add(prefix+"ranking","1",RedisAnalytics.MAX_EVENTS);
            var failure=assertThrows(ResponseStatusException.class,()->analytics.recordView(2,"new"));
            assertEquals(HttpStatus.TOO_MANY_REQUESTS,failure.getStatusCode());
            assertEquals(RedisAnalytics.MAX_EVENTS,redis.opsForZSet().zCard(prefix+"events"));
            assertEquals(0,analytics.views(2));
        }

        @Test
        void eachTopPrunesAtMost256AndRefusesAnInexactRankingWhileBacklogged() {
            var events=new java.util.HashSet<org.springframework.data.redis.core.ZSetOperations.TypedTuple<String>>();
            for(int i=0;i<600;i++) events.add(new org.springframework.data.redis.core.DefaultTypedTuple<>("seed:"+i+":1",(double)(clock.now-RedisAnalytics.WINDOW_MILLIS)));
            redis.opsForZSet().add(prefix+"events",events);
            redis.opsForZSet().add(prefix+"ranking","1",600);
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE,assertThrows(ResponseStatusException.class,()->analytics.top(10)).getStatusCode());
            assertEquals(344,redis.opsForZSet().zCard(prefix+"events"));
            assertEquals(HttpStatus.SERVICE_UNAVAILABLE,assertThrows(ResponseStatusException.class,()->analytics.recordView(2,"new")).getStatusCode());
            assertEquals(88,redis.opsForZSet().zCard(prefix+"events"));
            assertEquals(0,analytics.views(2));
            assertTrue(analytics.top(10).isEmpty());
            assertEquals(0,redis.opsForZSet().zCard(prefix+"events"));
        }
    }

    static final class MutableClock extends Clock {
        long now = Instant.parse("2026-12-12T12:00:00Z").toEpochMilli();
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.ofEpochMilli(now); }
        @Override public long millis() { return now; }
    }
}
