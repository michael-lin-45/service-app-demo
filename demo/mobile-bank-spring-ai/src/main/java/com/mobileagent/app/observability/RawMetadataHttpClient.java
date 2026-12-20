package com.mobileagent.app.observability;

import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Explicit metadata-only source transport. No default bean or issuer. K01-B: never
 * retry or pretend local cancellation proves remote cleanup. This unit does not
 * call receiver.ready: real approval/Upload authority is not installed here.
 */
public final class RawMetadataHttpClient implements RawMetadataPreparation.MetadataClient {
    public enum Phase { SETUP, LEASE, CLAIM }
    public enum Outcome { NO_CONTROLLED_MATERIAL, BUDGET_REJECTED, REQUEST_REJECTED,
        RESPONSE_REJECTED, UNKNOWN_LEASE_ISSUANCE, UNKNOWN_CLAIM_CONSUMPTION,
        CLAIMED_NOT_ARMED, LOCAL_CLOSED, PHASE_NOT_DISPATCHED }
    public enum Remote { NOT_CONTACTED, UNKNOWN, LEASE_ACK_NOT_CLEANED, CLAIM_ACK_NOT_CLEANED }
    /** Tracked owned byte arrays only; false while completion cleanup is pending.
     * Revisions order concurrent receipts; never claims JVM immutable header erasure/socket close/remote purge ACK. */
    public record Receipt(UUID localRequest, long revision, Phase phase, Outcome outcome, Remote remote,
                          boolean ownedBytesClearedAndCancelRequested, boolean cleanupRequested, boolean dispatchCommitted) { }
    public record Limits(Duration connect, Duration headers, Duration body) {
        public Limits { positive(connect); positive(headers); positive(body); }
        private static void positive(Duration value) {
            if (value == null || value.isZero() || value.isNegative()) throw new IllegalArgumentException("Missing RAW phase budget");
            value.toNanos();
        }
    }
    /** Supplies a fresh owned preloaded snapshot. Must not block or create approval. */
    public interface Credentials { Material snapshot(RawMetadataPreparation.Context context); }
    @FunctionalInterface public interface Exchange {
        CompletableFuture<HttpResponse<byte[]>> send(HttpRequest request, HttpResponse.BodyHandler<byte[]> handler);
    }
    /** A snapshot is data, not a grant, issuer, source proof or authority by itself. */
    public static final class Material implements AutoCloseable {
        private final URI origin;
        private final String approvalRef;
        private final Instant approvedUntil;
        private final ReasoningCapture.RawProfile profile;
        private byte[] bearer;
        public Material(URI origin, String approvalRef, Instant approvedUntil,
                        ReasoningCapture.RawProfile profile, byte[] bearer) {
            this.origin = RawSourceMetadataRequestCodec.origin(origin);
            RawSourceMetadataRequestCodec.identifier(approvalRef);
            this.approvalRef = approvalRef;
            this.approvedUntil = Objects.requireNonNull(approvedUntil);
            this.profile = Objects.requireNonNull(profile);
            if (bearer == null || bearer.length != 32) throw new IllegalArgumentException("Invalid RAW credential snapshot");
            this.bearer = bearer.clone();
        }
        private synchronized String authorization() {
            if (bearer == null) throw new IllegalStateException("RAW credential snapshot closed");
            return "Bearer " + Base64.getUrlEncoder().withoutPadding().encodeToString(bearer);
        }
        @Override public synchronized void close() {
            if (bearer != null) Arrays.fill(bearer, (byte) 0);
            bearer = null;
        }
        @Override public String toString() { return "RawSourceMaterial[REDACTED]"; }
    }

    private final URI origin;
    private final Credentials credentials;
    private final Exchange exchange;
    private final ScheduledExecutorService timer;
    private final LongSupplier monotonic;
    private final Limits limits;
    private final Consumer<Receipt> receipts;

    public RawMetadataHttpClient(URI origin, Credentials credentials, Exchange exchange,
            ScheduledExecutorService timer, LongSupplier monotonic, Limits limits, Consumer<Receipt> receipts) {
        this.origin = RawSourceMetadataRequestCodec.origin(origin);
        this.credentials = Objects.requireNonNull(credentials);
        this.exchange = Objects.requireNonNull(exchange);
        this.timer = Objects.requireNonNull(timer);
        this.monotonic = Objects.requireNonNull(monotonic);
        this.limits = Objects.requireNonNull(limits);
        this.receipts = Objects.requireNonNull(receipts);
    }

