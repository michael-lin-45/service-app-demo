package com.bankdemo.jiuwen.workflow;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.common.export.*;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Test-only OTel transport SPI. Serializes real exporter payloads in memory; opens no socket. */
public final class NoNetworkHttpSenderProvider implements HttpSenderProvider {
    static final AtomicInteger created = new AtomicInteger();
    static final AtomicInteger shutdowns = new AtomicInteger();
    static final List<byte[]> messages = Collections.synchronizedList(new ArrayList<>());
    static volatile HttpSenderConfig lastConfig;
    public NoNetworkHttpSenderProvider() { }
    @Override public HttpSender createSender(HttpSenderConfig config) {
        created.incrementAndGet();lastConfig=config;
        return new HttpSender() {
            private boolean closed;
            @Override public void send(MessageWriter writer, Consumer<HttpResponse> response, Consumer<Throwable> error) {
                if(closed){error.accept(new IllegalStateException("component sender closed"));return;}
                try {
                    var bytes=new ByteArrayOutputStream();writer.writeMessage(bytes);messages.add(bytes.toByteArray());
                    response.accept(new HttpResponse() {
                        public int getStatusCode(){return 200;} // synthetic SDK transport acknowledgement, not an HTTP response
                        public String getStatusMessage(){return "COMPONENT_IN_MEMORY_ACK";}
                        public byte[] getResponseBody(){return new byte[0];}
                    });
                } catch(Exception failure){error.accept(failure);}
            }
            @Override public synchronized CompletableResultCode shutdown() {
                if(!closed){closed=true;shutdowns.incrementAndGet();}
                return CompletableResultCode.ofSuccess();
            }
        };
    }
}
