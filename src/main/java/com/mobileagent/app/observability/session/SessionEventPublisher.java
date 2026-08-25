package com.mobileagent.app.observability.session;

public interface SessionEventPublisher {
    void publish(SessionEvent event);
}
