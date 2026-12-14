package ru.lyudvikov.cms;

import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.cache.RedisCacheManager;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.CachingConfigurer;
import org.springframework.cache.transaction.TransactionAwareCacheManagerProxy;

@Configuration
public class CacheConfig implements CachingConfigurer {
    private final MeterRegistry meters;
    public CacheConfig(MeterRegistry meters) { this.meters = meters; }
    @Override @Bean
    public FailSoftCacheErrorHandler errorHandler() { return new FailSoftCacheErrorHandler(meters); }

    @Bean
    CacheManager cacheManager(RedisConnectionFactory connectionFactory, ObjectMapper mapper,
                              FailSoftCacheErrorHandler errors) {
        var serializer = new Jackson2JsonRedisSerializer<>(mapper, ApiModels.ContentResponse.class);
        var config = RedisCacheConfiguration.defaultCacheConfig()
            .computePrefixWith(errors::cachePrefix)
            .entryTtl(Duration.ofMinutes(5)).disableCachingNullValues()
            .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(serializer));
        // Catch failures INSIDE transaction-aware deferred callbacks, not only in CacheInterceptor.
        var raw = RedisCacheManager.builder(connectionFactory).cacheDefaults(config).build();
        raw.afterPropertiesSet();
        return new TransactionAwareCacheManagerProxy(new FailSoftCacheManager(raw, errors, meters));
    }
}
