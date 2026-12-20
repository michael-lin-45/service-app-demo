package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.mobileagent.app.i18n.TurnContext;

/** Guard the actual node body, independently of trace listeners or their configuration. */
public final class CancellableNode {
    public static final String TURN_METADATA = "bank.turn.execution";
    private CancellableNode() {}

    public static AsyncNodeActionWithConfig node_async(NodeAction action) {
        return AsyncNodeActionWithConfig.node_async((state, config) -> {
            var previous = TurnContext.current();
            var frozen = config.metadata(TURN_METADATA).filter(TurnContext.Frozen.class::isInstance)
                    .map(TurnContext.Frozen.class::cast).orElse(previous);
            TurnContext.bindCurrent(frozen);
            try {
                CancellationGuard.check();
                var result = action.apply(state);
                CancellationGuard.check();
                return result;
            } catch (Exception failure) {
                CancellationGuard.rethrowIfCancelled(failure);
                throw failure;
            } finally {
                TurnContext.bindCurrent(previous != null && !previous.cancellation().isCancelled() ? previous : null);
            }
        });
    }
}
