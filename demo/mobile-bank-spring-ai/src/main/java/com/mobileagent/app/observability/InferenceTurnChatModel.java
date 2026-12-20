package com.mobileagent.app.observability;

import com.mobileagent.app.config.ProviderFailure;
import com.mobileagent.app.i18n.TurnContext;
import com.mobilebank.cohort.NativeTurnRoster;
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
                    && ProviderFailure.matches(http.getStatusCode().value(), http.getResponseBodyAsString())) return true;
            if (failure instanceof WebClientResponseException http
                    && ProviderFailure.matches(http.getStatusCode().value(), http.getResponseBodyAsString())) return true;
            if (failure instanceof NonTransientAiException ai && ProviderFailure.parse(ai).contextLimit()) return true;
        }
        return false;
    }
}
