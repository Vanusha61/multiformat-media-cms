package ru.lyudvikov.cms;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Exact rolling-hour popularity with bounded, isolated Lua commands (Redis scripts do not roll back runtime errors). */
@Service
public class RedisAnalytics {
    static final long WINDOW_MILLIS = Duration.ofHours(1).toMillis();
    static final long IDLE_TTL_SECONDS = Duration.ofHours(2).toSeconds();
    static final int PRUNE_BATCH = 256;
    static final int MAX_EVENTS = 10_000;
    static final int RATE_PER_SECOND = 100;
    static final int DEDUP_SECONDS = 60;
    private static final String PREFIX = "{cms:analytics}:";
    private final StringRedisTemplate redis;
    private final Clock clock;
    private final String prefix;
    private final Semaphore permits = new Semaphore(8);

    // Both callers remove expired events first, so top() is fresh even without new views.
    private static final String PRUNE = """
        local expired = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, 256)
        for _, event in ipairs(expired) do
            local id = string.match(event, ':([^:]+)$')
            if redis.call('ZSCORE', KEYS[2], id) then
                local remaining = redis.call('ZINCRBY', KEYS[2], -1, id)
                if tonumber(remaining) <= 0 then redis.call('ZREM', KEYS[2], id) end
            end
            redis.call('ZREM', KEYS[1], event)
        end
        local oldest = redis.call('ZRANGE', KEYS[1], 0, 0, 'WITHSCORES')
        local backlog = #oldest > 0 and tonumber(oldest[2]) <= tonumber(ARGV[1])
        """;
    static final DefaultRedisScript<Long> RECORD = new DefaultRedisScript<>(PRUNE + """
        if redis.call('EXISTS', KEYS[4]) == 1 then return -1 end
        if backlog then return -4 end
        if redis.call('EXISTS', KEYS[6]) == 1 then return 0 end
        redis.call('ZREMRANGEBYSCORE', KEYS[5], '-inf', tonumber(ARGV[2])-1000)
        if redis.call('ZCARD', KEYS[5]) >= 100 then return -2 end
        if redis.call('ZCARD', KEYS[1]) >= 10000 then return -3 end
        -- All admission guards precede allocation and counters. Lua is isolated, not rollback-capable on OOM.
        redis.call('SET', KEYS[6], '1', 'EX', 60)
        redis.call('ZADD', KEYS[5], ARGV[2], ARGV[3])
        redis.call('EXPIRE', KEYS[5], 2)
        redis.call('ZADD', KEYS[1], ARGV[2], ARGV[3])
        redis.call('ZINCRBY', KEYS[2], 1, ARGV[4])
        local total = redis.call('INCR', KEYS[3])
        redis.call('EXPIRE', KEYS[1], ARGV[5])
        redis.call('EXPIRE', KEYS[2], ARGV[5])
        return 1
        """, Long.class);
    @SuppressWarnings("rawtypes")
    static final DefaultRedisScript<List> TOP = new DefaultRedisScript<>(PRUNE + """
        if backlog then return {'__BACKLOG__'} end
        return redis.call('ZREVRANGE', KEYS[2], 0, tonumber(ARGV[2])-1, 'WITHSCORES')
        """, List.class);
    static final DefaultRedisScript<Long> EVICT = new DefaultRedisScript<>("""
        redis.call('SET', KEYS[4], '1', 'EX', 7200)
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
        recordView(id, UUID.randomUUID().toString());
    }

    /** fingerprint must identify a visitor; only its SHA-256 digest is stored, never raw address/UA. */
    public void recordView(long id, String fingerprint) {
        validId(id);
        if (fingerprint == null || fingerprint.isBlank() || fingerprint.length() > 4096)
            throw new IllegalArgumentException("visitor fingerprint is required and must be at most 4096 characters");
        long now = clock.millis();
        List<String> keys = new ArrayList<>(keys(id));
        keys.add(prefix + "rate");
        keys.add(prefix + "dedup:" + id + ":" + digest(fingerprint));
        Long result = guarded(() -> redis.execute(RECORD, keys, Long.toString(now - WINDOW_MILLIS),
                Long.toString(now), UUID.randomUUID() + ":" + id,
                Long.toString(id), Long.toString(IDLE_TTL_SECONDS)));
        if (result == null) throw unavailable("Redis returned no admission result");
        if (result == -1) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Content deleted");
        if (result == -2 || result == -3) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                result == -2 ? "Global view rate exceeded; retry later" : "Analytics hour capacity reached; retry later");
        if (result == -4) throw unavailable("Analytics expiry backlog; retry later");
    }

    public List<Rank> top(int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("limit must be between 1 and 100");
        List<?> values = guarded(() -> redis.execute(TOP, List.of(prefix + "events", prefix + "ranking"),
                Long.toString(clock.millis() - WINDOW_MILLIS), Integer.toString(limit)));
        if (values == null) throw unavailable("Redis returned no ranking result");
        if (values != null && !values.isEmpty() && "__BACKLOG__".equals(values.get(0)))
            throw unavailable("Analytics expiry backlog; retry later");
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
        String value = guarded(() -> redis.opsForValue().get(prefix + "views:" + id));
        return value == null ? 0 : Long.parseLong(value);
    }

    public void evict(long id) {
        validId(id);
        guarded(() -> redis.execute(EVICT, keys(id), Long.toString(id)));
    }

    private List<String> keys(long id) {
        return List.of(prefix + "events", prefix + "ranking", prefix + "views:" + id, prefix + "deleted:" + id);
    }

    private <T> T guarded(Supplier<T> operation) {
        if (!permits.tryAcquire()) throw unavailable("Analytics is busy; retry later");
        try { return operation.get(); }
        catch (DataAccessException failure) { throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Redis analytics unavailable", failure); }
        finally { permits.release(); }
    }

    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }

    static String digest(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static void validId(long id) {
        if (id < 1) throw new IllegalArgumentException("content id must be positive");
    }

    public record Rank(long contentId, double views) {}
}
