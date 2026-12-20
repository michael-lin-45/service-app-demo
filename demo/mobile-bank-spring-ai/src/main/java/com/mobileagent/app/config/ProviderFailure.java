package com.mobileagent.app.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.ai.retry.NonTransientAiException;

/** Decode the provider envelope at the model boundary. Never retain the response body. */
public record ProviderFailure(String status, boolean contextLimit) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SPRING_AI_ERROR = Pattern.compile("^([0-9]{3}) - (.*)$", Pattern.DOTALL);
    private static final Set<String> CODES = Set.of("context_length_exceeded", "context_window_exceeded",
            "input_token_limit_exceeded");

    public static ProviderFailure parse(NonTransientAiException failure) {
        String message = failure.getMessage();
        if (message != null) {
            var response = SPRING_AI_ERROR.matcher(message);
            if (response.matches()) {
                String status = response.group(1);
                return new ProviderFailure(status, matches(Integer.parseInt(status), response.group(2)));
            }
        }
        return new ProviderFailure(null, false);
    }

    public static boolean matches(int status, String body) {
        if ((status != 400 && status != 413 && status != 422) || body == null || body.length() > 65_536) return false;
        try {
            return CODES.contains(JSON.readTree(body).path("error").path("code").asText(""));
        } catch (java.io.IOException invalidBody) {
            return false;
        }
    }
}
