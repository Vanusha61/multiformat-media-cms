package ru.lyudvikov.cms;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.support.SimpleValueWrapper;
import org.springframework.cache.transaction.TransactionAwareCacheManagerProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class FailSoftCacheTest {
    @Test void delayedWritesCannotReenterTheCacheNamespaceAfterRecoveryOrRestart() {
        var clock = new AtomicLong(1000);
        var handler = new FailSoftCacheErrorHandler(new SimpleMeterRegistry(), clock::get);
        String oldPrefix = handler.cachePrefix("contents");
        Cache cache = mock(Cache.class);
        when(cache.getName()).thenReturn("contents");
        handler.handleCacheEvictError(new org.springframework.dao.QueryTimeoutException("paused Redis"), cache, 1L);
        assertNotEquals(oldPrefix, handler.cachePrefix("contents"));
        clock.addAndGet(FailSoftCacheErrorHandler.QUARANTINE_MILLIS+1);
        assertFalse(handler.bypassing());
        assertNotEquals(oldPrefix, handler.cachePrefix("contents"));
        assertNotEquals(handler.cachePrefix("contents"),new FailSoftCacheErrorHandler(new SimpleMeterRegistry()).cachePrefix("contents"));
    }
    Cache raw;
    Cache safe;
    SimpleMeterRegistry meters;
    AtomicLong clock;
    FailSoftCacheErrorHandler errors;
    FailSoftCacheManager manager;
    @BeforeEach void setup() {
        raw = mock(Cache.class);
        when(raw.getName()).thenReturn("contents");
        CacheManager rawManager = mock(CacheManager.class);
        when(rawManager.getCache("contents")).thenReturn(raw);
        when(rawManager.getCacheNames()).thenReturn(List.of("contents"));
        meters = new SimpleMeterRegistry();
        clock = new AtomicLong(1000);
        errors = new FailSoftCacheErrorHandler(meters, clock::get);
        manager = new FailSoftCacheManager(rawManager, errors, meters);
        safe = manager.getCache("contents");
    }
    @Test void hitMissAndLoaderAreMeasuredAtApplicationReadWithoutRedisInfo() {
        when(raw.get(1L)).thenReturn(new SimpleValueWrapper("cached"));
        assertEquals("cached", safe.get(1L, String.class));
        assertEquals("loaded", safe.get(2L, () -> "loaded"));
        verify(raw).put(2L, "loaded");
        assertEquals(1, meters.get("cms.cache.hits").counter().count());
        assertEquals(1, meters.get("cms.cache.misses").counter().count());
        assertSame(safe, manager.getCache("contents"));
        assertEquals(List.of("contents"), manager.getCacheNames());
        assertNull(manager.getCache("absent"));
    }
    @Test void failedGetFallsBackToLoaderAndBypassesFurtherRedisCalls() {
        when(raw.get(1L)).thenThrow(new IllegalStateException("Redis offline"));
        assertEquals("postgres", safe.get(1L, () -> "postgres"));
        assertNull(safe.get(2L));
        verify(raw, never()).put(any(), any());
        verify(raw, never()).get(2L);
        assertEquals(1, meters.get("cms.cache.errors").tag("operation", "get").counter().count());
        assertEquals(1, meters.get("cms.cache.bypass").tag("operation", "get").counter().count());
        assertEquals(1, meters.get("cms.cache.bypass").tag("operation", "put").counter().count());
    }
    @Test void failedPutDoesNotTurnSuccessfulDatabaseReadIntoError() {
        doThrow(new IllegalStateException("Redis offline")).when(raw).put(1L, "postgres");
        assertEquals("postgres", safe.get(1L, () -> "postgres"));
        assertEquals(1, meters.get("cms.cache.errors").tag("operation", "put").counter().count());
        assertTrue(errors.bypassing());
    }
    @Test void failedDeferredEvictDoesNotEscapeAfterSqlCommitAndQuarantinesStaleValue() {
        doThrow(new IllegalStateException("Redis offline")).when(raw).evict(1L);
        Cache transactional = new TransactionAwareCacheManagerProxy(manager).getCache("contents");
        TransactionSynchronizationManager.initSynchronization();
        try {
            transactional.evict(1L);
            verify(raw, never()).evict(any());
            assertDoesNotThrow(() -> TransactionSynchronizationManager.getSynchronizations().forEach(s -> s.afterCommit()));
        } finally { TransactionSynchronizationManager.clearSynchronization(); }
        verify(raw).evict(1L);
        when(raw.get(1L)).thenReturn(new SimpleValueWrapper("stale"));
        assertNull(safe.get(1L));
        clock.addAndGet(FailSoftCacheErrorHandler.QUARANTINE_MILLIS - 1);
        assertNull(safe.get(1L));
        assertEquals(1, meters.get("cms.cache.errors").tag("operation", "evict").counter().count());
    }
    @Test void skippedInvalidationExtendsDeadlineAndRecoveryWaitsForOldEntriesTtl() {
        errors.handleCacheEvictError(new IllegalStateException("offline"), raw, 1L);
        clock.addAndGet(FailSoftCacheErrorHandler.QUARANTINE_MILLIS - 100);
        safe.evict(2L);
        clock.addAndGet(200);
        assertTrue(errors.bypassing());
        assertNull(safe.get(2L));
        verify(raw, never()).evict(2L);
        clock.addAndGet(FailSoftCacheErrorHandler.QUARANTINE_MILLIS);
        when(raw.get(2L)).thenReturn(null); // Redis TTL has removed the old entry before reads resume.
        assertNull(safe.get(2L));
        verify(raw).get(2L);
        assertFalse(errors.bypassing());
    }
    @Test void clearFailuresAndImmediateCacheOperationsAreFailSoft() {
        doThrow(new IllegalStateException("offline")).when(raw).clear();
        assertDoesNotThrow(() -> safe.clear());
        assertEquals(1, meters.get("cms.cache.errors").tag("operation", "clear").counter().count());
        assertFalse(safe.invalidate());
        assertFalse(safe.evictIfPresent(1L));
        assertNull(safe.putIfAbsent(1L, "value"));
        safe.clear();
        assertNull(safe.get(1L, String.class));
    }
    @Test void immediateEvictAndPutIfAbsentFailuresUseSameHandler() {
        when(raw.evictIfPresent(1L)).thenThrow(new IllegalStateException("offline"));
        assertFalse(safe.evictIfPresent(1L));
        assertEquals(1, meters.get("cms.cache.errors").tag("operation", "evict").counter().count());
        clock.addAndGet(FailSoftCacheErrorHandler.QUARANTINE_MILLIS);
        when(raw.putIfAbsent(2L, "v")).thenThrow(new IllegalStateException("offline"));
        assertNull(safe.putIfAbsent(2L, "v"));
        assertEquals(1, meters.get("cms.cache.errors").tag("operation", "put").counter().count());
        clock.addAndGet(FailSoftCacheErrorHandler.QUARANTINE_MILLIS);
        when(raw.invalidate()).thenThrow(new IllegalStateException("offline"));
        assertFalse(safe.invalidate());
        assertEquals(1, meters.get("cms.cache.errors").tag("operation", "clear").counter().count());
    }
    @Test void healthyImmediateOperationsWorkAndBusinessLoaderErrorsAreNotSwallowed() {
        when(raw.putIfAbsent(1L, "v")).thenReturn(new SimpleValueWrapper("old"));
        when(raw.evictIfPresent(1L)).thenReturn(true);
        when(raw.invalidate()).thenReturn(true);
        assertEquals("old", safe.putIfAbsent(1L, "v").get());
        assertTrue(safe.evictIfPresent(1L));
        assertTrue(safe.invalidate());
        safe.evict(2L);
        verify(raw).evict(2L);
        assertThrows(Cache.ValueRetrievalException.class, () -> safe.get(3L, () -> { throw new Exception("DB offline"); }));
        when(raw.get(4L)).thenReturn(new SimpleValueWrapper("wrong type"));
        assertThrows(IllegalStateException.class, () -> safe.get(4L, Integer.class));
        assertEquals("wrong type", safe.get(4L, () -> "unused"));
        assertEquals(raw.getNativeCache(), safe.getNativeCache());
    }
}
