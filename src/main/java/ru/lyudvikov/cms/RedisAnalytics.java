package ru.lyudvikov.cms;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/** Exact rolling-hour popularity. All mutations of analytics are atomic Lua operations. */
@Service
public class RedisAnalytics {
    static final long WINDOW_MILLIS = Duration.ofHours(1).toMillis();
    static final long IDLE_TTL_SECONDS = Duration.ofHours(2).toSeconds();
    private static final String PREFIX = "{cms:analytics}:";
    private final StringRedisTemplate redis;
    private final Clock clock;
    private final String prefix;

    // Both callers remove expired events first, so top() is fresh even without new views.
    private static final String PRUNE = """
        local expired = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1])
        for _, event in ipairs(expired) do
            local id = string.match(event, ':([^:]+)$')
            if redis.call('ZSCORE', KEYS[2], id) then
                local remaining = redis.call('ZINCRBY', KEYS[2], -1, id)
                if tonumber(remaining) <= 0 then redis.call('ZREM', KEYS[2], id) end
            end
        end
        redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[1])
        """;
    static final DefaultRedisScript<Long> RECORD = new DefaultRedisScript<>(PRUNE + """
        redis.call('ZADD', KEYS[1], ARGV[2], ARGV[3])
        redis.call('ZINCRBY', KEYS[2], 1, ARGV[4])
        local total = redis.call('INCR', KEYS[3])
        redis.call('EXPIRE', KEYS[1], ARGV[5])
        redis.call('EXPIRE', KEYS[2], ARGV[5])
        return total
        """, Long.class);
    @SuppressWarnings("rawtypes")
    static final DefaultRedisScript<List> TOP = new DefaultRedisScript<>(PRUNE + """
        return redis.call('ZREVRANGE', KEYS[2], 0, tonumber(ARGV[2])-1, 'WITHSCORES')
        """, List.class);
    static final DefaultRedisScript<Long> EVICT = new DefaultRedisScript<>("""
        local events = redis.call('ZRANGE', KEYS[1], 0, -1)
        for _, event in ipairs(events) do
            if string.match(event, ':([^:]+)$') == ARGV[1] then
                redis.call('ZREM', KEYS[1], event)
            end
        end
        redis.call('ZREM', KEYS[2], ARGV[1])
        return redis.call('DEL', KEYS[3])
        """, Long.class);

    @Autowired
    public RedisAnalytics(StringRedisTemplate redis) {
        this(redis, Clock.systemUTC(), PREFIX);
    }

    RedisAnalytics(StringRedisTemplate redis, Clock clock, String prefix) {
        this.redis = redis;
        this.clock = clock;
        this.prefix = prefix;
    }

    public void recordView(long id) {
        validId(id);
        long now = clock.millis();
        redis.execute(RECORD, keys(id), Long.toString(now - WINDOW_MILLIS),
                Long.toString(now), UUID.randomUUID() + ":" + id,
                Long.toString(id), Long.toString(IDLE_TTL_SECONDS));
    }

    public List<Rank> top(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit must be between 1 and 100");
        List<?> values = redis.execute(TOP, List.of(prefix + "events", prefix + "ranking"),
                Long.toString(clock.millis() - WINDOW_MILLIS), Integer.toString(limit));
        List<Rank> result = new ArrayList<>();
        if (values != null) {
            for (int i = 0; i + 1 < values.size(); i += 2) {
                result.add(new Rank(Long.parseLong(values.get(i).toString()),
                        Double.parseDouble(values.get(i + 1).toString())));
            }
        }
        return List.copyOf(result);
    }

    public long views(long id) {
        validId(id);
        String value = redis.opsForValue().get(prefix + "views:" + id);
        return value == null ? 0 : Long.parseLong(value);
    }

    public void evict(long id) {
        validId(id);
        redis.execute(EVICT, keys(id), Long.toString(id));
    }

    private List<String> keys(long id) {
        return List.of(prefix + "events", prefix + "ranking", prefix + "views:" + id);
    }

    private static void validId(long id) {
        if (id < 1) throw new IllegalArgumentException("content id must be positive");
    }

    public record Rank(long contentId, double views) {}
}