    /** Real JDK asynchronous HTTP implementation; tests replace only the exchange I/O. */
    public static Exchange jdkExchange(Limits limits, Executor executor) {
        Objects.requireNonNull(limits); Objects.requireNonNull(executor);
        var direct = new ProxySelector() {
            @Override public List<Proxy> select(URI uri) { return List.of(Proxy.NO_PROXY); }
            @Override public void connectFailed(URI uri, SocketAddress address, java.io.IOException error) { }
        };
        requireSingleAttemptStartup();
        HttpClient client = HttpClient.newBuilder().executor(executor).proxy(direct)
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(limits.connect()).followRedirects(HttpClient.Redirect.NEVER).build();
        return (request, handler) -> client.sendAsync(request, handler);
    }

    private static void requireSingleAttemptStartup() {
        var args = java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments();
        var required = java.util.Map.of("jdk.httpclient.redirects.retrylimit", "1",
                "jdk.httpclient.disableRetryConnect", "true", "jdk.httpclient.enableAllMethodRetry", "false");
        for (var entry : required.entrySet()) {
            String prefix = "-D" + entry.getKey() + "=";
            if (!entry.getValue().equals(System.getProperty(entry.getKey()))
                    || args.stream().filter(a -> a.startsWith(prefix)).count() != 1
                    || !args.contains(prefix + entry.getValue())) {
                throw new IllegalStateException("RAW source requires an admitted single-attempt JVM startup");
            }
        }
        if (Runtime.version().feature() != 17) throw new IllegalStateException("Unverified RAW transport JDK");
        // No System.setProperty: this affects the whole JVM and requires a separately
        // frozen launcher/JDK. It is not authority to modify an existing bank process.
    }

