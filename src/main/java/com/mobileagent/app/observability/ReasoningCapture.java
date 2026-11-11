package com.mobileagent.app.observability;

import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.ExchangeFilterFunction;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Captures the independent SenseNova response field without consuming the business stream. */
public final class ReasoningCapture {
    public static final String CONTEXT_KEY = "mobileagent.reasoning.capture.sink";
    public static final String SUMMARY_VERSION = "saa-recommend-topics-v1";
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private static final int MAX_FRAME_BYTES = 64 * 1024;
    private static final int MAX_EVIDENCE_FRAGMENTS = 128;
    private static final SecureRandom EVIDENCE_RANDOM = new SecureRandom();
    private static final boolean EVIDENCE_ENABLED = "true".equalsIgnoreCase(
            System.getenv("OBS_REASONING_FRAGMENT_EVIDENCE_ENABLED"));
    private static final ThreadLocal<Sink> CURRENT = new ThreadLocal<>();
    private final ReasoningProfileRegistry registry;

    public ReasoningCapture() {
        this(null);
    }

    private ReasoningCapture(ReasoningProfileRegistry registry) {
        this.registry = registry;
    }

    public static ReasoningCapture disabled() {
        return new ReasoningCapture(new ReasoningProfileRegistry(List.of()));
    }

