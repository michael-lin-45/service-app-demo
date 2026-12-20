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
    private final RawFactory rawFactory;
    private final RawPreparation rawPreparation;

    public record RawInvocation(String traceId,String spanId,String invocationId) { }
    public record RawProfile(String id,String revision,String vendor,String protocol,URI endpoint,String model,String mode,String dialect) {
        @Override public String toString(){return "RawProfile[id="+id+", revision="+revision+", mode="+mode+"]";}
    }
    public enum RawEndProof { PROVIDER_HTTP_BODY_COMPLETE, PROVIDER_PROTOCOL_WITH_SDK_COMPLETE }
    public interface RawLease {
        boolean text(String text);
        void complete();
        default void complete(RawEndProof proof){complete();}
        void failed();
        void cancelled();
    }
    interface RawTerminalControl {
        void sdkTerminalConsumed();void sdkSucceeded();void sdkFailed();void sdkCancelled();
    }
    public interface RawFactory {
        /** Must be bounded/nonblocking, use trusted invocation/profile, and consume at most one approved source claim. */
        RawLease claim(RawInvocation invocation,RawProfile profile);
    }
    public interface RawPreparation {RawSetup begin(RawInvocation invocation,RawProfile profile);}
    public interface RawSetup {
        java.util.concurrent.CompletableFuture<Boolean> signal();java.time.Duration remaining();
        void unavailable();void userCancelled();boolean isUserCancelled();void handoff(boolean leaseAccepted);
    }
    public ReasoningCapture withRawPreparation(RawPreparation preparation){if(rawFactory==null)throw new IllegalStateException("RAW factory required");return new ReasoningCapture(registry,rawFactory,java.util.Objects.requireNonNull(preparation));}
    /** Explicit private integration seam. Default construction never installs a RAW source. */
    public ReasoningCapture withRawFactory(RawFactory factory){return new ReasoningCapture(registry,java.util.Objects.requireNonNull(factory),rawPreparation);}


    public ReasoningCapture() {
        this(null);
    }

    private ReasoningCapture(ReasoningProfileRegistry registry) { this(registry,null); }
    private ReasoningCapture(ReasoningProfileRegistry registry,RawFactory rawFactory) {
        this(registry,rawFactory,null);
    }
    private ReasoningCapture(ReasoningProfileRegistry registry,RawFactory rawFactory,RawPreparation preparation){
        this.registry=registry;this.rawFactory=rawFactory;this.rawPreparation=preparation;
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
        private RawInvocation rawInvocation;
        private boolean rawAttemptSeen,rawRetrySeen,rawSdkOwner;
        private RawTerminalControl rawOutcome;
        synchronized void bindRawSdkInvocation(io.opentelemetry.api.trace.SpanContext span){bindRawInvocation(span);rawSdkOwner=rawInvocation!=null;}
        private RawTerminalControl outcome(){synchronized(this){return rawOutcome;}}
        void rawSdkSucceeded(){var c=outcome();if(c!=null)c.sdkSucceeded();}
        void rawSdkFailed(){var c=outcome();if(c!=null)c.sdkFailed();}
        void rawSdkCancelled(){var c=outcome();if(c!=null)c.sdkCancelled();}
        void rawSdkTerminalConsumed(){var c=outcome();if(c!=null)c.sdkTerminalConsumed();}

        synchronized void bindRawInvocation(io.opentelemetry.api.trace.SpanContext span) {
            if(rawAttemptSeen||rawInvocation!=null||span==null||!span.isValid())return;
            rawInvocation=new RawInvocation(span.getTraceId(),span.getSpanId(),span.getTraceId()+span.getSpanId());
        }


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
            Sink sink=CURRENT.get();String model=registry==null||sink==null||sink.owner!=this?null:requestModel(body);
            Admission admission=accept(sink,request.getURI(),model,ReasoningProfileRegistry.Mode.SYNC);
            RawAttempt attempt=reserveRawAttempt(sink,admission.binding());
            RawSetup setup=prepareRaw(attempt);boolean ready=awaitBlocking(setup);if(setup!=null&&setup.isUserCancelled())throw new java.io.IOException("Model request cancelled");
            RawLease lease=ready?findRaw(attempt):null;if(setup!=null)setup.handoff(lease!=null);
            if(Thread.currentThread().isInterrupted()||(setup!=null&&setup.isUserCancelled())){rawCancelled(lease);throw new java.io.IOException("Model request cancelled");}
            ClientHttpResponse response;
            try{response=execution.execute(request,body);}catch(java.io.IOException|RuntimeException failure){rawFailed(lease);throw failure;}
            if(!admission.accepted())return response;
            boolean success;
            try{success=response.getStatusCode().is2xxSuccessful();}catch(java.io.IOException|RuntimeException failure){rawFailed(lease);throw failure;}
            if(!success){rawFailed(lease);return response;}
            SpringRawResponseHop hop=lease==null?null:rawHop(sink,admission.binding(),lease);
            return new CapturingResponse(response,sink,hop);
        };
    }

    /** Per-subscription/per-actual-response RAW decoder; the shared metadata Sink never owns its parser. */
    public ExchangeFilterFunction webClientFilter() {
        return (request,next)->Mono.deferContextual(context->{
            Sink sink=context.getOrDefault(CONTEXT_KEY,null);
            Admission admission=accept(sink,request.url(),sink==null?null:sink.requestedModel,ReasoningProfileRegistry.Mode.STREAM);
            RawAttempt attempt=reserveRawAttempt(sink,admission.binding());RawSetup setup=prepareRaw(attempt);
            return awaitReactive(setup).flatMap(ready->{
                if(setup!=null&&setup.isUserCancelled())return Mono.empty();
                RawLease lease=ready?findRaw(attempt):null;if(setup!=null)setup.handoff(lease!=null);
                return Mono.defer(()->{
                    if(setup!=null&&setup.isUserCancelled()){rawCancelled(lease);return Mono.empty();}
            Mono<ClientResponse> responseMono;
            try{responseMono=next.exchange(request);}catch(RuntimeException failure){rawFailed(lease);return Mono.error(failure);}
            if(!admission.accepted())return responseMono;
            var delivered=new java.util.concurrent.atomic.AtomicBoolean();
            return responseMono.doOnNext(response->delivered.set(true))
                    .doOnError(error->{if(!delivered.get())rawFailed(lease);})
                    .doOnCancel(()->{if(!delivered.get())rawCancelled(lease);}).map(response->{
                if(!response.statusCode().is2xxSuccessful()){rawFailed(lease);return response;}
                if(!admission.accepted())return response;
                return rebuild(response,sink,lease==null?null:rawHop(sink,admission.binding(),lease));
            });
                });
            });
        });
    }
    private record Admission(boolean accepted,ReasoningProfileRegistry.Binding binding){ }
    private Admission accept(Sink sink,URI endpoint,String model,ReasoningProfileRegistry.Mode mode){
        if(sink==null||(sink.owner!=null&&sink.owner.registry!=null&&sink.owner!=this))return new Admission(false,null);
        if(registry==null)return new Admission(true,null);
        if(sink.owner!=this)return new Admission(false,null);
        try{
            var selected=registry.select(route(endpoint,model,mode));
            if(selected.state()==ReasoningProfileRegistry.State.BOUND){sink.expectModel(model);return new Admission(true,selected.binding().orElseThrow());}
        }catch(IllegalArgumentException ignored){ }
        sink.reject();return new Admission(false,null);
    }
    private record RawAttempt(RawInvocation invocation,RawProfile profile){}
    private RawAttempt reserveRawAttempt(Sink sink,ReasoningProfileRegistry.Binding binding){
        if(sink==null||sink.owner!=this)return null;
        RawInvocation invocation;RawTerminalControl previous=null;boolean repeated;
        synchronized(sink){
            repeated=sink.rawAttemptSeen;
            if(repeated){sink.rawRetrySeen=true;previous=sink.rawOutcome;sink.rawOutcome=null;invocation=null;}
            else{sink.rawAttemptSeen=true;invocation=sink.rawInvocation;}
        }
        if(repeated){if(previous!=null)previous.sdkCancelled();return null;}
        if(rawFactory==null||invocation==null||binding==null||binding.route().protocol()!=ReasoningProfileRegistry.Protocol.CHAT
                ||binding.dialect().chatKind!=ReasoningFrameDecoder.Kind.RAW_REASONING)return null;
        var route=binding.route();
        return new RawAttempt(invocation,new RawProfile(binding.id(),binding.revision(),route.vendor().name(),route.protocol().name(),route.endpoint(),route.model(),route.mode().name(),binding.dialect().name()));
    }
    private RawLease findRaw(RawAttempt attempt){if(attempt==null)return null;try{return rawFactory.claim(attempt.invocation(),attempt.profile());}catch(RuntimeException ignored){return null;}}
    private RawSetup prepareRaw(RawAttempt attempt){if(attempt==null||rawPreparation==null)return null;try{return rawPreparation.begin(attempt.invocation(),attempt.profile());}catch(RuntimeException ignored){return new RawSetup(){public java.util.concurrent.CompletableFuture<Boolean> signal(){return java.util.concurrent.CompletableFuture.completedFuture(false);}public java.time.Duration remaining(){return java.time.Duration.ZERO;}public void unavailable(){}public void userCancelled(){}public boolean isUserCancelled(){return false;}public void handoff(boolean accepted){}};}}
    private static java.time.Duration safeRemaining(RawSetup setup){try{return setup.remaining();}catch(RuntimeException failure){try{setup.unavailable();}catch(RuntimeException ignored){}return java.time.Duration.ZERO;}}
    private static boolean awaitBlocking(RawSetup setup)throws java.io.IOException{
        if(setup==null)return true;java.time.Duration remaining=safeRemaining(setup);if(remaining.isZero()){setup.unavailable();return false;}
        try{return Boolean.TRUE.equals(setup.signal().get(remaining.toNanos(),java.util.concurrent.TimeUnit.NANOSECONDS));}
        catch(InterruptedException cancelled){setup.userCancelled();Thread.currentThread().interrupt();throw new java.io.IOException("Model request interrupted",cancelled);}
        catch(java.util.concurrent.TimeoutException|java.util.concurrent.ExecutionException unavailable){setup.unavailable();return false;}
        catch(RuntimeException unavailable){setup.unavailable();return false;}
    }
    private static Mono<Boolean> awaitReactive(RawSetup setup){
        if(setup==null)return Mono.just(true);java.time.Duration remaining=safeRemaining(setup);if(remaining.isZero()){setup.unavailable();return Mono.just(false);}
        return Mono.fromFuture(setup.signal(),true).timeout(remaining)
                .onErrorResume(unavailable->{setup.unavailable();return Mono.just(false);})
                .doOnCancel(setup::userCancelled);
    }
    private static SpringRawResponseHop rawHop(Sink sink,ReasoningProfileRegistry.Binding binding,RawLease lease){
        var hop=new SpringRawResponseHop(binding,lease,sink.rawSdkOwner);boolean stale;
        synchronized(sink){stale=sink.rawRetrySeen;if(!stale)sink.rawOutcome=hop;}
        if(stale)hop.sdkCancelled();return hop;
    }
    static void sdkTerminalConsumed(reactor.util.context.ContextView context){
        Sink sink=context.getOrDefault(CONTEXT_KEY,null);if(sink!=null)sink.rawSdkTerminalConsumed();
    }
    private static void rawFailed(RawLease lease){if(lease!=null)try{lease.failed();}catch(RuntimeException ignored){}}
    private static void rawCancelled(RawLease lease){if(lease!=null)try{lease.cancelled();}catch(RuntimeException ignored){}}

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

    private static ClientResponse rebuild(ClientResponse response,Sink sink,SpringRawResponseHop hop) {
        return response.mutate().body(body->body.doOnNext(buffer->sniff(buffer,sink,hop))
                .doOnComplete(()->{if(hop!=null)hop.bodyComplete();})
                .doOnError(error->{if(hop!=null)hop.failed();})
                .doOnCancel(()->{if(hop!=null)hop.bodyCancelled();})).build();
    }

    private static void sniff(DataBuffer buffer,Sink sink,SpringRawResponseHop hop) {
        try (var views = buffer.readableByteBuffers()) {
            while (views.hasNext()) {
                ByteBuffer view = views.next().asReadOnlyBuffer();
                byte[] copy = new byte[view.remaining()];
                view.get(copy);
                try{sink.feed(copy);if(hop!=null)hop.feed(copy,0,copy.length);}finally{Arrays.fill(copy,(byte)0);}
            }
        }
    }

    /** 包一层响应，把 body 读取过程旁路给 Sink；header/status 原样委托。 */
    private static final class CapturingResponse implements ClientHttpResponse {
        private final ClientHttpResponse delegate;
        private final Sink sink;
        private final SpringRawResponseHop hop;
        private volatile InputStream body;

        private CapturingResponse(ClientHttpResponse delegate,Sink sink,SpringRawResponseHop hop) {
            this.delegate = delegate;
            this.sink = sink;this.hop=hop;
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
            if(hop!=null)hop.bodyClosed();delegate.close();
        }

        @Override
        public InputStream getBody() throws java.io.IOException {
            InputStream stream = body;
            if (stream == null) {
                synchronized (this) {
                    if (body == null) {
                        try{body=new SniffingStream(delegate.getBody(),sink,hop);}catch(java.io.IOException|RuntimeException failure){if(hop!=null)hop.failed();throw failure;}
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

        private final SpringRawResponseHop hop;
        private SniffingStream(InputStream delegate,Sink sink,SpringRawResponseHop hop) {
            super(delegate);
            this.sink = sink;this.hop=hop;
        }

        @Override public int read() throws java.io.IOException {
            int value;try{value=super.read();}catch(java.io.IOException|RuntimeException failure){if(hop!=null)hop.failed();throw failure;}
            if(value>=0){byte[] one={(byte)value};try{sink.feed(one);if(hop!=null)hop.feed(one,0,1);}finally{Arrays.fill(one,(byte)0);}}
            else if(hop!=null)hop.bodyComplete();return value;
        }
        @Override public int read(byte[] bytes,int offset,int length)throws java.io.IOException {
            int count;try{count=super.read(bytes,offset,length);}catch(java.io.IOException|RuntimeException failure){if(hop!=null)hop.failed();throw failure;}
            if(count>0){byte[] copy=Arrays.copyOfRange(bytes,offset,offset+count);try{sink.feed(copy);if(hop!=null)hop.feed(copy,0,copy.length);}finally{Arrays.fill(copy,(byte)0);}}
            else if(count<0&&hop!=null)hop.bodyComplete();return count;
        }
        @Override public void close()throws java.io.IOException{if(hop!=null)hop.bodyClosed();super.close();}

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
