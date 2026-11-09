package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.agent.interceptor.*;
import com.mobileagent.app.i18n.TurnContext;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;
import java.util.Map;
import java.util.function.Supplier;

/** Guard nested agent iterations using request metadata, independently of telemetry/thread inheritance. */
public final class AgentCancellationInterceptors {
    private AgentCancellationInterceptors() {}

    public static ModelInterceptor model() { return model(null); }

    /** Explicit roles at user-facing agent leaves do not depend on telemetry span naming. */
    public static ModelInterceptor model(com.mobileagent.app.i18n.PromptRole role) {
        return model(role, null, null);
    }

    /** Immutable instruction pair, selected only after this call's Frozen is bound. */
    public static ModelInterceptor model(com.mobileagent.app.i18n.PromptRole role,
                                         String originalInstruction, String englishInstruction) {
        return new ModelInterceptor() {
            @Override public String getName() { return "TurnModelCancellation"; }
            @Override public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                var turn = turn(request.getContext());
                return scoped(turn, () -> {
                    String locale = turn != null ? turn.locale() : TurnContext.locale();
                    var localized = localizeInstruction(request, locale, originalInstruction, englishInstruction);
                    var system = localized.getSystemMessage();
                    var prepared = role == null || !com.mobileagent.app.i18n.AppLocale.isEnglish(locale) ? localized
                            : ModelRequest.builder(localized).systemMessage(new org.springframework.ai.chat.messages.SystemMessage(
                                    com.mobileagent.app.i18n.PromptAssembler.apply(system == null ? "" : system.getText(), role, locale))).build();
                    var response = handler.call(prepared);
                    if (response.getMessage() instanceof Flux<?> source) {
                        @SuppressWarnings("unchecked") var stream = (Flux<ChatResponse>) source;
                        return ModelResponse.of(subscribeInTurn(turn, stream)
                                .doOnNext(ignored -> scoped(turn, () -> null))
                                .doOnComplete(() -> scoped(turn, () -> null))
                                .onErrorMap(error -> mapError(turn, error)));
                    }
                    return response;
                });
            }
        };
    }

    /** Immutable system-prompt pair for agents configured with {@code systemPrompt(...)}. */
    public static ModelInterceptor systemPrompt(String originalPrompt, String englishPrompt) {
        return new ModelInterceptor() {
            @Override public String getName() { return "TurnSystemPromptLocale"; }
            @Override public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
                var turn = turn(request.getContext());
                return scoped(turn, () -> {
                    String locale = turn != null ? turn.locale() : TurnContext.locale();
                    var prepared = localizeSystemPrompt(request, locale, originalPrompt, englishPrompt);
                    var response = handler.call(prepared);
                    if (response.getMessage() instanceof Flux<?> source) {
                        @SuppressWarnings("unchecked") var stream = (Flux<ChatResponse>) source;
                        return ModelResponse.of(subscribeInTurn(turn, stream)
                                .doOnNext(ignored -> scoped(turn, () -> null))
                                .doOnComplete(() -> scoped(turn, () -> null))
                                .onErrorMap(error -> mapError(turn, error)));
                    }
                    return response;
                });
            }
        };
    }

    private static ModelRequest localizeSystemPrompt(ModelRequest request, String locale,
                                                     String original, String english) {
        if (!com.mobileagent.app.i18n.AppLocale.isEnglish(locale) || english == null) return request;
        if (original == null || original.isBlank() || english.isBlank())
            throw new IllegalStateException("Incomplete bilingual system prompt");
        var system = request.getSystemMessage();
        if (system == null) throw new IllegalStateException("Current system prompt missing");
        int prefixEnd = matchingPrefixEnd(system.getText(), original);
        if (prefixEnd < 0)
            throw new IllegalStateException("Current system prompt no longer matches registered source");
        return ModelRequest.builder(request)
                .systemMessage(new org.springframework.ai.chat.messages.SystemMessage(
                        english + system.getText().substring(prefixEnd)))
                .build();
    }

    private static ModelRequest localizeInstruction(ModelRequest request, String locale,
                                                    String original, String english) {
        if (!com.mobileagent.app.i18n.AppLocale.isEnglish(locale) || english == null) return request;
        if (original == null || original.isBlank() || english.isBlank())
            throw new IllegalStateException("Incomplete bilingual agent instruction");
        var messages = new java.util.ArrayList<>(request.getMessages());
        // The framework appends the CURRENT instruction last; older turns are historical facts.
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof com.alibaba.cloud.ai.graph.serializer.AgentInstructionMessage instruction) {
                String text = instruction.getText();
                int prefixEnd = matchingPrefixEnd(text, original);
                if (prefixEnd < 0)
                    throw new IllegalStateException("Current agent instruction no longer matches registered source");
                messages.set(i, instruction.mutate().text(english + text.substring(prefixEnd)).build());
                return ModelRequest.builder(request).messages(messages).build();
            }
        }
        throw new IllegalStateException("Current agent instruction missing");
    }

    /** ST normalizes mixed resource/builder line endings on Windows. Match only that
     * equivalence, preserving every character of the framework-appended suffix. */
    private static int matchingPrefixEnd(String text, String prefix) {
        int at = 0, expected = 0;
        while (expected < prefix.length()) {
            if (at >= text.length()) return -1;
            char left = prefix.charAt(expected), right = text.charAt(at);
            if ((left == '\r' || left == '\n') && (right == '\r' || right == '\n')) {
                expected += left == '\r' && expected + 1 < prefix.length() && prefix.charAt(expected + 1) == '\n' ? 2 : 1;
                at += right == '\r' && at + 1 < text.length() && text.charAt(at + 1) == '\n' ? 2 : 1;
            } else {
                if (left != right) return -1;
                expected++; at++;
            }
        }
        return at;
    }

    public static ToolInterceptor tool() {
        return new ToolInterceptor() {
            @Override public String getName() { return "TurnToolCancellation"; }
            @Override public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
                return scoped(turn(request.getContext()), () -> handler.call(request));
            }
        };
    }

    private static TurnContext.Frozen turn(Map<String, Object> context) {
        return context != null && context.get(CancellableNode.TURN_METADATA) instanceof TurnContext.Frozen frozen
                ? frozen : null;
    }

    private static Flux<ChatResponse> subscribeInTurn(TurnContext.Frozen turn, Flux<ChatResponse> source) {
        // ChatClient invokes model.stream lazily during subscribe, after a defer supplier has returned.
        // Delegate the original subscriber so demand and cancellation remain owned by the caller.
        return Flux.<ChatResponse>from(subscriber -> {
            var previous = TurnContext.boundExecution();
            TurnContext.bindCurrent(turn);
            try {
                CancellationGuard.check();
                source.subscribe(subscriber);
                // Do not throw after subscribe: a synchronous source may already have sent its terminal signal.
            } catch (RuntimeException | Error failure) {
                CancellationGuard.rethrowIfCancelled(failure);
                throw failure;
            } finally { restore(previous); }
        });
    }

    private static <T> T scoped(TurnContext.Frozen turn, Supplier<T> action) {
        var previous = TurnContext.boundExecution();
        TurnContext.bindCurrent(turn);
        try {
            CancellationGuard.check();
            T result = action.get();
            CancellationGuard.check();
            return result;
        } catch (RuntimeException | Error failure) {
            CancellationGuard.rethrowIfCancelled(failure);
            throw failure;
        } finally { restore(previous); }
    }

    private static Throwable mapError(TurnContext.Frozen turn, Throwable error) {
        var previous = TurnContext.boundExecution();
        TurnContext.bindCurrent(turn);
        try { CancellationGuard.rethrowIfCancelled(error); return error; }
        catch (RuntimeException cancelled) { return cancelled; }
        finally { restore(previous); }
    }

    private static void restore(TurnContext.Frozen previous) {
        TurnContext.bindCurrent(previous != null && !previous.cancellation().isCancelled() ? previous : null);
    }
}
