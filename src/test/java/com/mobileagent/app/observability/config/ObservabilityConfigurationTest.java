package com.mobileagent.app.observability.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;

class ObservabilityConfigurationTest {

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
        String yaml = new ClassPathResource("application.yml")
                .getContentAsString(StandardCharsets.UTF_8);

        assertThat(yaml).doesNotContainPattern("api-key:\\s*\\$\\{[A-Z0-9_]+:[^}\\s]+}");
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
    void manualInstrumentationGatesGovernedContentAndNeverRecordsExceptionMessages() throws IOException {
        String chatModel = Files.readString(
                Path.of("src", "main", "java", "com", "mobileagent", "app", "observability",
                        "ObsChatModel.java"),
                StandardCharsets.UTF_8);
        String retriever = Files.readString(
                Path.of("src", "main", "java", "com", "mobileagent", "app", "observability",
                        "rag", "ObsDocumentRetriever.java"),
                StandardCharsets.UTF_8);
        String graphListener = Files.readString(
                Path.of("src", "main", "java", "com", "mobileagent", "app", "observability",
                        "trace", "GraphTraceLifecycleListener.java"),
                StandardCharsets.UTF_8);

        // v1.3 D1（0827）：ai.io.prompt / ai.io.response 允许存在，但必须由治理开关
        // （includePromptContent / includeCompletionContent，默认 off）守卫——
        // 治理通道是显式产品决策，关闭时零携带（B1/B8）。
        assertThat(chatModel).contains("includePromptContent");
        assertThat(chatModel).contains("includeCompletionContent");
        // 两次 prompt 写入（call/stream）都必须走 includePromptContent 守卫
        assertThat(chatModel.split("includePromptContent", -1)).hasSize(4);
        assertThat(chatModel.split("includeCompletionContent", -1)).hasSize(5);
        // 异常明文永不入 span（fail-closed 不变）
        assertThat(chatModel).doesNotContain(".recordException(");
        assertThat(retriever).doesNotContain("\"rag.query\"", ".recordException(");
        assertThat(graphListener).doesNotContain(".recordException(");
    }
}
