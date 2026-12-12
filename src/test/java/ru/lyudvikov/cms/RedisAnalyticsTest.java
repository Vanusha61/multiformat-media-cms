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
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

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
        void concurrentViewsAreNotLostAndTransientKeysHaveTtl() {
            IntStream.range(0, 64).parallel().forEach(i -> analytics.recordView(3));
            assertEquals(64, analytics.views(3));
            assertEquals(List.of(new RedisAnalytics.Rank(3, 64)), analytics.top(10));
            assertTrue(redis.getExpire(prefix + "events", TimeUnit.SECONDS) > 0);
            assertTrue(redis.getExpire(prefix + "ranking", TimeUnit.SECONDS) > 0);
        }

        @Test
        void deletionCleansEventsAndCannotProduceNegativeScoresLater() {
            analytics.recordView(1);
            analytics.recordView(2);
            analytics.evict(1);
            assertEquals(0, analytics.views(1));
            assertEquals(List.of(new RedisAnalytics.Rank(2, 1)), analytics.top(10));
            clock.now += RedisAnalytics.WINDOW_MILLIS;
            assertTrue(analytics.top(10).isEmpty());
            analytics.recordView(1);
            assertEquals(List.of(new RedisAnalytics.Rank(1, 1)), analytics.top(10));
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
