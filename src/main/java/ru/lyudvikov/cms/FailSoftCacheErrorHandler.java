package ru.lyudvikov.cms;

import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.Cache;
import org.springframework.cache.interceptor.CacheErrorHandler;

/** Cache is optional. Its failure must not change the result of an already committed SQL write. */
public final class FailSoftCacheErrorHandler implements CacheErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(FailSoftCacheErrorHandler.class);
    // Must exceed the Redis cache TTL plus the configured maximum in-flight write timeout.
    static final long QUARANTINE_MILLIS = Duration.ofMinutes(5).plusSeconds(2).toMillis();
    private final AtomicLong quarantineUntil = new AtomicLong();
    private final java.util.concurrent.atomic.AtomicReference<String> generation =
        new java.util.concurrent.atomic.AtomicReference<>(java.util.UUID.randomUUID().toString());
    private final LongSupplier now;
    private final MeterRegistry meters;

    public FailSoftCacheErrorHandler(MeterRegistry meters) { this(meters, System::currentTimeMillis); }
    FailSoftCacheErrorHandler(MeterRegistry meters, LongSupplier now) { this.meters = meters; this.now = now; }

    boolean bypassing() { return now.getAsLong() < quarantineUntil.get(); }
    String cachePrefix(String cacheName) { return cacheName+"::"+generation.get()+":"; }
    void quarantine() { quarantineUntil.accumulateAndGet(now.getAsLong() + QUARANTINE_MILLIS, Math::max); }
    void bypass(String operation) { meters.counter("cms.cache.bypass", "operation", operation).increment(); }
    private void failure(String operation, RuntimeException exception, Cache cache) {
        // A single deadline bounds memory independently of the number of failed content IDs.
        quarantine();
        // A timed-out SET may still execute when a paused Redis resumes much later.
        // Never reuse its namespace, even after the cooldown or an application restart.
        generation.set(java.util.UUID.randomUUID().toString());
        meters.counter("cms.cache.errors", "operation", operation).increment();
        log.warn("Cache {} operation {} failed; temporarily bypassing Redis cache", cache.getName(), operation, exception);
    }
    @Override public void handleCacheGetError(RuntimeException ex, Cache cache, Object key) { failure("get", ex, cache); }
    @Override public void handleCachePutError(RuntimeException ex, Cache cache, Object key, Object value) { failure("put", ex, cache); }
    @Override public void handleCacheEvictError(RuntimeException ex, Cache cache, Object key) { failure("evict", ex, cache); }
    @Override public void handleCacheClearError(RuntimeException ex, Cache cache) { failure("clear", ex, cache); }
}
