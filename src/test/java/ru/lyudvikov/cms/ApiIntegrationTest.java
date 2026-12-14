package ru.lyudvikov.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** End-to-end API checks against the configured PostgreSQL and Redis instances. */
@SpringBootTest
@AutoConfigureMockMvc
class ApiIntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired StringRedisTemplate redis;
    @Autowired FailSoftCacheErrorHandler cacheErrors;

    @Test
    void registrationAuthenticationAndValidation() throws Exception {
        String username = "reg" + UUID.randomUUID().toString().replace("-", "");
        var credentials = Map.of("username", username, "password", "strong-password-123");
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(credentials))).andExpect(status().isCreated());
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(credentials))).andExpect(status().isConflict());
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"username\":\"\",\"password\":\"x\"}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/contents").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/contents").header("Authorization", basic(username, "wrong"))
                .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/contents")).andExpect(status().isOk());
        mvc.perform(get("/api/contents/9223372036854775807")).andExpect(status().isNotFound());
    }

    private String account() throws Exception {
        String name = "user" + UUID.randomUUID().toString().replace("-", "");
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("username", name, "password", "strong-password-123"))))
                .andExpect(status().isCreated());
        return basic(name, "strong-password-123");
    }

    @Test
    void allContentTypesHaveWorkingCrudAndOwnerAuthorization() throws Exception {
        String owner = account();
        String other = account();
        for (String type : List.of("ARTICLE", "VIDEO", "PODCAST")) {
            Map<String, Object> input = content(type, "Created " + type);
            JsonNode created = send(post("/api/contents").header("Authorization", owner)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(input)), 201);
            long id = created.path("id").asLong();
            assertThat(id).isPositive();
            assertThat(created.path("type").asText()).isEqualTo(type);
            assertThat(created.path("author").path("username").asText()).startsWith("user");
            assertThat(created.path("publishedAt").asText()).isNotBlank();
            if (type.equals("ARTICLE")) assertThat(created.path("text").asText()).isEqualTo("Article text");
            if (type.equals("VIDEO")) assertThat(created.path("durationSeconds").asInt()).isEqualTo(120);
            if (type.equals("PODCAST")) assertThat(created.path("episodes")).hasSize(2);

            JsonNode fetched = send(get("/api/contents/" + id), 200);
            assertThat(fetched).isEqualTo(created);
            JsonNode cached = send(get("/api/contents/" + id), 200);
            assertThat(cached).isEqualTo(fetched);
            Long cacheTtl = redis.getExpire(cacheErrors.cachePrefix("contents") + id);
            assertThat(cacheTtl).as("content cache must have finite positive TTL").isPositive();

            input.put("title", "Updated " + type);
            mvc.perform(put("/api/contents/" + id).header("Authorization", other)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(input)))
                    .andExpect(status().isForbidden());
            mvc.perform(delete("/api/contents/" + id).header("Authorization", other))
                    .andExpect(status().isForbidden());
            send(put("/api/contents/" + id).header("Authorization", owner)
                    .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(input)), 200);
            JsonNode updated = send(get("/api/contents/" + id), 200);
            assertThat(updated.path("title").asText()).isEqualTo("Updated " + type);

            JsonNode page = send(get("/api/contents").param("type", type).param("size", "100"), 200);
            assertThat(page.path("items").findValuesAsText("type")).allMatch(type::equals);
            assertThat(page.path("items").findValues("id")).anyMatch(n -> n.asLong() == id);
            mvc.perform(delete("/api/contents/" + id).header("Authorization", owner))
                    .andExpect(status().isNoContent());
            mvc.perform(get("/api/contents/" + id)).andExpect(status().isNotFound());
            assertThat(redis.hasKey(cacheErrors.cachePrefix("contents") + id)).isFalse();
        }
    }

    @Test
    void redisViewsRankingAndDeletionAreConsistent() throws Exception {
        String owner = account();
        long first = send(post("/api/contents").header("Authorization", owner)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(content("ARTICLE", "Popular"))), 201)
                .path("id").asLong();
        long second = send(post("/api/contents").header("Authorization", owner)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(content("VIDEO", "Less popular"))), 201)
                .path("id").asLong();
        try {
            for (int i = 1; i <= 3; i++) {
                JsonNode result = send(post("/api/contents/" + first + "/view").header("User-Agent","visitor-"+i), 200);
                assertThat(result.path("views").asLong()).isEqualTo(i);
            }
            assertThat(send(post("/api/contents/"+first+"/view").header("User-Agent","visitor-1"),200).path("views").asLong()).isEqualTo(3);
            send(post("/api/contents/" + second + "/view"), 200);
            assertThat(send(get("/api/analytics/" + first), 200).path("views").asLong()).isEqualTo(3);
            assertThat(redis.opsForValue().get("{cms:analytics}:views:" + first)).isEqualTo("3");
            assertThat(redis.opsForZSet().score("{cms:analytics}:ranking", String.valueOf(first))).isEqualTo(3.0);
            assertThat(redis.getExpire("{cms:analytics}:events")).isPositive();
            JsonNode top = send(get("/api/analytics/top").param("limit", "100"), 200);
            assertThat(top.findValues("contentId")).anyMatch(n -> n.asLong() == first);
            double previous = Double.POSITIVE_INFINITY;
            for (JsonNode rank : top) {
                assertThat(rank.path("views").asDouble()).isLessThanOrEqualTo(previous);
                previous = rank.path("views").asDouble();
            }
            send(delete("/api/contents/" + first).header("Authorization", owner), 204);
            assertThat(redis.opsForZSet().score("{cms:analytics}:ranking", String.valueOf(first))).isNull();
            assertThat(redis.hasKey("{cms:analytics}:views:" + first)).isFalse();
            assertThat(send(get("/api/analytics/top").param("limit", "100"), 200).findValues("contentId"))
                    .noneMatch(n -> n.asLong() == first);
            mvc.perform(post("/api/contents/" + first + "/view")).andExpect(status().isNotFound());
        } finally {
            mvc.perform(delete("/api/contents/" + first).header("Authorization", owner));
            mvc.perform(delete("/api/contents/" + second).header("Authorization", owner));
        }
    }

    @Test
    void invalidPayloadsAndBoundsReturnClientErrors() throws Exception {
        String owner = account();
        for (String type : List.of("ARTICLE", "VIDEO", "PODCAST")) {
            mvc.perform(post("/api/contents").header("Authorization", owner)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(json.writeValueAsString(Map.of("type", type, "title", "Missing required fields"))))
                    .andExpect(status().isBadRequest());
        }
        var invalidEpisode = content("PODCAST", "Invalid episode");
        invalidEpisode.put("episodes", List.of(Map.of("title", "", "url", "not-url", "durationSeconds", -1)));
        mvc.perform(post("/api/contents").header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(invalidEpisode))).andExpect(status().isBadRequest());
        mvc.perform(post("/api/contents").header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"UNKNOWN\",\"title\":\"x\"}")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/contents").param("size", "0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/contents").param("page", "-1")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/analytics/top").param("limit", "0")).andExpect(status().isBadRequest());
        mvc.perform(get("/api/analytics/top").param("limit", "101")).andExpect(status().isBadRequest());
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk()).andExpect(jsonPath("$.openapi").exists());
    }

    private Map<String, Object> content(String type, String title) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("type", type);
        result.put("title", title);
        result.put("publishedAt", "2026-01-01T10:00:00Z");
        if (type.equals("ARTICLE")) result.put("text", "Article text");
        if (type.equals("VIDEO")) {
            result.put("url", "https://example.org/video.mp4");
            result.put("durationSeconds", 120);
        }
        if (type.equals("PODCAST")) {
            result.put("url", "https://example.org/podcast.mp3");
            result.put("episodes", List.of(
                    Map.of("title", "Episode one", "url", "https://example.org/1.mp3", "durationSeconds", 60),
                    Map.of("title", "Episode two", "url", "https://example.org/2.mp3", "durationSeconds", 90)));
        }
        return result;
    }

    private static String basic(String username, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password)
                .getBytes(StandardCharsets.UTF_8));
    }

    private JsonNode send(MockHttpServletRequestBuilder request, int statusCode) throws Exception {
        String body = mvc.perform(request).andExpect(status().is(statusCode)).andReturn()
                .getResponse().getContentAsString();
        return body.isBlank() ? json.nullNode() : json.readTree(body);
    }
}
