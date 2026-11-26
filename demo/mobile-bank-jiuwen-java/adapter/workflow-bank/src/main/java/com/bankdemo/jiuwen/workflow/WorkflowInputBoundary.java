package com.bankdemo.jiuwen.workflow;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.InputTurnBoundaryFactory;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.ServeInputBoundary;
import com.openjiuwen.service.spec.spi.ServeInputSettlementReceipt;
import com.openjiuwen.service.spec.spi.ServeRootResult;
import com.openjiuwen.service.spec.spi.ServeRootState;
import io.opentelemetry.context.Context;
import java.util.List;
import java.util.Map;

/** Exactly one existing P161 owner per external input, shared by every Workflow tool/child. */
final class WorkflowInputBoundary {
    private final ServeRequest serveRequest;
    private final ServeInputBoundary boundary;
    private final WorkflowRequestContext request;

    private WorkflowInputBoundary(ServeRequest serveRequest, ServeInputBoundary boundary, WorkflowRequestContext request) {
        this.serveRequest = serveRequest;
        this.boundary = boundary;
        this.request = request;
    }

    static WorkflowInputBoundary open(InputTurnBoundaryFactory factory, String system, String producer,
            String session, String message, Context observationContext) {
        return open(factory, system, producer, session, message, observationContext, null, false);
    }

    /** The caller supplies the actual input root before execution; never derives a link from wire metadata. */
    static WorkflowInputBoundary open(InputTurnBoundaryFactory factory, String system, String producer,
            String session, String message, Context observationContext, io.opentelemetry.api.trace.Span inputRoot) {
        return open(factory, system, producer, session, message, observationContext, inputRoot, false);
    }

    static WorkflowInputBoundary open(InputTurnBoundaryFactory factory, String system, String producer,
            String session, String message, Context observationContext, io.opentelemetry.api.trace.Span inputRoot,
            boolean businessResultCaptureEnabled) {
        return open(factory, system, producer, session, message, observationContext, inputRoot,
                businessResultCaptureEnabled, false);
    }

    static WorkflowInputBoundary open(InputTurnBoundaryFactory factory, String system, String producer,
            String session, String message, Context observationContext, io.opentelemetry.api.trace.Span inputRoot,
            boolean businessResultCaptureEnabled, boolean recommendationResultEnabled) {
        var serve = new ServeRequest();
        serve.setConversationId(session);
        serve.setMessages(List.of(Map.of("role", "user", "content", message)));
        serve.setObservationContext(inputRoot == null ? observationContext : OwnedSpanContexts.alias(inputRoot));
        var boundary = factory.open(serve);
        serve.setInputTurnContext(boundary);
        String turn = InputTurnBoundaryFactory.currentTurnId(serve);
        WorkflowBusinessResultCapture capture = captureForTurn(businessResultCaptureEnabled, recommendationResultEnabled, turn);
        if (capture != null) serve.setBusinessResultCapture(capture.sdkCapture());
        return new WorkflowInputBoundary(serve, boundary, new WorkflowRequestContext(system, producer, session, turn,
                observationContext, null, capture));
    }

    WorkflowRequestContext request() { return request; }
    ServeRequest serveRequest() { return serveRequest; }

    /** Explicit owned path; source rejection happens before a host can receive a request. */
    static WorkflowInputBoundary openOwned(InputTurnBoundaryFactory factory, String system, String producer,
            String session, String message, Context observationContext) {
        return openOwned(factory, system, producer, session, message, observationContext, null, false);
    }

    static WorkflowInputBoundary openOwned(InputTurnBoundaryFactory factory, String system, String producer,
            String session, String message, Context observationContext, io.opentelemetry.api.trace.Span inputRoot) {
        return openOwned(factory, system, producer, session, message, observationContext, inputRoot, false);
    }

    static WorkflowInputBoundary openOwned(InputTurnBoundaryFactory factory, String system, String producer,
            String session, String message, Context observationContext, io.opentelemetry.api.trace.Span inputRoot,
            boolean businessResultCaptureEnabled) {
        return openOwned(factory, system, producer, session, message, observationContext, inputRoot,
                businessResultCaptureEnabled, false);
    }

    static WorkflowInputBoundary openOwned(InputTurnBoundaryFactory factory, String system, String producer,
            String session, String message, Context observationContext, io.opentelemetry.api.trace.Span inputRoot,
            boolean businessResultCaptureEnabled, boolean recommendationResultEnabled) {
        var serve = new ServeRequest();
        serve.setConversationId(session);
        serve.setMessages(List.of(Map.of("role", "user", "content", message)));
        serve.setObservationContext(inputRoot == null ? observationContext : OwnedSpanContexts.alias(inputRoot));
        var boundary = factory.openOwned(serve);
        serve.setInputTurnContext(boundary);
        var execution = factory.requireExecutionOf(boundary, serve);
        String turn = InputTurnBoundaryFactory.currentTurnId(serve);
        WorkflowBusinessResultCapture capture = captureForTurn(businessResultCaptureEnabled, recommendationResultEnabled, turn);
        if (capture != null) serve.setBusinessResultCapture(capture.sdkCapture());
        return new WorkflowInputBoundary(serve, boundary,
                new WorkflowRequestContext(system, producer, session, turn, observationContext, execution, capture));
    }

    private static WorkflowBusinessResultCapture captureForTurn(boolean enabled, boolean recommendationResultEnabled,
            String turnId) {
        return enabled ? WorkflowBusinessResultCapture.create(turnId, recommendationResultEnabled) : null;
    }

    static ServeRootResult completed(String sessionId, String visibleSummary) {
        return new ServeRootResult(ServeRootState.COMPLETED,
                new QueryResponse(Map.of("role", "assistant", "content", visibleSummary), sessionId), null);
    }

    static ServeRootResult failed(String sessionId) {
        return new ServeRootResult(ServeRootState.FAILED,
                new QueryResponse(Map.of("role", "assistant", "content", "只读工作流未完成"), sessionId), null);
    }

    /** 非证据路径的结算入口（保持 P161 冻结复用的既有语义）。 */
    void complete(String visibleSummary) {
        boundary.finish(completed(request.sessionId(), visibleSummary));
    }

    /**
     * 持久结算并返回真实回执；只有拿到回执才能记“已消费原裁定”。
     * 持久化失败以异常上抛，由调用方区分裁定失败与持久化/传输失败。
     */
    ServeInputSettlementReceipt settleDurably(ServeRootResult result) {
        return boundary.finishDurably(result);
    }
}
