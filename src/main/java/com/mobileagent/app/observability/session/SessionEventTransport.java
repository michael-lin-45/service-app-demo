package com.mobileagent.app.observability.session;

public interface SessionEventTransport {
    DeliveryResult send(SessionEvent event) throws Exception;
}
