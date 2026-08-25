package com.mobileagent.app.observability.payload;

public interface PayloadStore {

    String store(SensitivePayload payload);

    SensitivePayload read(String payloadRef, PayloadAccessRequest accessRequest);
}
