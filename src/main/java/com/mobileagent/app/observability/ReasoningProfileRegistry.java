package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static com.mobileagent.app.observability.ReasoningFrameDecoder.Profile;

/** Exact routing from trusted outbound configuration. Response content cannot select a dialect. */
final class ReasoningProfileRegistry {
    enum Vendor { SENSENOVA, QWEN, DEEPSEEK, ZHIPU, KIMI, ARK, OPENAI, CLAUDE, GEMINI }
    enum Protocol { CHAT, RESPONSES, MESSAGES, GENERATE_CONTENT, INTERACTIONS }
    enum Mode { SYNC, STREAM }
    enum State { UNREGISTERED, DISABLED, BOUND }

    record Route(Vendor vendor, Protocol protocol, URI endpoint, String model, Mode mode) {
        Route {
            Objects.requireNonNull(vendor);
            Objects.requireNonNull(protocol);
            Objects.requireNonNull(mode);
            validateEndpoint(endpoint);
            if (model == null || model.isBlank() || !model.equals(model.strip())) {
                throw new IllegalArgumentException("Invalid model identity");
            }
        }

        @Override public String toString() {
            return "Route[vendor=" + vendor + ", protocol=" + protocol + ", mode=" + mode + "]";
        }
    }

    record Binding(String id, String revision, Route route, Profile dialect, boolean enabled,
                   ReasoningResponsesStream.Sequence sequence) {
        Binding {
            validateIdentifier(id);
            validateIdentifier(revision);
            Objects.requireNonNull(route);
            if (!supports(route, dialect)) throw new IllegalArgumentException("Dialect does not match route");
            boolean needsSequence = route.protocol() == Protocol.RESPONSES && route.mode() == Mode.STREAM;
            if (needsSequence != (sequence != null)) throw new IllegalArgumentException("Unexpected sequence policy");
        }
    }

    static final class Selection {
        private final State state;
        private final Binding binding;

        private Selection(State state, Binding binding) {
            this.state = state;
            this.binding = binding;
        }

        State state() { return state; }

        Optional<Binding> binding() { return Optional.ofNullable(binding); }

        List<ReasoningFrameDecoder.Part> decode(JsonNode frame) {
            if (binding == null || !ReasoningFrameDecoder.matchesResponseModel(frame, binding.route().model())) return List.of();
            return ReasoningFrameDecoder.decode(binding.dialect(), binding.route().mode() == Mode.STREAM, frame);
        }

        Optional<ReasoningResponsesStream> openResponsesStream(ReasoningResponsesStream.Limits limits) {
            if (binding == null || binding.sequence() == null) return Optional.empty();
            return Optional.of(new ReasoningResponsesStream(binding.dialect(), binding.sequence(), limits, binding.route().model()));
        }
    }

    private record Identity(String id, String revision) {}

    private final Map<Route, Binding> bindings;

    ReasoningProfileRegistry(Collection<Binding> entries) {
        var byRoute = new HashMap<Route, Binding>();
        var identities = new HashSet<Identity>();
        for (Binding entry : entries) {
            if (byRoute.putIfAbsent(entry.route(), entry) != null
                    || !identities.add(new Identity(entry.id(), entry.revision()))) {
                throw new IllegalArgumentException("Duplicate reasoning binding");
            }
        }
        bindings = Map.copyOf(byRoute);
    }

    Selection select(Route outbound) {
        Binding match = bindings.get(Objects.requireNonNull(outbound));
        if (match == null) return new Selection(State.UNREGISTERED, null);
        if (!match.enabled()) return new Selection(State.DISABLED, null);
        return new Selection(State.BOUND, match);
    }

    private static boolean supports(Route route, Profile dialect) {
        if (dialect == null) return false;
        return switch (dialect) {
            case SENSENOVA_CHAT -> matches(route, Vendor.SENSENOVA, Protocol.CHAT);
            case QWEN_CHAT -> matches(route, Vendor.QWEN, Protocol.CHAT);
            case DEEPSEEK_CHAT -> matches(route, Vendor.DEEPSEEK, Protocol.CHAT);
            case GLM_CHAT -> matches(route, Vendor.ZHIPU, Protocol.CHAT);
            case KIMI_CHAT -> matches(route, Vendor.KIMI, Protocol.CHAT);
            case ARK_SUMMARIZED_CHAT -> matches(route, Vendor.ARK, Protocol.CHAT);
            case DEEPSEEK_RESPONSES -> matches(route, Vendor.DEEPSEEK, Protocol.RESPONSES);
            case QWEN_RESPONSES_UNCLASSIFIED -> matches(route, Vendor.QWEN, Protocol.RESPONSES);
            case OPENAI_RESPONSES -> matches(route, Vendor.OPENAI, Protocol.RESPONSES);
            case ARK_SUMMARIZED_RESPONSES -> matches(route, Vendor.ARK, Protocol.RESPONSES);
            case CLAUDE_SUMMARIZED_MESSAGES, CLAUDE_OMITTED_MESSAGES -> matches(route, Vendor.CLAUDE, Protocol.MESSAGES);
            case GEMINI_GENERATE_CONTENT -> matches(route, Vendor.GEMINI, Protocol.GENERATE_CONTENT);
            case GEMINI_INTERACTIONS -> matches(route, Vendor.GEMINI, Protocol.INTERACTIONS) && route.mode() == Mode.STREAM;
        };
    }

    private static boolean matches(Route route, Vendor vendor, Protocol protocol) {
        return route.vendor() == vendor && route.protocol() == protocol;
    }

    private static void validateEndpoint(URI endpoint) {
        Objects.requireNonNull(endpoint);
        String host = endpoint.getHost();
        String scheme = endpoint.getScheme();
        boolean https = "https".equalsIgnoreCase(scheme);
        boolean loopback = "http".equalsIgnoreCase(scheme) && ("127.0.0.1".equals(host) || "[::1]".equals(host));
        if ((!https && !loopback) || host == null || endpoint.getUserInfo() != null
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                || !endpoint.normalize().equals(endpoint) || endpoint.getRawPath().isEmpty()) {
            throw new IllegalArgumentException("Invalid configured model endpoint");
        }
    }

    private static void validateIdentifier(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.-]{1,128}")) {
            throw new IllegalArgumentException("Invalid reasoning binding identifier");
        }
    }
}
