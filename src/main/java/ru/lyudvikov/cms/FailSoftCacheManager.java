package ru.lyudvikov.cms;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.Collection;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;

/** Decorates actual Redis calls before Spring defers mutations until after commit. */
final class FailSoftCacheManager implements CacheManager {
    private final CacheManager delegate;
    private final FailSoftCacheErrorHandler errors;
    private final MeterRegistry meters;
    private final ConcurrentHashMap<String, Cache> caches = new ConcurrentHashMap<>();
    FailSoftCacheManager(CacheManager delegate, FailSoftCacheErrorHandler errors, MeterRegistry meters) {
        this.delegate = delegate; this.errors = errors; this.meters = meters;
    }
    @Override public Cache getCache(String name) {
        return caches.computeIfAbsent(name, n -> {
            Cache cache = delegate.getCache(n);
            return cache == null ? null : new SafeCache(cache);
        });
    }
    @Override public Collection<String> getCacheNames() { return delegate.getCacheNames(); }

    private final class SafeCache implements Cache {
        private final Cache delegate;
        SafeCache(Cache delegate) { this.delegate = delegate; }
        @Override public String getName() { return delegate.getName(); }
        @Override public Object getNativeCache() { return delegate.getNativeCache(); }
        @Override public ValueWrapper get(Object key) {
            if (errors.bypassing()) { errors.bypass("get"); return null; }
            try {
                ValueWrapper value = delegate.get(key);
                meters.counter(value == null ? "cms.cache.misses" : "cms.cache.hits").increment();
                return value;
            } catch (RuntimeException ex) { errors.handleCacheGetError(ex, this, key); return null; }
        }
        @Override public <T> T get(Object key, Class<T> type) {
            ValueWrapper wrapper = get(key);
            Object value = wrapper == null ? null : wrapper.get();
            if (value != null && type != null && !type.isInstance(value))
                throw new IllegalStateException("Cached value has an incompatible type");
            @SuppressWarnings("unchecked") T result = (T) value;
            return result;
        }
        @Override public <T> T get(Object key, Callable<T> loader) {
            ValueWrapper wrapper = get(key);
            if (wrapper != null) {
                @SuppressWarnings("unchecked") T value = (T) wrapper.get();
                return value;
            }
            T value;
            try { value = loader.call(); }
            catch (Exception ex) { throw new ValueRetrievalException(key, loader, ex); }
            put(key, value);
            return value;
        }
        @Override public void put(Object key, Object value) {
            if (errors.bypassing()) { errors.bypass("put"); return; }
            try { delegate.put(key, value); }
            catch (RuntimeException ex) { errors.handleCachePutError(ex, this, key, value); }
        }
        @Override public ValueWrapper putIfAbsent(Object key, Object value) {
            if (errors.bypassing()) { errors.bypass("put"); return null; }
            try { return delegate.putIfAbsent(key, value); }
            catch (RuntimeException ex) { errors.handleCachePutError(ex, this, key, value); return null; }
        }
        @Override public void evict(Object key) {
            if (errors.bypassing()) { errors.quarantine(); errors.bypass("evict"); return; }
            try { delegate.evict(key); }
            catch (RuntimeException ex) { errors.handleCacheEvictError(ex, this, key); }
        }
        @Override public boolean evictIfPresent(Object key) {
            if (errors.bypassing()) { errors.quarantine(); errors.bypass("evict"); return false; }
            try { return delegate.evictIfPresent(key); }
            catch (RuntimeException ex) { errors.handleCacheEvictError(ex, this, key); return false; }
        }
        @Override public void clear() {
            if (errors.bypassing()) { errors.quarantine(); errors.bypass("clear"); return; }
            try { delegate.clear(); }
            catch (RuntimeException ex) { errors.handleCacheClearError(ex, this); }
        }
        @Override public boolean invalidate() {
            if (errors.bypassing()) { errors.quarantine(); errors.bypass("clear"); return false; }
            try { return delegate.invalidate(); }
            catch (RuntimeException ex) { errors.handleCacheClearError(ex, this); return false; }
        }
    }
}
