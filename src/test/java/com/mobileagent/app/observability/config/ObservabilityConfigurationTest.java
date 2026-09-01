package com.mobileagent.app.observability.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySourcesPropertyResolver;

import static org.assertj.core.api.Assertions.assertThat;

class ObservabilityConfigurationTest {

    private static final List<String> MODEL_CREDENTIAL_KEYS = List.of(
            "models.domain.api-key",
            "models.context.api-key",
            "models.intent.api-key",
            "models.param-extract.api-key",
            "models.wealth-interpret.api-key",
            "models.wealth-purchase.api-key",
            "models.chat.api-key",
            "models.orch-planner.api-key",
            "models.orch.api-key",
            "models.decompose.api-key");

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(ObservabilityConfiguration.class);

    @Test
    void sensitivePayloadIsDisabledByDefault() {
        contextRunner.run(context -> {
            assertThat(context).hasSingleBean(ObservabilityProperties.class);
            ObservabilityProperties properties = context.getBean(ObservabilityProperties.class);

            assertThat(properties.trace().includePrompt()).isFalse();
            assertThat(properties.trace().includeCompletion()).isFalse();
            assertThat(properties.trace().includeGraphState()).isFalse();
        });
    }

    @Test
    void bindsExplicitSafeOverrides() {
        contextRunner
                .withPropertyValues(
                        "observability.trace.enabled=false",
                        "observability.session.transport=http",
                        "observability.metrics.query-source=sql")
                .run(context -> {
                    ObservabilityProperties properties = context.getBean(ObservabilityProperties.class);

                    assertThat(properties.trace().enabled()).isFalse();
                    assertThat(properties.session().transport()).isEqualTo("http");
                    assertThat(properties.metrics().querySource()).isEqualTo("sql");
                });
    }

    @Test
    void applicationConfigurationDoesNotContainFallbackModelCredentials() throws IOException {
        PropertySourcesPropertyResolver resolver = applicationPropertyResolver();
        List<String> keysWithFallbackValues = MODEL_CREDENTIAL_KEYS.stream()
                .filter(key -> !resolver.getProperty(key, "").isBlank())
                .toList();

        // Only report logical property names on failure; credential values must never reach test output.
        assertThat(keysWithFallbackValues).isEmpty();
        assertThat(resolver.getProperty(
                "observability.trace.include-prompt", Boolean.class, false)).isFalse();
        assertThat(resolver.getProperty(
                "observability.trace.include-completion", Boolean.class, false)).isFalse();
    }

    @Test
    void applicationErrorResponsesDoNotExposeInternalDetails() throws IOException {
        String yaml = new ClassPathResource("application.yml")
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(yaml).doesNotContain("include-exception: true");
        assertThat(yaml).doesNotContain("include-message: always");
        assertThat(yaml).contains("include-stacktrace: never");
    }

    @Test
    void applicationUsesDeltaOtlpMetricsWithoutRedisRepositoryScanning() throws IOException {
        PropertySourcesPropertyResolver resolver = applicationPropertyResolver();

        assertThat(resolver.getProperty(
                "management.otlp.metrics.export.aggregation-temporality"))
                .isEqualTo("delta");
        assertThat(resolver.getProperty(
                "spring.data.redis.repositories.enabled", Boolean.class, true))
                .isFalse();
    }

    @Test
    void collectorDemoConfigurationUsesTheSafeAuthoritativePipeline() throws IOException {
        String yaml = Files.readString(
                Path.of("observability", "otel-collector", "config-demo.yaml"),
                StandardCharsets.UTF_8);

        assertThat(yaml).doesNotContain("tail_sampling");
        assertThat(yaml).contains("processors: [memory_limiter, transform/redact");
        assertThat(yaml).contains("sending_queue:");
        assertThat(yaml).contains("retry_on_failure:");
        assertThat(yaml).contains(
                "delete_key(span.attributes, \"rag.query\")",
                "delete_key(span.attributes, \"exception.message\")",
                "delete_key(span.attributes, \"gen_ai.prompt\")",
                "delete_key(span.attributes, \"gen_ai.input.messages\")");

        // v1.3 D1（0827）治理通道：DEMO collector 对治理键 ai.io.* 放行
        // （上游 include-prompt/include-completion 开关控制写入，DEMO 显式 on）；
        // 日志通道仍全量删除，trace 通道仅治理键例外。
        String traceSection = yaml.substring(
                yaml.indexOf("trace_statements:"),
                yaml.indexOf("log_statements:"));
        assertThat(traceSection).doesNotContain("delete_key(span.attributes, \"ai.io.prompt\")");
        assertThat(traceSection).doesNotContain("delete_key(span.attributes, \"ai.io.response\")");
        assertThat(yaml).contains(
                "delete_key(log.attributes, \"ai.io.prompt\")",
                "delete_key(log.attributes, \"ai.io.response\")");
    }

    @Test
    void bothLogDestinationsUseTheFailClosedFilterAndMdcAllowlist() throws IOException {
        String xml = new ClassPathResource("logback-spring.xml")
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(xml.split("RedactingLogFilter", -1)).hasSize(3);
        assertThat(xml)
                .contains("<captureMdcAttributes>traceId,spanId,agent.layer,intent</captureMdcAttributes>")
                .doesNotContain("<captureMdcAttributes>*</captureMdcAttributes>");
    }

    @Test
    void manualInstrumentationNeverRecordsExceptionMessages() throws IOException {
        String retriever = Files.readString(
                Path.of("src", "main", "java", "com", "mobileagent", "app", "observability",
                        "rag", "ObsDocumentRetriever.java"),
                StandardCharsets.UTF_8);
        String graphListener = Files.readString(
                Path.of("src", "main", "java", "com", "mobileagent", "app", "observability",
                        "trace", "GraphTraceLifecycleListener.java"),
                StandardCharsets.UTF_8);

        assertThat(retriever).doesNotContain("\"rag.query\"", ".recordException(");
        assertThat(graphListener).doesNotContain(".recordException(");
    }

    private PropertySourcesPropertyResolver applicationPropertyResolver() throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        loader.load("application.yml", new ClassPathResource("application.yml"))
                .forEach(sources::addLast);
        return new PropertySourcesPropertyResolver(sources);
    }
}
