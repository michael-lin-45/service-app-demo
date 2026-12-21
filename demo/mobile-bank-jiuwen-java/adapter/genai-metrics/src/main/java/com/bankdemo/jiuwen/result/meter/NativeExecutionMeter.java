/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */
package com.bankdemo.jiuwen.result.meter;

/**
 * Native execution meter for the bank carrier (79 supplement §3).
 *
 * <p>Every logical LLM execution and every real tool execution has exactly one
 * metric owner here; values come only from the real execution hooks, never from
 * span counts, answer text or synthetic samples. A sampling rate of zero must
 * not disable this meter, while an OTel SDK that is off must be reported as
 * "not exported" instead of silently pretending measurements exist.</p>
 *
 * @since 0.1.17
 */
public interface NativeExecutionMeter {

    /**
     * Begin one logical LLM execution.
     *
     * @param call trusted call coordinates from the real model hook
     * @return measurement handle; {@code finish} must be called exactly once
     */
    LlmMeasurement beginLlm(TrustedExecution.TrustedLlmCall call);
    /** Only a bound actual Agent execution can own this sample; absent implementations stay absent. */
    default AgentMeasurement beginAgent(TrustedExecution.TrustedAgentCall call) { return completion -> { }; }
    interface AgentMeasurement { void finish(TrustedExecution.TrustedAgentCompletion completion); }

    /**
     * Record one real tool execution (completed or failed). Confirmation
     * cancellations that never executed the tool must not call this.
     *
     * @param execution trusted execution coordinates
     */
    void toolExecuted(TrustedExecution.TrustedToolExecution execution);

    /**
     * @return whether measurements are actually exported right now
     */
    boolean exporting();

    /** Recording may precede the first export. Existing explicit meters use their enable state. */
    default boolean recordingEnabled() {
        return exporting();
    }

    /** Handle of one logical LLM execution. */
    interface LlmMeasurement {
        /** Real dispatch boundary, same monotonic clock as firstOutput/finish. */
        default void startedAt(long monotonicNanos) { }
        /** Only the actual provider arm supplies the paired wall/monotonic anchor. */
        default void providerStartedAt(long monotonicNanos, long epochNanos) { startedAt(monotonicNanos); }
        /** Provider-origin per-field presence, never legacy getter defaults. */
        default void providerUsage(TrustedExecution.TrustedProviderUsage usage) { }

        /** One actual provider HTTP exchange, including its own identity and terminal clocks. */
        default void providerExchange(TrustedExecution.ProviderExchangeObservation observation) { }


        /**
         * Record the first effective output moment, when the execution boundary
         * can really observe it. Unbound generic meters retain this no-op;
         * the canonical provider owner implements the effective-output hook.
         * Total duration is not a substitute for first output.
         *
         * @param monotonicNanos monotonic timestamp of the first output
         */
        default void firstOutput(long monotonicNanos) {
            // deliberately empty: no real first-output hook is bound yet
        }

        /**
         * Finish the execution exactly once.
         *
         * @param completion trusted completion coordinates
         */
        void finish(TrustedExecution.TrustedLlmCompletion completion);
    }
}
