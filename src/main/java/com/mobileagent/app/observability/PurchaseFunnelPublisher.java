package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;

/** Durable sender for the actual starts and accepted orders of card-originated purchases. */
public final class PurchaseFunnelPublisher implements AutoCloseable {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(PurchaseFunnelPublisher.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration TIMEOUT = Duration.ofSeconds(1);
    private static final long RETENTION_MS = Duration.ofHours(24).toMillis();
    private static final String START = ".start.json";

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    private final URI endpoint;
    private final ProductInteractionIssuer issuer;
    private final Path directory;
    private final FileChannel lockFile;
    private final FileLock writerLock;
    private final ScheduledExecutorService dispatcher;
    private volatile boolean closed;

    PurchaseFunnelPublisher(URI endpoint, ProductInteractionIssuer issuer, Path directory) throws IOException {
        this.endpoint = endpoint;
        this.issuer = issuer;
        this.directory = Files.createDirectories(directory);
        this.lockFile = FileChannel.open(this.directory.resolve("writer.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            writerLock = lockFile.tryLock();
            if (writerLock == null) throw new IOException("Purchase funnel outbox already has a writer");
        } catch (IOException | RuntimeException error) {
            lockFile.close();
            throw error;
        }
        dispatcher = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "purchase-funnel-outbox");
            thread.setDaemon(true);
            return thread;
        });
        dispatcher.scheduleWithFixedDelay(this::dispatch, 0, 2, TimeUnit.SECONDS);
    }

    public static PurchaseFunnelPublisher fromEnvironment(String baseUrl, String system, String producer, Path directory) {
        ProductInteractionIssuer issuer = ProductInteractionIssuer.fromEnvironment(system, producer);
        if (issuer == null || baseUrl == null || baseUrl.isBlank()) return null;
        try {
            String override = System.getenv("BANK_PURCHASE_FUNNEL_PLATFORM_URL");
            String target = override == null || override.isBlank() ? baseUrl : override;
            URI endpoint = URI.create(target.replaceAll("/+$", "") + "/api/v1/ingest/purchase-flow");
            return new PurchaseFunnelPublisher(endpoint, issuer, directory);
        } catch (IOException | RuntimeException unavailable) {
            LOG.warn("Purchase funnel outbox unavailable: {}", unavailable.getClass().getSimpleName());
            return null;
        }
    }

    /** Return a local handle after the fact is durable, even during a receiver outage. */
    public synchronized String started(String session, String turn, String product) {
        if (closed || !valid(session, 64) || !valid(turn, 128) || !valid(product, 128)) return null;
        var handle = java.util.UUID.nameUUIDFromBytes((session + "\0" + turn).getBytes(StandardCharsets.UTF_8)).toString();
        try {
            Path startFile = directory.resolve(handle + START);
            if (Files.exists(rejectedFile(startFile))) return null;
            if (!Files.exists(startFile)) {
                write(startFile, new StartFact(session, turn, product, System.currentTimeMillis(), null));
            } else {
                StartFact stored = read(startFile, StartFact.class);
                if (!session.equals(stored.session()) || !turn.equals(stored.turn()) || !product.equals(stored.product())) {
                    return null;
                }
            }
            return handle;
        } catch (IOException failure) {
            LOG.warn("Purchase funnel start could not be persisted: {}", failure.getClass().getSimpleName());
            return null;
        }
    }

    public synchronized void accepted(String session, String turn, String product, String handle, String orderId) {
        if (closed || handle == null || !handle.matches("[0-9a-f-]{36}")
                || !valid(turn, 128) || !valid(orderId, 128)) return;
        Path startFile = directory.resolve(handle + START);
        Path completeFile = completeFile(handle);
        try {
            if (!Files.exists(startFile) || Files.exists(completeFile) || Files.exists(deliveredFile(completeFile))
                    || Files.exists(rejectedFile(completeFile))) return;
            StartFact start = read(startFile, StartFact.class);
            if (start.session().equals(session) && start.product().equals(product)) {
                write(completeFile, new AcceptedFact(turn, orderId, System.currentTimeMillis()));
            }
        } catch (IOException failure) {
            LOG.warn("Purchase funnel acceptance could not be persisted: {}", failure.getClass().getSimpleName());
        }
    }

    private void dispatch() {
        try (var files = Files.newDirectoryStream(directory, "*" + START)) {
            for (Path startFile : files) {
                if (closed || Thread.currentThread().isInterrupted()) return;
                try {
                    dispatch(startFile);
                } catch (IOException transientFailure) {
                    LOG.debug("Purchase funnel dispatch pending: {}", transientFailure.getClass().getSimpleName());
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        } catch (IOException | RuntimeException unavailable) {
            LOG.warn("Purchase funnel outbox scan failed: {}", unavailable.getClass().getSimpleName());
        }
    }

    private void dispatch(Path startFile) throws IOException, InterruptedException {
        String name = startFile.getFileName().toString();
        Path completeFile = completeFile(name.substring(0, name.length() - START.length()));
        StartFact start = read(startFile, StartFact.class);
        if (start.flowId() == null) {
            if (expired(start.occurredAt())) {
                reject(startFile);
                return;
            }
            Delivery delivered = send("started", start, start.turn(), start.occurredAt(), Map.of());
            if (delivered.permanent()) {
                reject(startFile);
                return;
            }
            if (delivered.flowId() == null) return;
            start = new StartFact(start.session(), start.turn(), start.product(), start.occurredAt(), delivered.flowId());
            synchronized (this) {
                write(startFile, start);
            }
        }
        if (!Files.exists(completeFile)) {
            if (expired(start.occurredAt())) {
                synchronized (this) {
                    if (!Files.exists(completeFile)) {
                        Files.deleteIfExists(deliveredFile(completeFile));
                        Files.deleteIfExists(startFile);
                    }
                }
            }
            return;
        }
        AcceptedFact accepted = read(completeFile, AcceptedFact.class);
        if (expired(accepted.occurredAt())) {
            reject(completeFile);
            return;
        }
        Delivery delivered = send("accepted", start, accepted.turn(), accepted.occurredAt(),
                Map.of("flowId", start.flowId(), "orderId", accepted.orderId()));
        synchronized (this) {
            if (delivered.permanent()) reject(completeFile);
            else if (start.flowId().equals(delivered.flowId())) {
                // Keep the completed intent for local duplicate submissions until retention expires.
                Files.move(completeFile, deliveredFile(completeFile),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private Delivery send(String stage, StartFact start, String turn, long occurredAt, Map<String, String> fields)
            throws IOException, InterruptedException {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("stage", stage);
        payload.put("sessionId", start.session());
        payload.put("turnId", turn);
        payload.put("productCode", start.product());
        payload.put("issuedAt", System.currentTimeMillis());
        payload.put("occurredAt", occurredAt);
        payload.putAll(fields);
        var request = HttpRequest.newBuilder(endpoint).timeout(TIMEOUT)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                        Map.of("binding", issuer.signPurchase(payload)))))
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        int status = response.statusCode();
        if (status == 200) {
            return new Delivery(JSON.readTree(response.body()).path("data").path("flowId").asText(null), false);
        }
        boolean permanent = status >= 400 && status < 500 && status != 408 && status != 429;
        if (permanent) LOG.warn("Purchase funnel {} rejected with HTTP {}", stage, status);
        return new Delivery(null, permanent);
    }

    private Path completeFile(String handle) {
        return directory.resolve(handle + ".complete.json");
    }

    private static Path deliveredFile(Path completeFile) {
        return completeFile.resolveSibling(completeFile.getFileName() + ".delivered");
    }

    private static Path rejectedFile(Path path) {
        return path.resolveSibling(path.getFileName() + ".rejected");
    }

    private synchronized void reject(Path path) throws IOException {
        Files.move(path, rejectedFile(path),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static boolean expired(long occurredAt) {
        return occurredAt < System.currentTimeMillis() - RETENTION_MS;
    }

    private static boolean valid(String value, int max) {
        return value != null && !value.isBlank() && value.length() <= max
                && value.chars().noneMatch(Character::isISOControl);
    }

    private static <T> T read(Path path, Class<T> type) throws IOException {
        return JSON.readValue(path.toFile(), type);
    }

    private void write(Path target, Object value) throws IOException {
        Path temp = Files.createTempFile(directory, "pending-", ".tmp");
        try {
            try (FileChannel file = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                ByteBuffer bytes = ByteBuffer.wrap(JSON.writeValueAsBytes(value));
                while (bytes.hasRemaining()) file.write(bytes);
                file.force(true);
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    @Override
    public void close() {
        closed = true;
        dispatcher.shutdownNow();
        try {
            if (dispatcher.awaitTermination(4, TimeUnit.SECONDS)) {
                writerLock.release();
                lockFile.close();
            } else {
                LOG.warn("Purchase funnel writer did not stop before shutdown deadline");
            }
        } catch (IOException failure) {
            LOG.warn("Purchase funnel writer lock could not be closed: {}", failure.getClass().getSimpleName());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private record StartFact(String session, String turn, String product, long occurredAt, String flowId) { }
    private record AcceptedFact(String turn, String orderId, long occurredAt) { }
    private record Delivery(String flowId, boolean permanent) { }
}
