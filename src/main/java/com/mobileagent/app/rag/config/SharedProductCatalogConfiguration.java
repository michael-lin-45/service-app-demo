package com.mobileagent.app.rag.config;

import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import java.nio.file.Path;

/** Shared product catalog bean used by recommendation and RAG consumers. */
@Configuration
public class SharedProductCatalogConfiguration {

    @Bean
    @ConditionalOnMissingBean(SharedProductCatalogReader.class)
    public SharedProductCatalogReader sharedProductCatalogReader(Environment environment) {
        String configuredPath = environment.getProperty(SharedProductCatalogReader.DATABASE_PROPERTY);
        if (configuredPath == null || configuredPath.isBlank()) {
            configuredPath = environment.getProperty(SharedProductCatalogReader.DATABASE_ENV);
        }
        if (configuredPath == null || configuredPath.isBlank()) {
            return new SharedProductCatalogReader();
        }
        return new SharedProductCatalogReader(Path.of(configuredPath));
    }
}
