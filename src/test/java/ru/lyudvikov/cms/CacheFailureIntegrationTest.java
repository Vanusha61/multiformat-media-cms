package ru.lyudvikov.cms;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.cache.transaction.TransactionAwareCacheManagerProxy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real PostgreSQL commit + failed underlying cache operations; no network outage manipulation required. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(CacheFailureIntegrationTest.OfflineCache.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class CacheFailureIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired ContentRepository contents;
    @Autowired MeterRegistry meters;

    @Test void putAndDeleteRemainSuccessfulAfterDeferredCacheInvalidationFailure() throws Exception {
        String username = "cachetest_" + UUID.randomUUID().toString().replace("-", "");
        String password = "password-123456";
        String auth = "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("username", username, "password", password))))
                .andExpect(status().isCreated());
        String original = mapper.writeValueAsString(Map.of("type", "ARTICLE", "title", "original", "text", "body"));
        var response = mvc.perform(post("/api/contents").header("Authorization", auth)
                .contentType(MediaType.APPLICATION_JSON).content(original))
                .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        long id = mapper.readTree(response).path("id").asLong();
        try {
            // First cache operation is deferred eviction. Its failure happens AFTER the PostgreSQL commit.
            String update = mapper.writeValueAsString(Map.of("type", "ARTICLE", "title", "updated", "text", "new body"));
            mvc.perform(put("/api/contents/" + id).header("Authorization", auth)
                    .contentType(MediaType.APPLICATION_JSON).content(update))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.title").value("updated"));
            assertEquals("updated", contents.findById(id).orElseThrow().getTitle());
            assertEquals(1, meters.get("cms.cache.errors").tag("operation", "evict").counter().count());
            mvc.perform(get("/api/contents/" + id)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.title").value("updated"));
            assertTrue(meters.get("cms.cache.bypass").tag("operation", "get").counter().count() > 0);
            mvc.perform(delete("/api/contents/" + id).header("Authorization", auth)).andExpect(status().isNoContent());
            assertFalse(contents.existsById(id));
            mvc.perform(delete("/api/contents/" + id).header("Authorization", auth)).andExpect(status().isNotFound());
            mvc.perform(get("/api/contents/" + id)).andExpect(status().isNotFound());
        } finally { contents.deleteById(id); }
    }

    @TestConfiguration
    static class OfflineCache {
        @Bean @Primary CacheManager simulatedOfflineCache(FailSoftCacheErrorHandler errors, MeterRegistry meters) {
            Cache raw = mock(Cache.class);
            when(raw.getName()).thenReturn("contents");
            when(raw.get(any())).thenThrow(new IllegalStateException("simulated Redis cache outage"));
            doThrow(new IllegalStateException("simulated Redis cache outage")).when(raw).put(any(), any());
            doThrow(new IllegalStateException("simulated Redis cache outage")).when(raw).evict(any());
            CacheManager rawManager = mock(CacheManager.class);
            when(rawManager.getCache("contents")).thenReturn(raw);
            return new TransactionAwareCacheManagerProxy(new FailSoftCacheManager(rawManager, errors, meters));
        }
    }
}