    public static ReasoningCapture boundSenseNovaChat(String id, String revision, String endpoint, String model) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("Profile identifier required");
        URI uri = URI.create(endpoint);
        return new ReasoningCapture(new ReasoningProfileRegistry(List.of(
                chatBinding(id + "-call", revision, uri, model, ReasoningProfileRegistry.Mode.SYNC),
                chatBinding(id + "-stream", revision, uri, model, ReasoningProfileRegistry.Mode.STREAM))));
    }

    private static ReasoningProfileRegistry.Binding chatBinding(String id, String revision, URI endpoint,
                                                               String model, ReasoningProfileRegistry.Mode mode) {
        return new ReasoningProfileRegistry.Binding(id, revision, route(endpoint, model, mode),
                ReasoningFrameDecoder.Profile.SENSENOVA_CHAT, true, null);
    }

    private static ReasoningProfileRegistry.Route route(URI endpoint, String model, ReasoningProfileRegistry.Mode mode) {
        return new ReasoningProfileRegistry.Route(ReasoningProfileRegistry.Vendor.SENSENOVA,
                ReasoningProfileRegistry.Protocol.CHAT, endpoint, model, mode);
    }

    public enum Provider {
        SENSENOVA(ReasoningFrameDecoder.Profile.SENSENOVA_CHAT),
        OPENAI_COMPAT_REASONING_CONTENT(ReasoningFrameDecoder.Profile.QWEN_CHAT);

        private final ReasoningFrameDecoder.Profile dialect;
        private final String field;

        Provider(ReasoningFrameDecoder.Profile dialect) {
            this.dialect = dialect;
            this.field = dialect.chatField;
        }
    }

    public record Snapshot(boolean sawField, int fragments, int emptyFragments,
                           long firstOffsetMs, long lastOffsetMs, String summary, FragmentEvidence evidence) {}

    public record FragmentDigest(int utf8Bytes, String hmacSha256) {}
    public record FragmentEvidence(String sourcePath, String providerCallId, List<FragmentDigest> fragments) {}

    record FrameShape(String fieldPath, String fieldType, int valueBytes, boolean nonEmpty) {}

    /** One instance per actual call or stream subscription. */
    public static final class Sink {
        private final long startNanos = System.nanoTime();
        private final Provider provider;
        private final boolean streaming;
        private final boolean summarize;
        private final java.util.function.Consumer<FrameShape> evidence;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private final ByteArrayOutputStream frame = new ByteArrayOutputStream();
        private final java.util.Set<Topic> topics = java.util.EnumSet.noneOf(Topic.class);
        private int fragments;
        private int emptyFragments;
        private long firstOffsetMs = -1;
        private long lastOffsetMs = -1;
        private boolean sawField;
        private boolean oversized;
        private boolean finished;
        private String topicTail = "";
        private final List<FragmentDigest> digests = new ArrayList<>();
        private Mac fragmentMac;
        private String wireCallId;
        private String sdkCallId;
        private boolean conflictingCallId;
        private ReasoningCapture owner;
        private String requestedModel;
        private String expectedResponseModel;
        private boolean rejected;

        public Sink(Provider provider, boolean streaming, boolean summarize) {
            this(provider, streaming, summarize, null);
        }

        Sink(Provider provider, boolean streaming, boolean summarize, java.util.function.Consumer<FrameShape> evidence) {
            this.evidence = evidence;
            this.provider = provider;
            this.streaming = streaming;
            this.summarize = summarize;
            this.fragmentMac = EVIDENCE_ENABLED && provider == Provider.SENSENOVA ? newFragmentMac() : null;
        }

        private static Mac newFragmentMac() {
            byte[] key = new byte[32];
            EVIDENCE_RANDOM.nextBytes(key);
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(key, "HmacSHA256"));
                return mac;
            } catch (java.security.GeneralSecurityException e) {
                return null;
            } finally {
                Arrays.fill(key, (byte) 0);
            }
        }

        synchronized void bindSdkCallId(String id) {
            if (fragmentMac == null || id == null || id.isBlank()) return;
            if (sdkCallId != null && !sdkCallId.equals(id)) conflictingCallId = true;
            sdkCallId = id;
        }

        private void digestFragment(JsonNode root, String fragment) {
            if (fragmentMac == null) return;
            String id = root.path("id").asText("");
            if (id.isBlank() || (wireCallId != null && !wireCallId.equals(id))) conflictingCallId = true;
            wireCallId = id;
            if (digests.size() == MAX_EVIDENCE_FRAGMENTS) {
                digests.clear();
                fragmentMac = null;
                return;
            }
            byte[] bytes = fragment.getBytes(StandardCharsets.UTF_8);
            try {
                digests.add(new FragmentDigest(bytes.length, HexFormat.of().formatHex(fragmentMac.doFinal(bytes))));
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        }

        synchronized void feed(byte[] bytes) {
            if (finished || rejected) return;
            for (byte value : bytes) {
                if (rejected) break;
                if (streaming && value == '\n') {
                    finishLine();
                } else if (!oversized) {
                    if (line.size() + frame.size() >= MAX_FRAME_BYTES) {
                        oversized = true;
                        line.reset();
                        frame.reset();
                        if (streaming) line.write(1);
                    } else {
                        line.write(value);
                    }
                } else if (streaming) {
                    // Remember whether the next line is empty, without retaining its contents.
                    if (value != '\r' && line.size() == 0) line.write(1);
                }
            }
        }

        private void finishLine() {
            byte[] bytes = line.toByteArray();
            line.reset();
            if (bytes.length == 0 || bytes.length == 1 && bytes[0] == '\r') {
                finishFrame();
                return;
            }
            if (oversized) return;
            String value = new String(bytes, StandardCharsets.UTF_8);
            if (value.startsWith("data:")) {
                if (frame.size() > 0) frame.write('\n');
                byte[] data = value.substring(5).getBytes(StandardCharsets.UTF_8);
                if (frame.size() + data.length > MAX_FRAME_BYTES) {
                    oversized = true;
                    frame.reset();
                } else {
                    frame.writeBytes(data);
                }
            }
        }

        private void finishFrame() {
            if (!oversized && frame.size() > 0) observe(frame.toByteArray());
            frame.reset();
            oversized = false;
        }

        private void observe(byte[] bytes) {
            try {
                JsonNode root = JSON.readTree(bytes);
                if (root == null) return;
                if (expectedResponseModel != null && !ReasoningFrameDecoder.matchesResponseModel(root, expectedResponseModel)) {
                    reject();
                    return;
                }
                JsonNode field = ReasoningFrameDecoder.chatChoiceField(root, 0, streaming, provider.dialect);
                if (evidence != null) {
                    boolean textual = field != null && field.isTextual();
                    evidence.accept(new FrameShape("choices[0]." + (streaming ? "delta." : "message.") + provider.field,
                            field == null ? "MISSING" : field.getNodeType().name(),
                            textual ? field.textValue().getBytes(StandardCharsets.UTF_8).length : 0,
                            textual && !field.textValue().isBlank()));
                }
                if (field == null || !(field.isTextual() || field.isNull())) return;
                sawField = true;
                if (field.isNull() || field.textValue().isBlank()) {
                    emptyFragments++;
                    return;
                }
                long offset = (System.nanoTime() - startNanos) / 1_000_000L;
                fragments++;
                if (firstOffsetMs < 0) firstOffsetMs = offset;
                lastOffsetMs = offset;
                digestFragment(root, field.textValue());
                if (summarize) collectTopics(field.textValue());
            } catch (java.io.IOException ignored) {
                if (evidence != null) evidence.accept(new FrameShape("", "NON_JSON", 0, false));
                // Invalid or non-JSON frames do not create reasoning observations.
            }
        }

        private void collectTopics(String fragment) {
            String text = topicTail + fragment;
            for (Topic topic : Topic.values()) {
                if (topic.terms.stream().anyMatch(text::contains)) topics.add(topic);
            }
            topicTail = text.substring(Math.max(0, text.length() - 12));
        }

        public synchronized Snapshot snapshot() {
            if (rejected) return new Snapshot(false, 0, 0, -1, -1, null, null);
            if (!finished) {
                if (streaming) {
                    if (line.size() > 0) finishLine();
                    finishFrame();
                } else if (!oversized && line.size() > 0) {
                    observe(line.toByteArray());
                }
                line.reset();
                frame.reset();
                topicTail = "";
                fragmentMac = null;
                finished = true;
            }
            String summary = topics.isEmpty() ? null : "推理片段提及：" + topics.stream()
                    .map(topic -> topic.label).collect(java.util.stream.Collectors.joining("、")) + "。";
            FragmentEvidence evidence = fragments > 0 && fragments == digests.size() && !conflictingCallId
                    && sdkCallId != null && sdkCallId.equals(wireCallId)
                    ? new FragmentEvidence("choices[0]." + (streaming ? "delta." : "message.") + provider.field,
                            sdkCallId, List.copyOf(digests)) : null;
            return new Snapshot(sawField, fragments, emptyFragments, firstOffsetMs, lastOffsetMs, summary, evidence);
        }

        private synchronized void expectModel(String model) {
            expectedResponseModel = model;
        }

        private synchronized void reject() {
            rejected = true;
            fragments = 0;
            emptyFragments = 0;
            sawField = false;
            firstOffsetMs = -1;
            lastOffsetMs = -1;
            line.reset();
            frame.reset();
            topics.clear();
            topicTail = "";
            digests.clear();
            fragmentMac = null;
        }
    }

    private enum Topic {
        RISK("风险承受能力", "风险偏好", "风险承受能力", "风险等级", "风险承受"),
        VOLATILITY("波动风险", "波动", "回撤"),
        TERM("持有期限", "持有期", "投资期限", "产品期限"),
        LIQUIDITY("流动性", "流动性", "赎回"),
        RETURN("收益", "收益率", "预期收益");

        private final String label;
        private final java.util.List<String> terms;

        Topic(String label, String... terms) {
            this.label = label;
            this.terms = java.util.List.of(terms);
        }
    }

    /** 阻塞调用路径：同线程绑定，RestClient 拦截器读取。 */
    public static Sink bindBlocking(Provider provider, boolean summarize) {
        Sink sink = new Sink(provider, false, summarize);
        CURRENT.set(sink);
        return sink;
    }

    public Sink bindBlocking(boolean summarize) {
        Sink sink = modelSink(false, null, summarize);
        CURRENT.set(sink);
        return sink;
    }

    public Sink streamingSink(String requestedModel, boolean summarize) {
        return modelSink(true, requestedModel, summarize);
    }

    private Sink modelSink(boolean streaming, String requestedModel, boolean summarize) {
        Sink sink = new Sink(Provider.SENSENOVA, streaming, summarize);
        sink.owner = this;
        sink.requestedModel = requestedModel;
        return sink;
    }

    public static void unbindBlocking() {
        CURRENT.remove();
    }

    /** 供阻塞路径的拦截器读取；无绑定返回 null（透传，不产生额外行为）。 */
    static Sink currentBlocking() {
        return CURRENT.get();
    }

    /** RestClient 旁路嗅探：正文按字节流原样转发，仅旁路累计推理字段元数据。 */
    public ClientHttpRequestInterceptor restClientInterceptor() {
        return (request, body, execution) -> {
            Sink sink = CURRENT.get();
            if (!accept(sink, request.getURI(), registry == null || sink == null || sink.owner != this ? null : requestModel(body),
                    ReasoningProfileRegistry.Mode.SYNC)) {
                return execution.execute(request, body);
            }
            ClientHttpResponse response = execution.execute(request, body);
            return response.getStatusCode().is2xxSuccessful() ? new CapturingResponse(response, sink) : response;
        };
    }

    /** WebClient 旁路嗅探：从 Reactor Context 取 Sink；未绑定则完全透传。 */
    public ExchangeFilterFunction webClientFilter() {
        return (request, next) -> Mono.deferContextual(contextView -> {
            Sink sink = contextView.getOrDefault(CONTEXT_KEY, null);
            if (!accept(sink, request.url(), sink == null ? null : sink.requestedModel,
                    ReasoningProfileRegistry.Mode.STREAM)) {
                return next.exchange(request);
            }
            return next.exchange(request).map(response -> response.statusCode().is2xxSuccessful()
                    ? rebuild(response, sink) : response);
        });
    }

    private boolean accept(Sink sink, URI endpoint, String model, ReasoningProfileRegistry.Mode mode) {
        if (sink == null || (sink.owner != null && sink.owner.registry != null && sink.owner != this)) return false;
        if (registry == null) return true;
        if (sink.owner != this) return false;
        try {
            if (registry.select(route(endpoint, model, mode)).state() == ReasoningProfileRegistry.State.BOUND) {
                sink.expectModel(model);
                return true;
            }
        } catch (IllegalArgumentException invalidIdentity) {
            // The HTTP request still follows the original business path.
        }
        sink.reject();
        return false;
    }

    private static String requestModel(byte[] body) {
        try {
            JsonNode node = JSON.readTree(body);
            return node == null ? null : node.path("model").textValue();
        } catch (java.io.IOException invalid) {
            return null;
        }
    }

    /** 供 ObsChatModel 在流式装配时写入 Reactor Context。 */
    public static Context attach(Context context, Sink sink) {
        return sink == null ? context : context.put(CONTEXT_KEY, sink);
    }

    private static ClientResponse rebuild(ClientResponse response, Sink sink) {
        return response.mutate().body(body -> body.doOnNext(buffer -> sniff(buffer, sink))).build();
    }

    private static void sniff(DataBuffer buffer, Sink sink) {
        try (var views = buffer.readableByteBuffers()) {
            while (views.hasNext()) {
                ByteBuffer view = views.next().asReadOnlyBuffer();
                byte[] copy = new byte[view.remaining()];
                view.get(copy);
                sink.feed(copy);
            }
        }
    }

    /** 包一层响应，把 body 读取过程旁路给 Sink；header/status 原样委托。 */
    private static final class CapturingResponse implements ClientHttpResponse {
        private final ClientHttpResponse delegate;
        private final Sink sink;
        private volatile InputStream body;

        private CapturingResponse(ClientHttpResponse delegate, Sink sink) {
            this.delegate = delegate;
            this.sink = sink;
        }

        @Override
        public HttpStatusCode getStatusCode() throws java.io.IOException {
            return delegate.getStatusCode();
        }

        @Override
        public String getStatusText() throws java.io.IOException {
            return delegate.getStatusText();
        }

        @Override
        public void close() {
            delegate.close();
        }

        @Override
        public InputStream getBody() throws java.io.IOException {
            InputStream stream = body;
            if (stream == null) {
                synchronized (this) {
                    if (body == null) {
                        body = new SniffingStream(delegate.getBody(), sink);
                    }
                    stream = body;
                }
            }
            return stream;
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }
    }

    /** 只读旁路：每读到一段字节就喂给 Sink，不改变下游读取结果。 */
    private static final class SniffingStream extends FilterInputStream {
        private final Sink sink;

        private SniffingStream(InputStream delegate, Sink sink) {
            super(delegate);
            this.sink = sink;
        }

        @Override
        public int read() throws java.io.IOException {
            int b = super.read();
            if (b >= 0) {
                sink.feed(new byte[]{(byte) b});
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws java.io.IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                byte[] copy = new byte[read];
                System.arraycopy(buffer, offset, copy, 0, read);
                sink.feed(copy);
            }
            return read;
        }
    }

    /** 仅用于单测：直接对文本做一次嗅探，不经过 HTTP。 */
    public static Snapshot sniffText(String... chunks) {
        return sniffText(Provider.SENSENOVA, false, chunks);
    }

    static Snapshot sniffText(Provider provider, boolean summarize, String... chunks) {
        Sink sink = new Sink(provider, true, summarize);
        for (String chunk : chunks) {
            sink.feed(chunk.getBytes(StandardCharsets.UTF_8));
        }
        return sink.snapshot();
    }
}
