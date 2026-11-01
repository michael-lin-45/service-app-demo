package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.ServeInputBoundary;
import com.openjiuwen.service.spec.spi.ServeRootResult;
import com.openjiuwen.service.spec.spi.ServeRootState;
import io.opentelemetry.context.Context;
import java.util.List;
import java.util.Map;

/** Exactly one existing P161 owner per external input, shared by every Workflow tool/child. */
final class WorkflowInputBoundary {
    private final ServeInputBoundary boundary;
    private final WorkflowRequestContext request;

    private WorkflowInputBoundary(ServeInputBoundary boundary, WorkflowRequestContext request) {
        this.boundary = boundary;
        this.request = request;
    }

    static WorkflowInputBoundary open(InputTurnBoundaryFactory factory, String system, String producer,
            String session, String message, Context observationContext) {
        var serve = new ServeRequest();
        serve.setConversationId(session);
        serve.setMessages(List.of(Map.of("role", "user", "content", message)));
        serve.setObservationContext(observationContext);
        var boundary = factory.open(serve);
        serve.setInputTurnContext(boundary);
        String turn = InputTurnBoundaryFactory.currentTurnId(serve);
        return new WorkflowInputBoundary(boundary, new WorkflowRequestContext(system, producer, session, turn, observationContext));
    }

    WorkflowRequestContext request() { return request; }

    void complete(String visibleSummary) {
        boundary.finish(new ServeRootResult(ServeRootState.COMPLETED,
                new QueryResponse(Map.of("role", "assistant", "content", visibleSummary), request.sessionId()), null));
    }

    void fail() {
        boundary.finish(new ServeRootResult(ServeRootState.FAILED,
                new QueryResponse(Map.of("role", "assistant", "content", "只读工作流未完成"), request.sessionId()), null));
    }
}
