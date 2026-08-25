package com.mobileagent.app.observability.session;

public record DeliveryResult(
        boolean successful,
        boolean permanentFailure,
        int statusCode,
        String resultCode) {

    public static DeliveryResult success(int statusCode, String resultCode) {
        return new DeliveryResult(true, false, statusCode, resultCode);
    }

    public static DeliveryResult transientFailure(int statusCode, String resultCode) {
        return new DeliveryResult(false, false, statusCode, resultCode);
    }

    public static DeliveryResult permanentFailure(int statusCode, String resultCode) {
        return new DeliveryResult(false, true, statusCode, resultCode);
    }
}
