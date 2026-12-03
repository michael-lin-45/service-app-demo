package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.i18n.TurnContext;
import com.mobilebank.cohort.NativeTurnRoster;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;

/** Assigns an actual provider invocation to the current APP turn. */
public final class InferenceTurnChatModel implements ChatModel {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SPRING_AI_ERROR = Pattern.compile("^(400|413|422) - (\\{.*})$", Pattern.DOTALL);
    private static final Set<String> CODES = Set.of("context_length_exceeded", "context_window_exceeded",
            "input_token_limit_exceeded");
    private final ChatModel delegate;

    public InferenceTurnChatModel(ChatModel delegate) { this.delegate = delegate; }

    @Override public ChatOptions getDefaultOptions() { return delegate.getDefaultOptions(); }

    @Override public ChatResponse call(Prompt prompt) {
        Runnable markFailure = enter(executionId());
        try {
            return delegate.call(prompt);
        } catch (RuntimeException failure) {
            observe(failure, markFailure);
            throw failure;
        }
    }

    @Override public Flux<ChatResponse> stream(Prompt prompt) {
        String executionId = executionId();
        return Flux.defer(() -> {
            Runnable markFailure = enter(executionId);
            return Flux.defer(() -> delegate.stream(prompt)).doOnError(failure -> observe(failure, markFailure));
        });
    }

    private static String executionId() {
        var turn = TurnContext.boundExecution();
        return turn == null ? null : turn.turnId();
    }

    private static Runnable enter(String executionId) { return NativeTurnRoster.modelEntered(executionId); }

    private static void observe(Throwable failure, Runnable markFailure) {
        if (contextLimit(failure)) markFailure.run();
    }

    static boolean contextLimit(Throwable failure) {
        for (int depth = 0; failure != null && depth < 12; depth++, failure = failure.getCause()) {
            if (failure instanceof RestClientResponseException http
                    && matches(http.getStatusCode().value(), http.getResponseBodyAsString())) return true;
            if (failure instanceof WebClientResponseException http
                    && matches(http.getStatusCode().value(), http.getResponseBodyAsString())) return true;
            if (failure instanceof NonTransientAiException && failure.getMessage() != null) {
                var response = SPRING_AI_ERROR.matcher(failure.getMessage());
                if (response.matches() && matches(Integer.parseInt(response.group(1)), response.group(2))) return true;
            }
        }
        return false;
    }

    private static boolean matches(int status, String body) {
        if ((status != 400 && status != 413 && status != 422) || body == null || body.length() > 65_536) return false;
        try {
            return CODES.contains(JSON.readTree(body).path("error").path("code").asText(""));
        } catch (java.io.IOException invalidBody) {
            return false;
        }
    }
}
