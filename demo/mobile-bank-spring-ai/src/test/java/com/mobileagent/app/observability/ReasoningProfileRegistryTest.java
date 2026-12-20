package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static com.mobileagent.app.observability.ReasoningFrameDecoder.Kind.RAW_REASONING;
import static com.mobileagent.app.observability.ReasoningFrameDecoder.Kind.VENDOR_SUMMARY;
import static com.mobileagent.app.observability.ReasoningFrameDecoder.Profile.*;
import static com.mobileagent.app.observability.ReasoningProfileRegistry.Mode.*;
import static com.mobileagent.app.observability.ReasoningProfileRegistry.Protocol.*;
import static com.mobileagent.app.observability.ReasoningProfileRegistry.State.*;
import static com.mobileagent.app.observability.ReasoningProfileRegistry.Vendor.*;
import static com.mobileagent.app.observability.ReasoningResponsesStream.Sequence.CONTIGUOUS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReasoningProfileRegistryTest {
    private static final URI ROUTE = URI.create("https://bank-gateway.invalid/v1/chat/completions");
    private static final ReasoningResponsesStream.Limits LIMITS = new ReasoningResponsesStream.Limits(10, 4096, 512);
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void requiresExactProviderProtocolEndpointSnapshotAndMode() {
        var expected = route(QWEN, CHAT, ROUTE, "qwen-fixed-2026", STREAM);
        var entry = binding("qwen-stream", expected, QWEN_CHAT, true, null);
        var registry = new ReasoningProfileRegistry(List.of(entry));

        assertThat(registry.select(expected).state()).isEqualTo(BOUND);
        assertThat(registry.select(expected).binding()).contains(entry);
        for (var changed : List.of(route(ARK, CHAT, ROUTE, expected.model(), STREAM),
                route(QWEN, RESPONSES, ROUTE, expected.model(), STREAM),
                route(QWEN, CHAT, URI.create("https://bank-gateway.invalid/v2/chat/completions"), expected.model(), STREAM),
                route(QWEN, CHAT, URI.create("https://other-gateway.invalid/v1/chat/completions"), expected.model(), STREAM),
                route(QWEN, CHAT, ROUTE, "qwen-fixed-2026-latest", STREAM),
                route(QWEN, CHAT, ROUTE, expected.model(), SYNC))) {
            assertThat(registry.select(changed).state()).isEqualTo(UNREGISTERED);
            assertThat(registry.select(changed).binding()).isEmpty();
        }
    }

    @Test
    void sameChatFieldIsRawOrSummaryOnlyThroughRegisteredDialect() throws Exception {
        var qwen = route(QWEN, CHAT, ROUTE, "fixed", STREAM);
        var ark = route(ARK, CHAT, ROUTE, "fixed", STREAM);
        var registry = new ReasoningProfileRegistry(List.of(binding("raw", qwen, QWEN_CHAT, true, null),
                binding("summary", ark, ARK_SUMMARIZED_CHAT, true, null)));
        var frame = json.readTree("""
                {"model":"fixed","choices":[{"delta":{"reasoning_content":"synthetic", "content":"answer"}}]}
                """);
        var before = frame.deepCopy();
        assertThat(registry.select(qwen).decode(frame)).extracting(ReasoningFrameDecoder.Part::kind).containsExactly(RAW_REASONING);
        assertThat(registry.select(ark).decode(frame)).extracting(ReasoningFrameDecoder.Part::kind).containsExactly(VENDOR_SUMMARY);
        assertThat(frame).isEqualTo(before);
    }

    @Test
    void disabledAndUnregisteredRoutesNeverDecodeOrOpenStreams() throws Exception {
        URI endpoint = URI.create("https://example.invalid/v1/responses");
        var fixed = route(OPENAI, RESPONSES, endpoint, "fixed", STREAM);
        var registry = new ReasoningProfileRegistry(List.of(binding("off", fixed, OPENAI_RESPONSES, false, CONTIGUOUS)));
        var frame = json.readTree("""
                {"type":"response.reasoning_summary_text.delta","item_id":"r1","summary_index":0,"delta":"secret"}
                """);
        var disabled = registry.select(fixed);
        var absent = registry.select(route(OPENAI, RESPONSES, endpoint, "different", STREAM));
        assertThat(disabled.state()).isEqualTo(DISABLED);
        assertThat(absent.state()).isEqualTo(UNREGISTERED);
        for (var selection : List.of(disabled, absent)) {
            assertThat(selection.decode(frame)).isEmpty();
            assertThat(selection.binding()).isEmpty();
            assertThat(selection.openResponsesStream(LIMITS)).isEmpty();
        }
    }

    @Test
    void conflictsAndProtocolIncompatibleRegistrationsFailClosed() {
        var qwen = route(QWEN, CHAT, ROUTE, "fixed", STREAM);
        var first = binding("capture", qwen, QWEN_CHAT, true, null);
        var sameRoute = binding("second", qwen, QWEN_CHAT, false, null);
        var sameId = binding("capture", route(QWEN, CHAT, ROUTE, "another", STREAM), QWEN_CHAT, true, null);
        assertThatThrownBy(() -> new ReasoningProfileRegistry(List.of(first, sameRoute))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ReasoningProfileRegistry(List.of(first, sameId))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> binding("mismatch", qwen, ARK_SUMMARIZED_CHAT, true, null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> binding("bad-policy", qwen, QWEN_CHAT, true, CONTIGUOUS)).isInstanceOf(IllegalArgumentException.class);
        var response = route(OPENAI, RESPONSES, URI.create("https://example.invalid/v1/responses"), "fixed", STREAM);
        assertThatThrownBy(() -> binding("no-sequence", response, OPENAI_RESPONSES, true, null)).isInstanceOf(IllegalArgumentException.class);
        var interactions = route(GEMINI, INTERACTIONS, URI.create("https://example.invalid/v1/interactions"), "fixed", SYNC);
        assertThatThrownBy(() -> binding("not-covered", interactions, GEMINI_INTERACTIONS, true, null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsUnsafeEndpointIdentityWithoutEchoingItsContents() {
        for (String input : List.of("https://identity:synthetic-key@gateway.invalid/v1/chat/completions",
                "https://gateway.invalid/v1/chat/completions?key=synthetic-key", "https://gateway.invalid/v1/../chat/completions",
                "https://gateway.invalid/v1/chat/completions#test", "http://gateway.invalid/v1/chat/completions",
                "//gateway.invalid/v1/chat/completions")) {
            assertThatThrownBy(() -> route(QWEN, CHAT, URI.create(input), "fixed", STREAM))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("Invalid configured model endpoint");
        }
        assertThat(route(QWEN, CHAT, ROUTE, "private-model", STREAM).toString())
                .doesNotContain("private-model", "bank-gateway.invalid");
    }

    @Test
    void mismatchedResponseModelCannotChangeOrUseTrustedProfile() throws Exception {
        var qwen = route(QWEN, CHAT, ROUTE, "fixed", STREAM);
        var registry = new ReasoningProfileRegistry(List.of(binding("raw", qwen, QWEN_CHAT, true, null)));
        var selected = registry.select(qwen);
        var wrong = json.readTree("""
                {"model":"other-model","choices":[{"delta":{"reasoning_content":"private-marker","content":"answer"}}]}
                """);
        assertThat(selected.state()).isEqualTo(BOUND);
        assertThat(selected.decode(wrong)).isEmpty();
        assertThat(wrong.path("choices").path(0).path("delta").path("content").asText()).isEqualTo("answer");
        assertThat(selected.openResponsesStream(LIMITS)).isEmpty();
    }

    @Test
    void actualLoopbackSseBindsOnlyTheRequestedProfileAndPreservesTheBusinessWire() throws Exception {
        String wire = """
                data: {"sequence_number":0,"type":"response.created","response":{"id":"call","model":"fixed"}}

                data: {"sequence_number":1,"type":"response.reasoning_summary_text.delta","item_id":"r1","summary_index":0,"delta":"概要"}

                data: {"sequence_number":2,"type":"response.output_text.delta","delta":"business answer"}

                data: {"sequence_number":3,"type":"response.reasoning_summary_text.done","item_id":"r1","summary_index":0,"text":"概要"}

                data: {"sequence_number":4,"type":"response.completed","response":{"id":"call","status":"completed","model":"fixed"}}

                """;
        byte[] wireBytes = wire.getBytes(StandardCharsets.UTF_8);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/responses", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
                exchange.sendResponseHeaders(200, wireBytes.length);
                exchange.getResponseBody().write(wireBytes);
            }
        });
        server.start();
        try {
            URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses");
            var fixed = route(OPENAI, RESPONSES, endpoint, "fixed", STREAM);
            var registry = new ReasoningProfileRegistry(List.of(binding("loopback", fixed, OPENAI_RESPONSES, true, CONTIGUOUS)));
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(3))
                    .POST(HttpRequest.BodyPublishers.ofString("{\"model\":\"fixed\",\"stream\":true}")).build();
            var response = client().send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var responseBody = response.body()) {
                assertThat(response.statusCode()).isEqualTo(200);
                assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type ->
                        assertThat(type).startsWith("text/event-stream"));
                var actual = responseBody.readAllBytes();
                var observed = registry.select(fixed).openResponsesStream(LIMITS).orElseThrow();
                var substituted = registry.select(fixed).openResponsesStream(LIMITS).orElseThrow();
                new String(actual, StandardCharsets.UTF_8).lines().filter(line -> line.startsWith("data: "))
                        .forEach(line -> {
                            String data = line.substring(6);
                            observed.accept(data.getBytes(StandardCharsets.UTF_8));
                            String candidate = data.contains("\"response.completed\"")
                                    ? data.replace("\"model\":\"fixed\"", "\"model\":\"wrong\"") : data;
                            substituted.accept(candidate.getBytes(StandardCharsets.UTF_8));
                        });
                var result = observed.finish().orElseThrow();
                assertThat(result.failure()).isNull();
                assertThat(result.parts()).extracting(ReasoningFrameDecoder.Part::text).containsExactly("概要");
                var mismatch = substituted.finish().orElseThrow();
                assertThat(mismatch.failure()).isEqualTo(ReasoningResponsesStream.Failure.RESPONSE_MISMATCH);
                assertThat(mismatch.parts()).isEmpty();
                assertThat(actual).isEqualTo(wireBytes);
            }
        } finally {
            server.stop(0);
        }
    }

    private static HttpClient client() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).proxy(new ProxySelector() {
            @Override public List<Proxy> select(URI uri) { return List.of(Proxy.NO_PROXY); }
            @Override public void connectFailed(URI uri, SocketAddress address, java.io.IOException failure) { }
        }).build();
    }

    private static ReasoningProfileRegistry.Route route(ReasoningProfileRegistry.Vendor vendor,
            ReasoningProfileRegistry.Protocol protocol, URI endpoint, String model, ReasoningProfileRegistry.Mode mode) {
        return new ReasoningProfileRegistry.Route(vendor, protocol, endpoint, model, mode);
    }

    private static ReasoningProfileRegistry.Binding binding(String id, ReasoningProfileRegistry.Route route,
            ReasoningFrameDecoder.Profile dialect, boolean enabled, ReasoningResponsesStream.Sequence sequence) {
        return new ReasoningProfileRegistry.Binding(id, "v1", route, dialect, enabled, sequence);
    }
}