    private static final class OnceBody implements HttpRequest.BodyPublisher {
        private final HttpRequest.BodyPublisher delegate;
        private final java.util.concurrent.atomic.AtomicBoolean subscribed = new java.util.concurrent.atomic.AtomicBoolean();
        OnceBody(byte[] bytes) { delegate = HttpRequest.BodyPublishers.ofByteArray(bytes); }
        @Override public long contentLength() { return delegate.contentLength(); }
        @Override public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) {
            if (subscribed.compareAndSet(false, true)) delegate.subscribe(subscriber);
            else {
                subscriber.onSubscribe(new Flow.Subscription() { public void request(long n) { } public void cancel() { } });
                subscriber.onError(new IllegalStateException("RAW metadata request replay refused"));
            }
        }
    }

    @Override public RawMetadataPreparation.RequestHandle start(RawMetadataPreparation.Context context,
            RawMetadataPreparation.Budget budget, RawMetadataPreparation.Receiver receiver) {
        Objects.requireNonNull(receiver);
        Handle handle = new Handle(context, budget, receiver);
        handle.begin();
        return handle;
    }

    public final class Handle implements RawMetadataPreparation.RequestHandle {
        private final UUID requestId = UUID.randomUUID();
        private final RawMetadataPreparation.Context context;
        private final RawMetadataPreparation.Budget budget;
        private final RawMetadataPreparation.Receiver receiver;
        private Phase phase = Phase.SETUP;
        private Remote remote = Remote.NOT_CONTACTED;
        private volatile boolean stopped;
        private boolean notified, cleanupRequested;
        private int processing;
        private int awaitingFutures;
        private boolean dispatchCommitted, cancellationUnconfirmed;
        private long receiptRevision;
        private long startedNanos, capNanos;
        private Instant deadline;
        private Material material;
        private byte[] capability;
        private volatile Call current;
        private ScheduledFuture<?> totalTimer;
        private volatile Receipt lastReceipt;

        private Handle(RawMetadataPreparation.Context context, RawMetadataPreparation.Budget budget,
                       RawMetadataPreparation.Receiver receiver) {
            this.context = context; this.budget = budget; this.receiver = receiver;
        }
        public Receipt receipt() { return lastReceipt; }

        private void begin() {
            try {
                if (context == null || budget == null) throw new IllegalArgumentException();
                Instant now = budget.clock().instant();
                startedNanos = monotonic.getAsLong();
                capNanos = budget.configuredSetupCap().toNanos();
                deadline = now.plusNanos(capNanos);
                if (budget.approvalDeadline().isBefore(deadline)) deadline = budget.approvalDeadline();
                if (budget.callStartDeadline().isBefore(deadline)) deadline = budget.callStartDeadline();
                remaining();
            } catch (RuntimeException invalid) { terminate(Outcome.BUDGET_REJECTED); return; }
            try {
                material = credentials.snapshot(context);
                if (material == null || !origin.equals(material.origin) || !context.profile().equals(material.profile)
                        || !budget.approvalDeadline().equals(material.approvedUntil)) {
                    terminate(Outcome.NO_CONTROLLED_MATERIAL); return;
                }
                byte[] validated = RawSourceMetadataRequestCodec.claim(context);
                wipe(validated); // validate before contacting source
                totalTimer = timer.schedule(() -> terminate(unknown()), remaining(), TimeUnit.NANOSECONDS);
                send(Phase.LEASE);
            } catch (RuntimeException unavailable) { terminate(Outcome.REQUEST_REJECTED); }
        }

        private long remaining() {
            if (stopped) throw new IllegalStateException();
            long elapsed = monotonic.getAsLong() - startedNanos;
            if (elapsed < 0) throw new IllegalStateException();
            long wall = Duration.between(budget.clock().instant(), deadline).toNanos();
            long left = Math.min(wall, capNanos - elapsed);
            if (left <= 0) throw new IllegalStateException();
            return left;
        }
        private synchronized Outcome unknown() {
            if (!dispatchCommitted) return Outcome.PHASE_NOT_DISPATCHED;
            return phase == Phase.CLAIM ? Outcome.UNKNOWN_CLAIM_CONSUMPTION : Outcome.UNKNOWN_LEASE_ISSUANCE;
        }

        private void send(Phase operation) {
            Call call = null;
            try {
                synchronized (this) {
                    if (stopped) return;
                    long left = remaining();
                    phase = operation;
                    dispatchCommitted = false;
                    byte[] body = operation == Phase.LEASE ? RawSourceMetadataRequestCodec.lease(material.approvalRef)
                            : RawSourceMetadataRequestCodec.claim(context);
                    HttpRequest request;
                    try {
                        var builder = HttpRequest.newBuilder(RawSourceMetadataRequestCodec.endpoint(origin, operation == Phase.CLAIM))
                                .timeout(Duration.ofNanos(left)).header("Authorization", material.authorization())
                                .header("Content-Type", "application/json").header("Accept", "application/json")
                                .header("Accept-Encoding", "identity").header("Cache-Control", "no-store");
                        if (operation == Phase.CLAIM) builder.header("X-RAW-Source-Capability",
                                Base64.getUrlEncoder().withoutPadding().encodeToString(capability));
                        // JDK owns a distinct immutable request-body copy. No source text is in these small requests.
                        request = builder.POST(new OnceBody(body.clone())).build();
                    } finally { Arrays.fill(body, (byte) 0); }
                    call = new Call(operation, request);
                    current = call;
                    call.phaseTimer = timer.schedule(() -> terminate(unknown()),
                            Math.min(left, limits.headers().toNanos()), TimeUnit.NANOSECONDS);
                }
                synchronized (this) {
                    if (stopped || current != call) return;
                    remaining();
                    if (!call.dispatch.compareAndSet(0, 1)) return;
                    // Logical dispatch admission, not proof of physical wire/remote consumption.
                    dispatchCommitted = true;
                    call.bindingPending = true;
                    awaitingFutures++;
                    remote = Remote.UNKNOWN;
                }
                Call admitted = call;
                CompletableFuture<HttpResponse<byte[]>> future = exchange.send(call.request, info -> headers(admitted, info));
                if (future == null) throw new IllegalStateException();
                boolean cancelFuture;
                synchronized (this) {
                    call.future = future;
                    cancelFuture = stopped || current != call;
                }
                if (cancelFuture) future.cancel(true);
                future.whenComplete((response, error) -> completed(admitted, response, error));
                futureBound(call, false);
            } catch (RuntimeException unavailable) {
                if (call != null) futureBound(call, true);
                terminate(unknown());
            }
        }

        private HttpResponse.BodySubscriber<byte[]> headers(Call call, HttpResponse.ResponseInfo info) {
            synchronized (this) {
                boolean accepted = false;
                try {
                    remaining();
                    accepted = current == call && !stopped && info.statusCode() == 200 && acceptable(info.headers());
                    cancel(call.phaseTimer);
                    if (accepted) call.phaseTimer = timer.schedule(() -> terminate(unknown()),
                            Math.min(remaining(), limits.body().toNanos()), TimeUnit.NANOSECONDS);
                } catch (RuntimeException unavailable) { accepted = false; }
                int expectedLength = accepted && !info.headers().allValues("Content-Length").isEmpty()
                        ? Integer.parseInt(info.headers().firstValue("Content-Length").orElseThrow()) : -1;
                BoundedBody body = new BoundedBody(accepted, expectedLength,
                        () -> !stopped && current == call && remaining() > 0);
                call.body = body;
                return body;
            }
        }

        private void completed(Call call, HttpResponse<byte[]> response, Throwable error) {
            byte[] bytes = response == null ? null : response.body();
            synchronized (this) {
                if (stopped || current != call) { wipe(bytes); return; }
                cancel(call.phaseTimer);
                current = null;
                processing++;
            }
            Outcome terminal = Outcome.RESPONSE_REJECTED;
            boolean nextClaim = false;
            try {
                remaining();
                if (error != null || response == null) terminal = unknown();
                else if (!call.request.equals(response.request()) || !call.request.uri().equals(response.uri())
                        || response.previousResponse().isPresent() || response.statusCode() != 200
                        || !acceptable(response.headers())) terminal = Outcome.RESPONSE_REJECTED;
                else if (call.phase == Phase.LEASE) {
                    try (var lease = RawSourceSuccessCodec.decodeLease(bytes, bytes == null ? 0 : bytes.length,
                            budget.clock().instant(), material.approvedUntil)) {
                        byte[] cap = lease.copyCapability();
                        synchronized (this) {
                            if (stopped) { wipe(cap); return; }
                            capability = cap; remote = Remote.LEASE_ACK_NOT_CLEANED;
                        }
                    }
                    nextClaim = true;
                } else {
                    RawSourceSuccessCodec.decodeClaim(bytes, bytes == null ? 0 : bytes.length,
                            budget.clock().instant(), material.approvedUntil);
                    synchronized (this) {
                        if (stopped) return;
                        remote = Remote.CLAIM_ACK_NOT_CLEANED;
                    }
                    terminal = Outcome.CLAIMED_NOT_ARMED;
                }
            } catch (RuntimeException invalid) { terminal = Outcome.RESPONSE_REJECTED; }
            finally {
                // Clear this response before starting a synchronous next response or
                // publishing a terminal cleanup receipt. Cancellation must not wait
                // for an arbitrary completion callback/clock implementation.
                wipe(bytes); call.releaseBody();
                Receipt update;
                synchronized (this) {
                    processing--;
                    update = cleanupUpdate();
                }
                if (update != null) publish(update);
            }
            if (nextClaim) send(Phase.CLAIM);
            else terminate(terminal);
        }

        private void futureBound(Call call, boolean failed) {
            Receipt update;
            synchronized (this) {
                if (!call.bindingPending) return;
                call.bindingPending = false;
                awaitingFutures--;
                if (failed) cancellationUnconfirmed = true;
                update = cleanupUpdate();
            }
            if (update != null) publish(update);
        }
        private Receipt cleanupUpdate() {
            boolean complete = processing == 0 && awaitingFutures == 0 && !cancellationUnconfirmed;
            if (!stopped || lastReceipt == null || lastReceipt.ownedBytesClearedAndCancelRequested() == complete) return null;
            lastReceipt = new Receipt(requestId, ++receiptRevision, phase, lastReceipt.outcome(), remote,
                    complete, cleanupRequested, dispatchCommitted);
            return lastReceipt;
        }

        private void terminate(Outcome outcome) {
            Call active;
            ScheduledFuture<?> total;
            Material owned;
            byte[] cap;
            synchronized (this) {
                if (stopped) return;
                stopped = true;
                active = current; current = null;
                if (active != null) active.dispatch.compareAndSet(0, 2);
                total = totalTimer;
                owned = material; cap = capability; capability = null;
            }
            // Never hold the handle monitor while cancelling futures/subscribers: callbacks
            // can run synchronously and acquire this handle from a body completion.
            cancel(total);
            if (active != null) {
                cancel(active.phaseTimer);
                if (active.future != null) active.future.cancel(true);
                active.releaseBody();
            }
            if (owned != null) owned.close();
            wipe(cap);
            Receipt receipt;
            boolean notify;
            synchronized (this) {
                receipt = new Receipt(requestId, ++receiptRevision, phase, outcome, remote,
                        processing == 0 && awaitingFutures == 0 && !cancellationUnconfirmed, cleanupRequested, dispatchCommitted);
                lastReceipt = receipt;
                notify = !notified; notified = true;
            }
            publish(receipt);
            if (notify) try { receiver.failed(); } catch (RuntimeException ignored) { }
        }
        private void publish(Receipt receipt) {
            try { receipts.accept(receipt); } catch (RuntimeException ignored) { }
        }
        @Override public void close() { terminate(Outcome.LOCAL_CLOSED); }
        @Override public void invalidateOwnedClaim() {
            Receipt updated = null;
            synchronized (this) {
                cleanupRequested = true;
                if (lastReceipt != null) {
                    updated = new Receipt(requestId, ++receiptRevision, phase, lastReceipt.outcome(), remote,
                            lastReceipt.ownedBytesClearedAndCancelRequested(), true, dispatchCommitted);
                    lastReceipt = updated;
                }
            }
            if (updated != null) publish(updated);
            // K01-B: no fourth route, no remote purge or ACK inferred from this void callback.
            terminate(Outcome.LOCAL_CLOSED);
        }
    }

    private static boolean acceptable(HttpHeaders headers) {
        var type = headers.allValues("Content-Type");
        if (type.size() != 1 || !type.get(0).matches("(?i)application/json(?:\\s*;\\s*charset=utf-8)?")) return false;
        var encoding = headers.allValues("Content-Encoding");
        if (encoding.size() > 1 || (!encoding.isEmpty() && !"identity".equalsIgnoreCase(encoding.get(0)))) return false;
        var lengths = headers.allValues("Content-Length");
        if (lengths.size() > 1) return false;
        if (!lengths.isEmpty()) {
            String value = lengths.get(0);
            if (!value.matches("0|[1-9][0-9]{0,9}") || Long.parseLong(value) > RawSourceSuccessCodec.MAX_RESPONSE_BYTES) return false;
        }
        return headers.allValues("Cache-Control").stream().anyMatch(v -> v.equalsIgnoreCase("no-store"));
    }

    private static final class Call {
        final Phase phase;
        final HttpRequest request;
        CompletableFuture<HttpResponse<byte[]>> future;
        ScheduledFuture<?> phaseTimer;
        BoundedBody body;
        final java.util.concurrent.atomic.AtomicInteger dispatch = new java.util.concurrent.atomic.AtomicInteger();
        boolean bindingPending;
        Call(Phase phase, HttpRequest request) { this.phase = phase; this.request = request; }
        void releaseBody() { if (body != null) body.close(); }
    }
    private interface Live { boolean get(); }
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]>, AutoCloseable {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final Live live;
        private byte[] buffer;
        private byte[] delivered;
        private final int expectedLength;
        private int used;
        private Flow.Subscription subscription;
        BoundedBody(boolean accepted, int expectedLength, Live live) {
            this.live = live;
            this.expectedLength = expectedLength;
            if (accepted) buffer = new byte[RawSourceSuccessCodec.MAX_RESPONSE_BYTES];
            else result.completeExceptionally(new IllegalStateException("RAW metadata response rejected"));
        }
        @Override public CompletionStage<byte[]> getBody() { return result; }
        @Override public synchronized void onSubscribe(Flow.Subscription value) {
            if (subscription != null || result.isDone()) { value.cancel(); return; }
            subscription = value; value.request(1);
        }
        @Override public synchronized void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) return;
            try {
                if (!live.get()) throw new IllegalStateException();
                for (ByteBuffer bytes : buffers) {
                    if (bytes.remaining() > buffer.length - used) throw new IllegalStateException();
                    int n = bytes.remaining(); bytes.get(buffer, used, n); used += n;
                }
                subscription.request(1);
            } catch (RuntimeException error) { fail(); }
        }
        @Override public synchronized void onError(Throwable error) { fail(); }
        @Override public synchronized void onComplete() {
            if (result.isDone()) return;
            try {
                if (!live.get() || (expectedLength >= 0 && used != expectedLength)) throw new IllegalStateException();
                byte[] body = Arrays.copyOf(buffer, used);
                delivered = body;
                wipe(buffer); buffer = null;
                if (!result.complete(body)) wipe(body);
            } catch (RuntimeException error) { fail(); }
        }
        private void fail() {
            wipe(buffer); buffer = null;
            if (subscription != null) try { subscription.cancel(); } catch (RuntimeException ignored) { }
            result.completeExceptionally(new IllegalStateException("RAW metadata response unavailable"));
        }
        @Override public synchronized void close() {
            if (!result.isDone()) fail();
            wipe(buffer); buffer = null;
            wipe(delivered); delivered = null;
        }
    }
    private static void cancel(ScheduledFuture<?> future) { if (future != null) future.cancel(false); }
    private static void wipe(byte[] bytes) { if (bytes != null) Arrays.fill(bytes, (byte) 0); }
}
