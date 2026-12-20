package com.mobileagent.app.data;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 流式传输单元 — L0/L1/GES之间的唯一数据载体
 *
 * 两类chunk:
 * - 中间态: CHUNK — 流式文本增量，前端追加显示
 * - 终结态: COMPLETE/INTERRUPTED/DISAMBIGUATION/ERROR/REROUTE
 *   一个Flux<StreamChunk>有且仅有1个终结chunk（最后一个元素）
 *
 * messages写入（由BankController.AssistantAccumulator统一处理）:
 * - 流式Graph: 终结chunk不带content，完整文本从累积的CHUNK拼接
 * - 非流式Graph: 终结chunk带content，直接使用
 */
@com.fasterxml.jackson.annotation.JsonIgnoreProperties(value = {"terminal", "streamingComplete"}, allowGetters = true)
@Data
@lombok.NoArgsConstructor
@lombok.AllArgsConstructor
@Builder(toBuilder = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StreamChunk {

    private ChunkType type;
    private String intent;

    /**
     * 统一文本字段
     * - CHUNK时: 增量文本（如 "根据"、"产品信息"、"分析..."）
     * - COMPLETE时（非流式Graph）: 完整文本（如 "转账成功！已向..."）
     * - COMPLETE时（流式Graph）: null（前端已通过CHUNK获得全部文本）
     *
     * 前端统一读 content，按 type 判断是追加(CHUNK)还是显示/结束(COMPLETE)
     */
    private String content;

    /** 提问 (INTERRUPTED/DISAMBIGUATION时) */
    private String question;

    /** 错误信息 (ERROR时) */
    private String errorMessage;

    /** Terminal business outcome used by BUS-002/003; not an internal router mode. */
    private String outcome;

    /** Controlled user-visible fallback/error reason used by QLT-027. */
    private String outcomeReason;

    /** Domain-owned business result used by the card-origin conversion funnel. */
    private String businessType;
    private String businessResultCode;
    private Map<String, Object> knowledgeEvidence;
    public Map<String, Object> getKnowledgeEvidence() {
        return type == ChunkType.COMPLETE ? com.mobilebank.contract.KnowledgeEvidence.project(knowledgeEvidence) : null;
    }
    public StreamChunk withKnowledgeEvidence(Map<?, ?> value) {
        return type == ChunkType.COMPLETE ? toBuilder().knowledgeEvidence(com.mobilebank.contract.KnowledgeEvidence.project(value)).build() : this;
    }

    /** 候选意图 (DISAMBIGUATION时) */
    private List<String> candidateIntents;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<Map<String, Object>> cards;


    /** REROUTE信息 — 仅L1→L0内部信号，不暴露给前端 */
    @JsonIgnore
    private String rerouteIntent;
    @JsonIgnore
    private String rerouteHint;

    /** D16: 结构化业务摘要 — 供 Memory 写入 agent_summary，不暴露给前端 */
    @JsonIgnore
    private String summary;

    @com.fasterxml.jackson.annotation.JsonProperty("session_id")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String serverSessionId;
    @com.fasterxml.jackson.annotation.JsonProperty("turn_id")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String serverTurnId;
    @com.fasterxml.jackson.annotation.JsonProperty("trace_id")
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    private String serverTraceId;

    @com.fasterxml.jackson.annotation.JsonProperty("client_timing_binding")
    private String clientTimingBinding;

    public StreamChunk withWireIdentity(String session, String turn, String trace) {
        return toBuilder().serverSessionId(session).serverTurnId(turn).serverTraceId(trace).build();
    }
    public StreamChunk withBankTurnIdentity(com.mobileagent.app.observability.BankTurnIdentity identity) {
        boolean visible = type != null && type != ChunkType.THINK && type != ChunkType.REROUTE;
        if (!visible || identity == null || !identity.hasAcceptedKeys()) return withWireIdentity(null, null, null);
        return withWireIdentity(identity.sessionId(), identity.turnId(), identity.wireTraceId());
    }

    // ==================== 工厂方法 ====================

    /** 流式文本增量 — content承载增量文本 */
    public static StreamChunk chunk(String intent, String text) {
        return StreamChunk.builder().type(ChunkType.CHUNK).intent(intent).content(text).build();
    }

    /** 流式思考增量 — PlannerAgent的LLM输出增量，ephemeral，不写入Memory */
    public static StreamChunk think(String intent, String text) {
        return StreamChunk.builder().type(ChunkType.THINK).intent(intent).content(text).build();
    }

    /** 非流式完成 — content承载完整文本，summary承载结构化业务摘要 */
    public static StreamChunk complete(String intent, String content) {
        return StreamChunk.builder().type(ChunkType.COMPLETE).intent(intent).content(content).build();
    }

    /** 非流式完成 — 含 summary (D16) */
    public static StreamChunk complete(String intent, String content, String summary) {
        return StreamChunk.builder().type(ChunkType.COMPLETE).intent(intent).content(content).summary(summary).build();
    }

    /** 流式完成 — 只是结束信号，不带content */
    public static StreamChunk streamingDone(String intent) {
        return StreamChunk.builder().type(ChunkType.COMPLETE).intent(intent).build();
    }

    /** 流式完成 — 结束信号 + 结构化业务摘要 (D16)，不带content */
    public static StreamChunk streamingDone(String intent, String summary) {
        return StreamChunk.builder().type(ChunkType.COMPLETE).intent(intent).summary(summary).build();
    }

    /** 思考结束信号 — terminal=true 的 THINK 块，content 为空，前端据此区分思考阶段结束 */
    public static StreamChunk thinkingDone(String intent) {
        return StreamChunk.builder().type(ChunkType.THINK).intent(intent).content("").build();
    }

    /** 中断 */
    public static StreamChunk interrupted(String intent, String question) {
        return StreamChunk.builder().type(ChunkType.INTERRUPTED).intent(intent).question(question).build();
    }

    /** 消歧 */
    public static StreamChunk disambiguation(String question, List<String> candidates) {
        return StreamChunk.builder().type(ChunkType.DISAMBIGUATION).question(question).candidateIntents(candidates).build();
    }

    /** 错误 */
    public static StreamChunk error(String errorMessage) {
        return StreamChunk.builder().type(ChunkType.ERROR).errorMessage(errorMessage).build();
    }

    public StreamChunk withOutcome(String value) {
        return toBuilder().outcome(value).build();
    }

    public StreamChunk withOutcome(String value, String reason) {
        return toBuilder().outcome(value).outcomeReason(reason).build();
    }

    public StreamChunk withBusinessResult(String type, String resultCode) {
        return toBuilder().businessType(type).businessResultCode(resultCode).build();
    }

    /** 重新路由 */
    public static StreamChunk reroute(String rerouteIntent, String rerouteHint) {
        return StreamChunk.builder().type(ChunkType.REROUTE).rerouteIntent(rerouteIntent).rerouteHint(rerouteHint).build();
    }

    // ==================== 工具方法 ====================

    /** 是否为终结chunk — CHUNK 中间态；THINK 有内容时中间态，无内容时为终结信号（thinkingDone） */
    public boolean isTerminal() {
        if (type == ChunkType.CHUNK) return false;
        if (type == ChunkType.THINK) return content == null || content.isEmpty();
        return true;
    }

    /** 是否为流式Graph的COMPLETE（不带content） */
    public boolean isStreamingComplete() {
        return type == ChunkType.COMPLETE && content == null;
    }

    /** 提取回复内容 — 供messages写入（只用终结chunk），不序列化给前端 */
    @JsonIgnore
    public String getReplyContent() {
        return switch (type) {
            case COMPLETE -> content;       // 非流式时有值，流式时为null
            case INTERRUPTED, DISAMBIGUATION -> question;
            case ERROR -> errorMessage;
            case CHUNK, THINK, REROUTE -> null;
        };
    }

    /** 转换为WorkflowOutput — 仅用于Accept: application/json场景 */
    public WorkflowOutput toWorkflowOutput() {
        WorkflowOutput converted = switch (type) {
            case COMPLETE -> WorkflowOutput.completed(
                    intent, content, summary, businessType, businessResultCode).withCards(cards).withKnowledgeEvidence(getKnowledgeEvidence());
            case INTERRUPTED -> WorkflowOutput.interrupted(intent, question);
            case DISAMBIGUATION -> WorkflowOutput.disambiguation(question, candidateIntents);
            case ERROR -> WorkflowOutput.error(errorMessage, outcomeReason);
            case REROUTE -> WorkflowOutput.reroute(rerouteIntent, rerouteHint);
            case CHUNK -> WorkflowOutput.completed(intent, content);
            case THINK -> WorkflowOutput.completed(intent, content);
        };
        return converted.withWireIdentity(serverSessionId, serverTurnId, serverTraceId);
    }

    /** 从WorkflowOutput转换 — 非流式路径GES内部使用 */
    public static StreamChunk fromWorkflowOutput(WorkflowOutput output) {
        StreamChunk converted = switch (output.getStatus()) {
            case COMPLETED -> complete(output.getIntent(), output.getContent(), output.getSummary())
                    .withBusinessResult(output.getBusinessType(), output.getBusinessResultCode())
                    .toBuilder().cards(output.getCards()).build().withKnowledgeEvidence(output.getKnowledgeEvidence());
            case INTERRUPTED -> interrupted(output.getIntent(), output.getQuestion());
            case DISAMBIGUATION -> disambiguation(output.getQuestion(), output.getCandidateIntents());
            case ERROR -> error(output.getErrorMessage()).withOutcome("error", output.getErrorCode());
            case REROUTE -> reroute(output.getRerouteIntent(), output.getRerouteHint());
        };
        return converted.withWireIdentity(output.getServerSessionId(), output.getServerTurnId(), output.getServerTraceId());
    }
}
