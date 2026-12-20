package com.mobileagent.app.memory;

import java.net.URI;
import java.net.URISyntaxException;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.data.redis.RedisConnectionDetails;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "memory.storage.hot", havingValue = "REDIS")
public class BankRedisHotRepositoryConfig {

    private static final Logger log = LoggerFactory.getLogger(BankRedisHotRepositoryConfig.class);
    private static final String TLS_UNSUPPORTED = "TLS Redis is unsupported by the bank hot repository binding";

    @Bean(destroyMethod = "shutdown")
    RedissonClient bankHotRepositoryRedisClient(RedisConnectionDetails connection, RedisProperties properties)
            throws URISyntaxException {
        String url = properties.getUrl();
        boolean tlsUrl = url != null && "rediss".equalsIgnoreCase(URI.create(url).getScheme());
        if (tlsUrl || properties.getSsl().isEnabled()) {
            log.error(TLS_UNSUPPORTED);
            throw new IllegalStateException(TLS_UNSUPPORTED);
        }

        var server = connection.getStandalone();
        if (server == null || connection.getSentinel() != null || connection.getCluster() != null
                || server.getSslBundle() != null) {
            throw new IllegalStateException("Bank Redis hot repository requires standalone Redis without a custom SSL bundle");
        }

        var address = new URI("redis", null, server.getHost(), server.getPort(), null, null, null);
        var config = new Config();
        config.useSingleServer()
                .setAddress(address.toString())
                .setDatabase(server.getDatabase())
                .setUsername(connection.getUsername())
                .setPassword(connection.getPassword());
        return Redisson.create(config);
    }
}
