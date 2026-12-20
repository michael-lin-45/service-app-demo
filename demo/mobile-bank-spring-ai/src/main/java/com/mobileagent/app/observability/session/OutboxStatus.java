package com.mobileagent.app.observability.session;

public enum OutboxStatus {
    PENDING,
    SENDING,
    SENT,
    DEAD
}
