package com.mobileagent.app.observability.config;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import com.mobileagent.app.observability.PlatformInputs;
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
                "observability.trace.include-prompt", Boolean.class, false)).isTrue();
        assertThat(resolver.getProperty(
                "observability.trace.include-completion", Boolean.class, false)).isTrue();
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

    @org.junit.jupiter.api.Tag("platform-contract")
    @Test
    void collectorDemoConfigurationUsesTheSafeAuthoritativePipeline() throws IOException {
        String yaml = Files.readString(
                PlatformInputs.root().resolve(Path.of("observability", "otel-collector", "config-demo.yaml")),
                StandardCharsets.UTF_8);

        assertThat(yaml).doesNotContain("tail_sampling");
        assertThat(yaml).contains(
                "processors: [memory_limiter, transform/content_mask",
                "sending_queue:",
                "retry_on_failure:",
                "replace_pattern(attributes[\"gen_ai.input.messages\"]",
                "replace_pattern(attributes[\"ai.io.prompt\"]",
                "replace_pattern(attributes[\"ai.io.response\"]",
                "delete_matching_keys(attributes, \"(?i).*(password|authorization).*\")");

        // Traces retain governed prompt/response content after value-level masking.
        String traceSection = yaml.substring(
                yaml.indexOf("trace_statements:"),
                yaml.indexOf("log_statements:"));
        assertThat(traceSection).doesNotContain(
                "delete_key(attributes, \"ai.io.prompt\")",
                "delete_key(attributes, \"ai.io.response\")");

        String logSection = yaml.substring(
                yaml.indexOf("log_statements:"),
                yaml.indexOf("metric_statements:"));
        assertThat(logSection).contains(
                "delete_key(attributes, \"ai.io.prompt\")",
                "delete_key(attributes, \"ai.io.response\")");
    }

    @Test
    void logDestinationsUseTheFailClosedFilterAndOtlpUsesMdcAllowlist() throws IOException {
        String xml = new ClassPathResource("logback-spring.xml")
                .getContentAsString(StandardCharsets.UTF_8);

        // 脱敏必须覆盖**每一个**投递通道：漏掉任何一支，该通道就会静默吐出原始卡号/手机号。
        // 断言按 appender 逐个定位，刻意**不**数 "RedactingLogFilter" 出现总次数 —— 总数会被
        // 注释里的同名字符串污染（0913 加 FILE 支时即被自己的注释顶掉一次），而且"少了哪一支"定位不到。
        // 0913 起 FILE 支补齐：承接 application.yml 的 logging.file.name。
        List<String> appenders = declaredAppenders(xml);
        assertThat(appenders)
                .as("appender 清单变了就要同步本断言：新增通道必须一并挂上脱敏过滤器")
                .containsExactlyInAnyOrder("CONSOLE", "FILE", "OTLP");
        for (String appender : appenders) {
            assertThat(appenderBlock(xml, appender))
                    .as("appender %s 必须挂 fail-closed 脱敏过滤器", appender)
                    .contains("<filter class=\"com.mobileagent.app.observability.security.RedactingLogFilter\"/>");
        }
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

    /**
     * 取出指定 appender 的完整声明块（含嵌套内容），用于"某一支是否漏挂过滤器"这类定位断言。
     * appender 元素之间不嵌套（OTLP 只是被 springProfile 包住），非贪婪匹配到第一个 {@code </appender>} 即该块结束。
     */
    private static String appenderBlock(String xml, String appenderName) {
        int start = xml.indexOf("<appender name=\"" + appenderName + "\"");
        assertThat(start).as("未找到 appender %s", appenderName).isNotNegative();
        int end = xml.indexOf("</appender>", start);
        assertThat(end).as("appender %s 缺少结束标签", appenderName).isNotNegative();
        return xml.substring(start, end);
    }

    /** 列出 logback 配置里声明的全部 appender 名（按声明顺序）。 */
    private static List<String> declaredAppenders(String xml) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("<appender\\s+name=\"([^\"]+)\"")
                .matcher(xml);
        List<String> names = new java.util.ArrayList<>();
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }

    private PropertySourcesPropertyResolver applicationPropertyResolver() throws IOException {
        MutablePropertySources sources = new MutablePropertySources();
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        loader.load("application.yml", new ClassPathResource("application.yml"))
                .forEach(sources::addLast);
        return new PropertySourcesPropertyResolver(sources);
    }
}
