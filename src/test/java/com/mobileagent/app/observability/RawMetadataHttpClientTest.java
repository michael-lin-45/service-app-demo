package com.mobileagent.app.observability;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.net.ssl.SSLSession;

class RawMetadataHttpClientTest {
    static final URI ORIGIN = URI.create("https://observability.fixture.invalid");
    static final Instant BASE = Instant.parse("2026-11-12T00:00:00Z");
    static final byte[] SECRET = new byte[32];
    static final String CAP = Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]);
    static final ReasoningCapture.RawProfile PROFILE = new ReasoningCapture.RawProfile("wealth-fixture","1", "SENSENOVA","CHAT",
            URI.create("https://model.fixture.invalid/v1/chat/completions"),"fixture-model","STREAM","SENSENOVA_CHAT");
    static final RawMetadataPreparation.Context CONTEXT = new RawMetadataPreparation.Context(
            new ReasoningCapture.RawInvocation("1".repeat(32),"2".repeat(16),"fixture-invocation"), PROFILE);

    static class ClockState extends Clock {
        long nanos;
        boolean fail;
        Runnable onRead;
        public Instant instant() { if (onRead != null) onRead.run(); if (fail) throw new IllegalStateException("SYNTHETIC_CLOCK_SECRET"); return BASE.plusNanos(nanos); }
        public ZoneId getZone() { return ZoneOffset.UTC; }
        public Clock withZone(ZoneId zone) { return this; }
    }
    static class ManualTimer extends AbstractExecutorService implements ScheduledExecutorService {
        final ClockState clock;
        final List<Task> tasks = new ArrayList<>();
        boolean stopped;
        ManualTimer(ClockState clock) { this.clock = clock; }
        class Task extends FutureTask<Void> implements ScheduledFuture<Void> {
            final long due;
            Task(Runnable r, long due) { super(r,null); this.due = due; }
            public long getDelay(TimeUnit unit) { return unit.convert(due-clock.nanos,TimeUnit.NANOSECONDS); }
            public int compareTo(Delayed other) { return Long.compare(getDelay(TimeUnit.NANOSECONDS),other.getDelay(TimeUnit.NANOSECONDS)); }
        }
        public ScheduledFuture<?> schedule(Runnable r,long delay,TimeUnit unit) {
            if (stopped) throw new RejectedExecutionException();
            Task t=new Task(r,clock.nanos+unit.toNanos(delay)); tasks.add(t); return t;
        }
        void advance(Duration by) {
            clock.nanos+=by.toNanos();
            boolean again;
            do { again=false; for (Task t:List.copyOf(tasks)) if(!t.isDone()&&t.due<=clock.nanos){t.run();again=true;} } while(again);
        }
        public <V> ScheduledFuture<V> schedule(Callable<V> c,long d,TimeUnit u){throw new UnsupportedOperationException();}
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable r,long a,long b,TimeUnit u){throw new UnsupportedOperationException();}
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable r,long a,long b,TimeUnit u){throw new UnsupportedOperationException();}
        public void shutdown(){stopped=true;}
        public List<Runnable> shutdownNow(){stopped=true;return List.of();}
        public boolean isShutdown(){return stopped;}
        public boolean isTerminated(){return stopped;}
        public boolean awaitTermination(long n,TimeUnit u){return stopped;}
        public void execute(Runnable r){r.run();}
    }
    record Response(HttpRequest request,URI uri,int statusCode,HttpHeaders headers,byte[] body,
                    Optional<HttpResponse<byte[]>> previousResponse) implements HttpResponse<byte[]> {
        public Optional<SSLSession> sslSession(){return Optional.empty();}
        public HttpClient.Version version(){return HttpClient.Version.HTTP_1_1;}
    }
    static class Pending {
        final HttpRequest request;
        final HttpResponse.BodyHandler<byte[]> handler;
        final CompletableFuture<HttpResponse<byte[]>> future=new CompletableFuture<>();
        HttpResponse.BodySubscriber<byte[]> subscriber;
        final AtomicBoolean cancelled=new AtomicBoolean();
        HttpHeaders headers;
        int status;
        Pending(HttpRequest request,HttpResponse.BodyHandler<byte[]> handler){this.request=request;this.handler=handler;}
        void headers(int status,Map<String,List<String>> values) {
            this.status=status;this.headers=HttpHeaders.of(values,(a,b)->true);
            var info=new HttpResponse.ResponseInfo(){public int statusCode(){return status;}public HttpHeaders headers(){return Pending.this.headers;}public HttpClient.Version version(){return HttpClient.Version.HTTP_1_1;}};
            subscriber=handler.apply(info);
            subscriber.getBody().whenComplete((body,error)->{
                if(error!=null)future.completeExceptionally(error);
                else future.complete(new Response(request,request.uri(),status,headers,body,Optional.empty()));
            });
            subscriber.onSubscribe(new Flow.Subscription(){public void request(long n){}public void cancel(){cancelled.set(true);}});
        }
        void chunk(byte[] bytes){subscriber.onNext(List.of(ByteBuffer.wrap(bytes)));}
        void eof(){subscriber.onComplete();}
        void answer(byte[] body){headers(200,headersFor(body.length));chunk(body);eof();}
    }
    static class Exchange implements RawMetadataHttpClient.Exchange {
        final List<Pending> calls=new ArrayList<>();
        final Deque<byte[]> immediate=new ArrayDeque<>();
        Runnable claimGate;
        public CompletableFuture<HttpResponse<byte[]>> send(HttpRequest r,HttpResponse.BodyHandler<byte[]> h){
            Pending pending=new Pending(r,h);calls.add(pending);
            if(claimGate!=null&&r.uri().getPath().endsWith("/claim"))claimGate.run();
            if(!immediate.isEmpty())pending.answer(immediate.removeFirst());
            return pending.future;
        }
    }
    static class Receiver implements RawMetadataPreparation.Receiver {
        int failed,ready;
        public RawMetadataPreparation.OwnerScope ownerScope(){throw new AssertionError("No controlled grant issuer installed");}
        public void ready(RawMetadataPreparation.OwnedGrant grant){ready++;throw new AssertionError("No usable grant allowed in P01");}
        public void failed(){failed++;}
    }
    static class Fixture {
        final ClockState clock=new ClockState();
        final ManualTimer timer=new ManualTimer(clock);
        final Exchange exchange=new Exchange();
        final Receiver receiver=new Receiver();
        final List<RawMetadataHttpClient.Receipt> receipts=new ArrayList<>();
        final RawMetadataHttpClient.Limits limits=new RawMetadataHttpClient.Limits(Duration.ofSeconds(1),Duration.ofSeconds(10),Duration.ofSeconds(10));
        final RawMetadataHttpClient client=new RawMetadataHttpClient(ORIGIN,c->material(),exchange,timer,()->clock.nanos,limits,receipts::add);
        RawMetadataHttpClient.Material material(){return new RawMetadataHttpClient.Material(ORIGIN,"approval-fixture",BASE.plusSeconds(600),PROFILE,SECRET);}
        RawMetadataPreparation.Budget budget(){return new RawMetadataPreparation.Budget(clock,BASE.plusSeconds(600),BASE.plusSeconds(300),Duration.ofSeconds(5));}
        RawMetadataHttpClient.Handle start(){return (RawMetadataHttpClient.Handle)client.start(CONTEXT,budget(),receiver);}
    }
    static byte[] lease(){return ("{\"sourceProtocolVersion\":2,\"capability\":\""+CAP+"\",\"expiresAt\":\""+BASE.plusSeconds(600)+"\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);}
    static byte[] claim(){return ("{\"sourceProtocolVersion\":2,\"claimId\":\"12345678-1234-1234-1234-123456789abc\",\"expiresAt\":\""+BASE.plusSeconds(300)+"\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8);}
    static Map<String,List<String>> headersFor(int length){return Map.of("Content-Type",List.of("application/json"),"Content-Length",List.of(String.valueOf(length)),"Cache-Control",List.of("no-store"));}
    static byte[] body(HttpRequest request) {
        var out=new ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>(){
            public void onSubscribe(Flow.Subscription s){s.request(Long.MAX_VALUE);}
            public void onNext(ByteBuffer b){byte[] n=new byte[b.remaining()];b.get(n);out.writeBytes(n);}
            public void onError(Throwable e){throw new AssertionError(e);}
            public void onComplete(){}
        });return out.toByteArray();
    }
    static Object field(Object object,String name)throws Exception{var f=object.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(object);}

    @Test void exactTwoPostsHeadersAndCanonicalFingerprintThenMetadataOnlyNoGrant()throws Exception {
        var f=new Fixture();var h=f.start();assertEquals(1,f.exchange.calls.size());var a=f.exchange.calls.get(0);
        assertEquals(ORIGIN.resolve("/api/v1/raw-reasoning-source/lease"),a.request.uri());assertEquals("POST",a.request.method());
        assertEquals("{\"approvalRef\":\"approval-fixture\"}",new String(body(a.request),java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(a.request.headers().firstValue("Authorization").orElseThrow().startsWith("Bearer "));
        for(String key:List.of("Cookie","Origin","X-RAW-Source-Capability"))assertTrue(a.request.headers().allValues(key).isEmpty());
        a.answer(lease());assertEquals(2,f.exchange.calls.size());var b=f.exchange.calls.get(1);
        assertEquals(ORIGIN.resolve("/api/v1/raw-reasoning-source/claim"),b.request.uri());assertEquals(CAP,b.request.headers().firstValue("X-RAW-Source-Capability").orElseThrow());
        var json=new com.fasterxml.jackson.databind.ObjectMapper().readTree(body(b.request));
        assertEquals(Set.of("traceId","spanId","invocationId","profileId","profileRevision","routeFingerprint"),new HashSet<>(){{json.fieldNames().forEachRemaining(this::add);}});
        String literal="[\"raw-route-v1\",\"SENSENOVA\",\"CHAT\",\"https://model.fixture.invalid/v1/chat/completions\",\"fixture-model\",\"STREAM\",\"wealth-fixture\",\"1\"]";
        assertEquals(HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(literal.getBytes(java.nio.charset.StandardCharsets.UTF_8))),json.get("routeFingerprint").asText());
        b.answer(claim());assertEquals(RawMetadataHttpClient.Outcome.CLAIMED_NOT_ARMED,h.receipt().outcome());
        assertEquals(RawMetadataHttpClient.Remote.CLAIM_ACK_NOT_CLEANED,h.receipt().remote());assertEquals(1,f.receiver.failed);assertEquals(0,f.receiver.ready);
        assertNull(field(a.subscriber,"buffer"));assertNull(field(a.subscriber,"delivered"));assertNull(field(h,"capability"));
    }
    @Test void missingBudgetOrMaterialNeverContactsSource() {
        var f=new Fixture();f.client.start(CONTEXT,null,f.receiver);assertTrue(f.exchange.calls.isEmpty());assertEquals(1,f.receiver.failed);
        var client=new RawMetadataHttpClient(ORIGIN,c->null,f.exchange,f.timer,()->f.clock.nanos,f.limits,f.receipts::add);
        var handle=(RawMetadataHttpClient.Handle)client.start(CONTEXT,f.budget(),f.receiver);
        assertEquals(RawMetadataHttpClient.Outcome.NO_CONTROLLED_MATERIAL,handle.receipt().outcome());assertEquals(RawMetadataHttpClient.Remote.NOT_CONTACTED,handle.receipt().remote());assertTrue(f.exchange.calls.isEmpty());
    }
    @Test void immediateFutureCompletionStillUsesExactlyOneLeaseAndClaim() {
        var f=new Fixture();f.exchange.immediate.add(lease());f.exchange.immediate.add(claim());var h=f.start();
        assertEquals(2,f.exchange.calls.size());assertEquals(RawMetadataHttpClient.Outcome.CLAIMED_NOT_ARMED,h.receipt().outcome());assertEquals(1,f.receiver.failed);
    }
    @Test void oversizedDeclaredAndIncrementalBodiesAreCancelledBeforeUnboundedAllocation()throws Exception {
        var f=new Fixture();var h=f.start();var a=f.exchange.calls.get(0);a.headers(200,headersFor(4097));
        assertTrue(a.cancelled.get());assertNull(field(a.subscriber,"buffer"));assertNotNull(h.receipt());assertEquals(1,f.exchange.calls.size());
        var g=new Fixture();var j=g.start();var b=g.exchange.calls.get(0);b.headers(200,Map.of("Content-Type",List.of("application/json"),"Cache-Control",List.of("no-store")));
        b.chunk(new byte[4096]);b.chunk(new byte[]{1});assertTrue(b.cancelled.get());assertNull(field(b.subscriber,"buffer"));assertNotNull(j.receipt());assertEquals(0,g.receiver.ready);
    }
    @Test void bodyLengthMismatchDuplicateHeadersAndCompressionCannotArm() {
        for(Map<String,List<String>> headers:List.of(headersFor(lease().length+1),Map.of("Content-Type",List.of("application/json"),"Content-Encoding",List.of("gzip"),"Cache-Control",List.of("no-store")),Map.of("Content-Type",List.of("application/json"),"Content-Length",List.of("3","4"),"Cache-Control",List.of("no-store")))){
            var f=new Fixture();var h=f.start();var a=f.exchange.calls.get(0);a.headers(200,headers);a.chunk(lease());a.eof();assertNotNull(h.receipt());assertEquals(1,f.exchange.calls.size());assertEquals(0,f.receiver.ready);
        }
    }
    @Test void sharedTotalBudgetDoesNotRenewOnClaimAndTimeoutStaysUnknown() {
        var f=new Fixture();var h=f.start();f.timer.advance(Duration.ofSeconds(3));f.exchange.calls.get(0).answer(lease());
        var claim=f.exchange.calls.get(1);assertEquals(Duration.ofSeconds(2),claim.request.timeout().orElseThrow());f.timer.advance(Duration.ofSeconds(2));
        assertEquals(RawMetadataHttpClient.Outcome.UNKNOWN_CLAIM_CONSUMPTION,h.receipt().outcome());assertTrue(claim.future.isCancelled());
        claim.answer(claim());assertEquals(2,f.exchange.calls.size());assertEquals(1,f.receiver.failed);assertEquals(0,f.receiver.ready);assertTrue(h.receipt().ownedBytesClearedAndCancelRequested());
    }
    @Test void headerAndBodyBudgetsShareOverallDeadlineAndReleasePendingReader()throws Exception {
        var f=new Fixture();var limits=new RawMetadataHttpClient.Limits(Duration.ofMillis(100),Duration.ofSeconds(1),Duration.ofSeconds(1));
        var client=new RawMetadataHttpClient(ORIGIN,c->f.material(),f.exchange,f.timer,()->f.clock.nanos,limits,f.receipts::add);
        var h=(RawMetadataHttpClient.Handle)client.start(CONTEXT,f.budget(),f.receiver);var a=f.exchange.calls.get(0);a.headers(200,headersFor(lease().length));a.chunk(Arrays.copyOf(lease(),10));f.timer.advance(Duration.ofSeconds(1));
        assertEquals(RawMetadataHttpClient.Outcome.UNKNOWN_LEASE_ISSUANCE,h.receipt().outcome());assertTrue(a.cancelled.get());assertNull(field(a.subscriber,"buffer"));assertTrue(a.future.isCancelled());
    }
    @Test void closeAndVoidInvalidationDoNotCreateFourthPathOrRemoteAck() {
        var f=new Fixture();var h=f.start();var a=f.exchange.calls.get(0);h.close();h.invalidateOwnedClaim();a.answer(lease());
        assertEquals(1,f.exchange.calls.size());assertTrue(h.receipt().cleanupRequested());assertEquals(RawMetadataHttpClient.Remote.UNKNOWN,h.receipt().remote());assertEquals(1,f.receiver.failed);assertEquals(0,f.receiver.ready);
        assertFalse(h.receipt().toString().contains(CAP));
    }
    @Test void redirectOrForeignResponseCannotTriggerFollowupOrBindingFromBody() {
        var f=new Fixture();var h=f.start();var a=f.exchange.calls.get(0);a.headers(307,Map.of("Location",List.of("https://foreign.fixture.invalid"),"Content-Type",List.of("application/json"),"Cache-Control",List.of("no-store")));assertEquals(1,f.exchange.calls.size());assertNotNull(h.receipt());
        var g=new Fixture();var j=g.start();var b=g.exchange.calls.get(0);b.future.complete(new Response(b.request,URI.create("https://foreign.fixture.invalid"),200,HttpHeaders.of(headersFor(lease().length),(x,y)->true),lease(),Optional.empty()));
        assertEquals(RawMetadataHttpClient.Outcome.RESPONSE_REJECTED,j.receipt().outcome());assertEquals(1,g.exchange.calls.size());
    }
    @Test void badVersionMalformedDtoAndExpiredApprovalDoNotRetry() {
        for(String json:List.of(new String(lease(),java.nio.charset.StandardCharsets.UTF_8).replace(":2,",":\"2\","),new String(lease(),java.nio.charset.StandardCharsets.UTF_8).replace(":2,",":1,"),"{\"sourceProtocolVersion\":2,\"sourceProtocolVersion\":2}")){
            var f=new Fixture();var h=f.start();f.exchange.calls.get(0).answer(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));assertNotNull(h.receipt());assertEquals(1,f.exchange.calls.size());assertEquals(0,f.receiver.ready);
        }
        var f=new Fixture();var past=new RawMetadataPreparation.Budget(f.clock,BASE.minusSeconds(1),BASE.plusSeconds(1),Duration.ofSeconds(5));var h=(RawMetadataHttpClient.Handle)f.client.start(CONTEXT,past,f.receiver);assertEquals(RawMetadataHttpClient.Outcome.BUDGET_REJECTED,h.receipt().outcome());assertTrue(f.exchange.calls.isEmpty());
    }
    @Test void sourceSnapshotMustMatchExactProfileOriginAndApprovalDeadline() {
        var f=new Fixture();var wrong=new ReasoningCapture.RawProfile("other","1","SENSENOVA","CHAT",PROFILE.endpoint(),PROFILE.model(),"STREAM","SENSENOVA_CHAT");
        var client=new RawMetadataHttpClient(ORIGIN,c->new RawMetadataHttpClient.Material(ORIGIN,"approval-fixture",BASE.plusSeconds(600),wrong,SECRET),f.exchange,f.timer,()->f.clock.nanos,f.limits,f.receipts::add);
        var h=(RawMetadataHttpClient.Handle)client.start(CONTEXT,f.budget(),f.receiver);assertEquals(RawMetadataHttpClient.Outcome.NO_CONTROLLED_MATERIAL,h.receipt().outcome());assertTrue(f.exchange.calls.isEmpty());
        assertThrows(IllegalArgumentException.class,()->RawSourceMetadataRequestCodec.origin(URI.create("https://user:pass@fixture.invalid")));
        assertThrows(IllegalArgumentException.class,()->RawSourceMetadataRequestCodec.origin(URI.create("https://fixture.invalid/?secret=x")));
        assertThrows(IllegalArgumentException.class,()->RawSourceMetadataRequestCodec.origin(URI.create("http://fixture.invalid")));
    }
    @Test void clockAndTransportErrorsNeverExposeOriginalMessageOrCreateGrant() {
        var f=new Fixture();var h=f.start();f.exchange.calls.get(0).future.completeExceptionally(new java.io.IOException("SYNTHETIC_SECRET_DETAIL"));assertEquals(RawMetadataHttpClient.Outcome.UNKNOWN_LEASE_ISSUANCE,h.receipt().outcome());assertFalse(f.receipts.toString().contains("SYNTHETIC_SECRET_DETAIL"));
        var g=new Fixture();var j=g.start();g.clock.fail=true;g.exchange.calls.get(0).answer(lease());assertNotNull(j.receipt());assertEquals(1,g.exchange.calls.size());assertFalse(g.receipts.toString().contains("SYNTHETIC_CLOCK_SECRET"));
    }
    @Test void actualPreparationReceivesFailureNotInventedReadyAfterValidatedDto() {
        var f=new Fixture();var preparation=new RawMetadataPreparation(f.client,c->f.budget());var setup=preparation.begin(CONTEXT.invocation(),CONTEXT.profile());
        f.exchange.calls.get(0).answer(lease());f.exchange.calls.get(1).answer(claim());assertEquals(Boolean.FALSE,setup.signal().join());assertNull(preparation.find(CONTEXT.invocation(),CONTEXT.profile()));
        assertEquals(2,f.exchange.calls.size());assertEquals(RawMetadataHttpClient.Outcome.CLAIMED_NOT_ARMED,f.receipts.get(f.receipts.size()-1).outcome());
    }
    @Test void requestBodyRefusesASecondSubscriptionWithoutSendingMoreBytes() {
        var f=new Fixture();var h=f.start();var request=f.exchange.calls.get(0).request;
        assertTrue(body(request).length>0);var bytes=new AtomicInteger();var error=new AtomicReference<Throwable>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>(){
            public void onSubscribe(Flow.Subscription sub){sub.request(Long.MAX_VALUE);}
            public void onNext(ByteBuffer b){bytes.addAndGet(b.remaining());}
            public void onError(Throwable t){error.set(t);}
            public void onComplete(){}
        });
        assertEquals(0,bytes.get());assertNotNull(error.get());assertEquals(1,f.exchange.calls.size());h.close();
    }
    @Test void realJdkFactoryRefusesUnboundRetryStartupWithoutChangingGlobalProperties() {
        String before=System.getProperty("jdk.httpclient.redirects.retrylimit");
        var f=new Fixture();assertThrows(IllegalStateException.class,()->RawMetadataHttpClient.jdkExchange(f.limits,Runnable::run));
        assertEquals(before,System.getProperty("jdk.httpclient.redirects.retrylimit"));assertTrue(f.exchange.calls.isEmpty());
    }
    @Test void cancellationDuringSynchronousBodyCompletionDoesNotDeadlockOrArmLateClaim()throws Exception {
        var f=new Fixture();var h=f.start();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var errors=new AtomicReference<Throwable>();
        f.exchange.claimGate=()->{entered.countDown();try{if(!release.await(2,TimeUnit.SECONDS))throw new AssertionError("controlled gate timed out");}catch(InterruptedException e){throw new AssertionError(e);}};
        var producer=new Thread(()->{try{f.exchange.calls.get(0).answer(lease());}catch(Throwable t){errors.set(t);}},"p01-controlled-body");producer.setDaemon(true);producer.start();
        assertTrue(entered.await(1,TimeUnit.SECONDS));var closer=new Thread(h::close,"p01-controlled-close");closer.setDaemon(true);closer.start();closer.join(1000);boolean closed=!closer.isAlive();release.countDown();producer.join(1000);
        assertTrue(closed,"close must not wait on body completion monitor");assertFalse(producer.isAlive());assertNull(errors.get());assertEquals(0,f.receiver.ready);assertEquals(1,f.receiver.failed);assertEquals(2,f.exchange.calls.size());assertTrue(f.exchange.calls.get(1).future.isCancelled());
    }

    @Test void receiptNeverClaimsOwnedByteCleanupBeforeResponseBytesAreCleared() {
        var f=new Fixture();var unclearedAtReceipt=new AtomicBoolean();
        var client=new RawMetadataHttpClient(ORIGIN,c->f.material(),f.exchange,f.timer,()->f.clock.nanos,f.limits,receipt->{
            for(Pending call:f.exchange.calls)if(call.subscriber!=null)try{
                byte[] delivered=(byte[])field(call.subscriber,"delivered");
                if(delivered!=null)for(byte b:delivered)if(b!=0)unclearedAtReceipt.set(true);
            }catch(Exception error){throw new AssertionError(error);}
        });
        f.exchange.immediate.add(lease());f.exchange.immediate.add(claim());client.start(CONTEXT,f.budget(),f.receiver);
        assertFalse(unclearedAtReceipt.get(),"owned HTTP response bytes must be cleared before cleanup receipt callback");
    }

    @Test void cancelWhileCompletionIsRunningPublishesPendingThenOrderedCleanupReceipt()throws Exception {
        var f=new Fixture();var h=f.start();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var reads=new AtomicInteger();var errors=new AtomicReference<Throwable>();
        f.clock.onRead=()->{if(reads.incrementAndGet()==5){entered.countDown();try{if(!release.await(2,TimeUnit.SECONDS))throw new AssertionError("controlled clock gate");}catch(InterruptedException e){throw new AssertionError(e);}}};
        var worker=new Thread(()->{try{f.exchange.calls.get(0).answer(lease());}catch(Throwable error){errors.set(error);}},"p01-completion-clock");worker.setDaemon(true);worker.start();
        assertTrue(entered.await(1,TimeUnit.SECONDS));var closer=new Thread(h::close,"p01-close-during-completion");closer.setDaemon(true);closer.start();closer.join(1000);boolean closed=!closer.isAlive();
        assertTrue(closed,"local stop must not wait on running completion");assertFalse(h.receipt().ownedBytesClearedAndCancelRequested());long pendingRevision=h.receipt().revision();release.countDown();worker.join(1000);
        assertFalse(worker.isAlive());assertNull(errors.get());assertTrue(h.receipt().ownedBytesClearedAndCancelRequested());assertTrue(h.receipt().revision()>pendingRevision);assertEquals(1,f.exchange.calls.size());assertEquals(0,f.receiver.ready);assertEquals(1,f.receiver.failed);
    }

}
