package com.mobileagent.app.observability;

import org.junit.jupiter.api.Test;

import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** JRAW-P01: discoverable regression for the two controlled A2 ordering observations. */
class RawMetadataCompletionOrderTest {
    @Test
    void completedResponseThroughProvidedHandlerIsClearedBeforeCleanupReceipt() {
        verifyCompletionOrder(true);
    }

    @Test
    void completedResponseBypassingHandlerIsClearedBeforeCleanupReceipt() {
        verifyCompletionOrder(false);
    }

    private void verifyCompletionOrder(boolean throughHandler) {
        var fixture = new RawMetadataHttpClientTest.Fixture();
        var responseBytes = new AtomicReference<byte[]>();
        var earlyReceipts = new AtomicInteger();
        RawMetadataHttpClient.Exchange exchange = (request, handler) -> {
            CompletableFuture<HttpResponse<byte[]>> future;
            if (throughHandler) {
                var pending = new RawMetadataHttpClientTest.Pending(request, handler);
                pending.answer(RawMetadataHttpClientTest.lease());
                responseBytes.set(pending.future.join().body());
                future = pending.future;
            } else {
                byte[] bytes = RawMetadataHttpClientTest.lease();
                responseBytes.set(bytes);
                future = CompletableFuture.completedFuture(new RawMetadataHttpClientTest.Response(
                        request, request.uri(), 200,
                        HttpHeaders.of(RawMetadataHttpClientTest.headersFor(bytes.length), (a, b) -> true),
                        bytes, Optional.empty()));
            }
            // Stop after dispatch commit but before the completed future is returned/bound.
            fixture.timer.advance(Duration.ofSeconds(5));
            return future;
        };
        var client = new RawMetadataHttpClient(RawMetadataHttpClientTest.ORIGIN,
                context -> fixture.material(), exchange, fixture.timer,
                () -> fixture.clock.nanos, fixture.limits, receipt -> {
                    fixture.receipts.add(receipt);
                    byte[] bytes = responseBytes.get();
                    if (receipt.ownedBytesClearedAndCancelRequested() && bytes != null) {
                        for (byte value : bytes) {
                            if (value != 0) {
                                earlyReceipts.incrementAndGet();
                                break;
                            }
                        }
                    }
                });
        client.start(RawMetadataHttpClientTest.CONTEXT, fixture.budget(), fixture.receiver);
        assertEquals(0, earlyReceipts.get(), "cleanup receipt must follow response-byte clearing");
        assertNotNull(responseBytes.get());
        for (byte value : responseBytes.get()) assertEquals(0, value, "final response bytes");
        assertEquals(0, fixture.receiver.ready, "metadata transport must not create a usable grant");
    }
}
