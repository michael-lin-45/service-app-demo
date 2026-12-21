package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.i18n.Messages;
import com.mobileagent.app.memory.SubGraphCheckpointSaverConfig;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.observability.AgentSpanContext;
import com.mobileagent.app.observability.trace.GraphDefinitionRegistry;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.banking.BankingPort;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.alibaba.cloud.ai.graph.GraphLifecycleListener.EXECUTION_ID_KEY;
import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeActionWithConfig.edge_async;
import static com.mobileagent.app.execution.CancellableNode.node_async;

/**
 * 转账Graph配置 - 构建TransferGraph的StateGraph并编译
 *
 * 节点流程:
 * START → extractParams → paramRouter → askReceiver/askAmount (interruptBefore)
 *                                         ↘ askConfirm (interruptBefore) → executeTransfer → END
 *                                         ↘ cancelExecution → END (_cancelSignal)
 * askReceiver/askAmount → paramRouter (循环)
 */
@Slf4j
@Configuration
public class TransferGraphConfig extends AbstractGraphConfig {

    private static final String CONFIRMED = "transfer.confirmed";
    private static final String CONFIRMATION_ENTRY = TransferGraphConfig.class.getName() + ".confirmationEntry";
    private static final String CONFIRMED_ROUTE = TransferGraphConfig.class.getName() + ".confirmedRoute";

    private final BankingPort mockBankingService;
    private final SubGraphRegistry subGraphRegistry;

    public TransferGraphConfig(@Qualifier("paramExtractChatModel") ChatModel chatModel,
                                 SubGraphCheckpointSaverConfig.SubGraphCheckpointSaverFactory subGraphCheckpointSaverFactory,
                                 BankingPort mockBankingService,
                                 ObjectMapper objectMapper,
                                 SubGraphRegistry subGraphRegistry,
                                 MemorySessionStateStoreAdapter adapter) {
        super(chatModel, objectMapper, subGraphCheckpointSaverFactory, adapter);
        this.mockBankingService = mockBankingService;
        this.subGraphRegistry = subGraphRegistry;
    }

    @Override
    protected String getGraphName() {
        return "TransferGraph";
    }

    @Override
    protected String getCancelDetectionContext() {
        return "正在向用户询问转账信息(收款人/金额)";
    }

    @Override
    protected List<String> getCancelKeywords() {
        List<String> keywords = new ArrayList<>(super.getCancelKeywords());
        keywords.addAll(List.of("不转了", "别转了", "取消转账", "不想转了", "不用转了"));
        return keywords;
    }

    @Override
    protected void registerCustomKeys(Map<String, KeyStrategy> strategies) {
        strategies.put("transfer.receiver", new ReplaceStrategy());
        strategies.put("transfer.amount", new ReplaceStrategy());
        strategies.put("transfer.purpose", new ReplaceStrategy());
        strategies.put(CONFIRMED, new ReplaceStrategy());
    }

    @Bean("transferGraph")
    public CompiledGraph transferGraph() throws GraphStateException {
        Map<String, String> paramEdges = new HashMap<>(Map.of(
                "ASK_RECEIVER", "askReceiver",
                "ASK_AMOUNT", "askAmount",
                "ALL_GOOD", "askConfirm"
        ));
        addCancelEdge(paramEdges);

        var askConfirmation = askNode("askConfirm", this::askConfirmLogic);
        StateGraph graph = new StateGraph(createKeyStrategyFactory())
                .addNode("extractParams", node_async(this::extractParamsNode))
                .addNode("paramRouter", node_async(this::paramRouterNode))
                .addNode("askReceiver", askNode("askReceiver", this::askReceiverLogic))
                .addNode("askAmount", askNode("askAmount", this::askAmountLogic))
                .addNode("askConfirm", (state, config) -> {
                    rememberConfirmationEntry(state, config);
                    return askConfirmation.apply(state, config);
                })
                .addNode("executeTransfer", (state, config) ->
                        node_async(current -> executeTransferNode(current, config)).apply(state, config))
                .addEdge(START, "extractParams")
                .addEdge("extractParams", "paramRouter")
                .addConditionalEdges("paramRouter", createCancelAwareRouter(), paramEdges)
                .addConditionalEdges("askConfirm", edge_async(this::selectConfirmationRoute),
                        Map.of("CANCEL", "cancelExecution", "CONFIRM", "executeTransfer", "REVIEW", "paramRouter"))
                .addEdge("executeTransfer", END);

        addCancelNode(graph);

        // ask节点条件路由
        addAskConditionalEdges(graph, "askReceiver");
        addAskConditionalEdges(graph, "askAmount");

        GraphDefinitionRegistry.register(getGraphName(), graph); // 0906 P1-1：图定义快照（B-3 解法）

        CompiledGraph compiled = graph.compile(createInterruptCompileConfig());
        subGraphRegistry.bindGraph("TRANSFER", compiled);

        log.info("[TransferGraph] Compiled successfully with interruptBefore + ask→END + cancel routing");
        return compiled;
    }

    // ==================== 节点实现 ====================

    private Map<String, Object> extractParamsNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareExtractParams(state);
        if (cancelResult != null) return cancelResult;

        String userInput = getLatestInput(state);
        log.info("[TransferGraph.extractParams] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        result.put(CONFIRMED, false);
        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            mergeExtractedWithoutOverwrite(result, extracted, state);
            log.info("[TransferGraph.extractParams] extracted: {}", extracted);
        } catch (Exception e) {
            log.error("[TransferGraph.extractParams] LLM extraction failed", e);
        }
        return result;
    }

    private String turnLocale(OverAllState state) {
        String locale = getStringValue(state, "turn.locale");
        return locale == null || locale.isBlank() ? "zh-CN" : locale;
    }

    private Map<String, Object> paramRouterNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareParamRouter(state);
        if (cancelResult != null) return cancelResult;

        String receiver = getStringValue(state, "transfer.receiver");
        BigDecimal amount = transferAmount(state);

        Map<String, Object> result = new HashMap<>();
        if (receiver == null || receiver.isEmpty()) {
            result.put("_question", Messages.get("transfer.askReceiver", turnLocale(state)));
            result.put("_paramName", "ASK_RECEIVER");
            log.info("[TransferGraph.paramRouter] Missing receiver → ASK_RECEIVER");
        } else if (amount == null || amount.signum() <= 0) {
            result.put("_question", Messages.get("transfer.askAmount", turnLocale(state)));
            result.put("_paramName", "ASK_AMOUNT");
            log.info("[TransferGraph.paramRouter] Missing amount → ASK_AMOUNT");
        } else {
            result.put("_question", Messages.get("transfer.askConfirm", turnLocale(state), receiver, amount.toPlainString()));
            result.put("_paramName", "ALL_GOOD");
            log.info("[TransferGraph.paramRouter] All params present → askConfirm");
        }
        return result;
    }

    private Map<String, Object> askReceiverLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        log.info("[TransferGraph.askReceiver] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        if (userInput == null || userInput.isEmpty()) {
            log.info("[TransferGraph.askReceiver] No user input, will route to END");
            return result;
        }

        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            if (extracted == null) extracted = Map.of();
            String receiver = (String) extracted.get("transfer.receiver");
            if (receiver != null && !receiver.isBlank()) {
                result.put("transfer.receiver", receiver);
                log.info("[TransferGraph.askReceiver] Extracted receiver={}", receiver);
            }
            Object amount = extracted.get("transfer.amount");
            if (amount != null) {
                result.put("transfer.amount", amount);
                log.info("[TransferGraph.askReceiver] Also extracted amount={}", amount);
            }
            String purpose = (String) extracted.get("transfer.purpose");
            if (purpose != null && !purpose.isEmpty()) {
                result.put("transfer.purpose", purpose);
                log.info("[TransferGraph.askReceiver] Also extracted purpose={}", purpose);
            }
        } catch (Exception e) {
            log.error("[TransferGraph.askReceiver] Extraction failed", e);
        }

        // A direct answer to this question is already semantically a receiver.
        // Keep the model as the primary extractor, but do not lose short names
        // such as "小白" when it returns null or throws.
        if (!result.containsKey("transfer.receiver")) {
            String fallbackReceiver = TransferReceiverParser.fromDirectAnswer(userInput);
            if (fallbackReceiver != null) {
                result.put("transfer.receiver", fallbackReceiver);
                log.info("[TransferGraph.askReceiver] Deterministic receiver fallback={}", fallbackReceiver);
            }
        }
        result.put("_latestUserInput", "");
        return result;
    }

    private Map<String, Object> askAmountLogic(OverAllState state) {
        String userInput = getLatestInput(state);
        log.info("[TransferGraph.askAmount] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        if (userInput == null || userInput.isEmpty()) {
            log.info("[TransferGraph.askAmount] No user input, will route to END");
            return result;
        }

        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            Object amount = extracted.get("transfer.amount");
            if (amount != null) {
                result.put("transfer.amount", amount);
                log.info("[TransferGraph.askAmount] Extracted amount={}", amount);
            } else {
                BigDecimal directAmount = parseDirectAmount(userInput);
                if (directAmount != null) {
                    result.put("transfer.amount", directAmount);
                    log.info("[TransferGraph.askAmount] Direct parsed amount={}", directAmount);
                }
            }
            String receiver = (String) extracted.get("transfer.receiver");
            if (receiver != null && !receiver.isEmpty()) {
                result.put("transfer.receiver", receiver);
                log.info("[TransferGraph.askAmount] Also extracted receiver={}", receiver);
            }
            String purpose = (String) extracted.get("transfer.purpose");
            if (purpose != null && !purpose.isEmpty()) {
                result.put("transfer.purpose", purpose);
                log.info("[TransferGraph.askAmount] Also extracted purpose={}", purpose);
            }
        } catch (Exception e) {
            log.error("[TransferGraph.askAmount] Extraction failed", e);
            BigDecimal directAmount = parseDirectAmount(userInput);
            if (directAmount != null) {
                result.put("transfer.amount", directAmount);
            }
        }
        result.put("_latestUserInput", "");
        return result;
    }

    private Map<String, Object> askConfirmLogic(OverAllState state) {
        String input = getLatestInput(state);
        String answer = input == null ? "" : input.strip().toLowerCase(Locale.ROOT);
        return switch (answer) {
            case "确认", "确认转账", "confirm", "confirm transfer" -> Map.of(CONFIRMED, true);
            case "取消", "取消转账", "cancel", "cancel transfer" -> Map.of(CONFIRMED, false, "_cancelSignal", true);
            default -> Map.of(CONFIRMED, false);
        };
    }

    private String selectConfirmationRoute(OverAllState state, RunnableConfig config) {
        String route;
        if (isCancelled(state)) {
            route = "CANCEL";
        } else {
            route = Boolean.TRUE.equals(state.value(CONFIRMED).orElse(false)) ? "CONFIRM" : "REVIEW";
        }
        observeGraphRuntime(state, "route_selected", "askConfirm", route);
        Object entry = config.context().remove(CONFIRMATION_ENTRY);
        if ("CONFIRM".equals(route) && entry instanceof RecordedNode source
                && source.runId().equals(runId(state))) {
            config.context().put(CONFIRMED_ROUTE, source);
        }
        return route;
    }

    private void rememberConfirmationEntry(OverAllState state, RunnableConfig config) {
        // RunnableConfig.context belongs to the runtime, away from business state and checkpoints.
        config.context().remove(CONFIRMATION_ENTRY);
        config.context().remove(CONFIRMED_ROUTE);
        var source = recordedNode(state, "askConfirm");
        if (source != null) {
            config.context().put(CONFIRMATION_ENTRY, source);
        }
    }

    private void observeConfirmationEdge(OverAllState state, RunnableConfig config) {
        Object confirmed = config.context().remove(CONFIRMED_ROUTE);
        var target = recordedNode(state, "executeTransfer");
        if (!(confirmed instanceof RecordedNode source) || target == null
                || !source.runId().equals(target.runId())
                || !source.span().getTraceId().equals(target.span().getTraceId())
                || source.span().getSpanId().equals(target.span().getSpanId())) {
            return;
        }
        log.atDebug()
                .setMessage("TransferGraph confirmation edge observed")
                .addKeyValue("graph.id", getGraphName())
                .addKeyValue("graph.run.id", source.runId())
                .addKeyValue("trace.id", source.span().getTraceId())
                .addKeyValue("from.node.id", "askConfirm")
                .addKeyValue("from.span.id", source.span().getSpanId())
                .addKeyValue("to.node.id", "executeTransfer")
                .addKeyValue("to.span.id", target.span().getSpanId())
                .log();
    }

    private RecordedNode recordedNode(OverAllState state, String nodeId) {
        var context = AgentSpanContext.get();
        if (!log.isDebugEnabled() || context == null || !"L2".equals(context.getAgentLayer())
                || !nodeId.equals(context.getAgentName())) {
            return null;
        }
        // The installed graph listener makes the current node span active before its action.
        var span = Span.current();
        String runId = runId(state);
        return runId != null && span.isRecording() && span.getSpanContext().isValid()
                ? new RecordedNode(runId, span.getSpanContext()) : null;
    }

    private record RecordedNode(String runId, SpanContext span) {
    }

    private static String runId(OverAllState state) {
        Object value = state.value(EXECUTION_ID_KEY).orElse(null);
        return value instanceof String runId && !runId.isBlank() ? runId : null;
    }

    private void observeGraphRuntime(OverAllState state, String stage, String nodeId, String route) {
        // The SDK stamps each invocation, including a resume, with its own execution ID.
        // A conditional choice and an action entry are separate observations.
        String runId = runId(state);
        if (runId == null) {
            return;
        }
        var event = log.atDebug()
                .setMessage("TransferGraph runtime observation")
                .addKeyValue("graph.id", getGraphName())
                .addKeyValue("graph.run.id", runId)
                .addKeyValue("stage", stage)
                .addKeyValue("graph.node.id", nodeId);
        if (route != null) {
            event.addKeyValue("route", route);
        }
        event.log();
    }

    private BigDecimal transferAmount(OverAllState state) {
        Object raw = state.value("transfer.amount").orElse(null);
        if (raw == null) return null;
        try {
            return raw instanceof BigDecimal decimal ? decimal : new BigDecimal(raw.toString());
        } catch (NumberFormatException invalid) {
            return null;
        }
    }

    private Map<String, Object> executeTransferNode(OverAllState state, RunnableConfig config) {
        String receiver = getStringValue(state, "transfer.receiver");
        BigDecimal amount = transferAmount(state);
        if (!Boolean.TRUE.equals(state.value(CONFIRMED).orElse(false)) || isCancelled(state)
                || receiver == null || receiver.isBlank() || amount == null || amount.signum() <= 0) {
            throw new IllegalStateException("Transfer execution requires an explicit confirmation and valid details");
        }
        observeGraphRuntime(state, "execute_entered", "executeTransfer", null);
        observeConfirmationEdge(state, config);
        String purpose = getStringValue(state, "transfer.purpose");

        log.info("[TransferGraph.executeTransfer] receiver={}, amount={}, purpose={}", receiver, amount, purpose);

        var request = TurnContext.current();
        var capture = request != null && request.turnId().equals(getStringValue(state, "turn.id"))
                ? request.transferReceipt() : null;
        MockBankingService.TransferResult transferResult = capture == null
                ? mockBankingService.executeTransfer(receiver, amount, purpose)
                : capture.observe(() -> mockBankingService.executeTransfer(receiver, amount, purpose));
        String locale = turnLocale(state);
        String message = Messages.get("transfer.success", locale, receiver, amount.toPlainString());
        if (purpose != null && !purpose.isBlank()) message += "\n" + Messages.get("transfer.purpose", locale, purpose);
        message += "\n" + Messages.get("transfer.txn", locale, transferResult.txnId());

        Map<String, Object> result = new HashMap<>();
        result.put(CONFIRMED, false);
        result.put("_question", null);
        result.put("_outputContent", message);
        result.put("_outputType", "CONFIRMATION");
        result.put("_isFinal", true);
        result.put("_summaryContent", transferResult.summary());
        if (transferResult.success()) {
            result.put("_businessType", "TRANSFER");
            result.put("_businessResultCode", "SUCCESS");
        }
        return result;
    }

    // ==================== SubAgent数据快照 ====================

    @Override
    protected Map<String, Object> extractSubAgentDataSnapshot(OverAllState state) {
        Map<String, Object> data = new HashMap<>();
        String receiver = getStringValue(state, "transfer.receiver");
        if (receiver != null && !receiver.isEmpty()) data.put("receiver", receiver);
        Object amount = state.value("transfer.amount").orElse(null);
        if (amount != null) data.put("amount", amount.toString());
        String purpose = getStringValue(state, "transfer.purpose");
        if (purpose != null && !purpose.isEmpty()) data.put("purpose", purpose);
        return data;
    }

    // ==================== Transfer特有方法 ====================

    @Override
    protected String buildExtractPrompt(String userInput) {
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(com.mobileagent.app.i18n.TurnContext.locale()))
            return com.mobileagent.app.i18n.PromptTemplateResolver.resolve("extract-transfer", "en-US")
                    .replace("{user_input}", userInput == null ? "" : userInput);
        return """
            你是一个银行转账参数提取器。从用户输入中提取转账相关参数。
            
            用户输入: %s
            
            提取规则:
            - receiver: 收款方(资金去向)，可以是个人(如"张三")、理财产品(如"朝朝盈")、基金(如"沪深300ETF")、机构等任何资金接收方
            - amount: 转账金额(数字),如500、1000.50
            - purpose: 转账用途/备注(可选),如"房租"、"还款"
            - 注意区分: receiver是"转给谁"(资金去向), purpose是"为什么转"(用途备注)
            - 只提取用户明确提到的参数,不猜测
            
            严格输出JSON:
            {
              "receiver": "收款方或null",
              "amount": 金额数字或null,
              "purpose": "用途或null"
            }
            """.formatted(userInput);
    }

    @Override
    protected Map<String, Object> parseExtractResult(String content) {
        Map<String, Object> result = new HashMap<>();
        try {
            String json = extractJson(content);
            var node = objectMapper.readTree(json);
            String receiver = node.has("receiver") && !node.get("receiver").isNull() ? node.get("receiver").asText() : null;
            BigDecimal amount = null;
            if (node.has("amount") && !node.get("amount").isNull()) {
                String amountStr = node.get("amount").asText();
                amount = parseDirectAmount(amountStr);
            }
            String purpose = node.has("purpose") && !node.get("purpose").isNull() ? node.get("purpose").asText() : null;

            result.put("transfer.receiver", receiver);
            result.put("transfer.amount", amount);
            result.put("transfer.purpose", purpose);
        } catch (Exception e) {
            log.warn("[TransferGraph] Failed to parse extract result: {}", content, e);
        }
        return result;
    }

    private BigDecimal parseDirectAmount(String input) {
        if (input == null) return null;
        try {
            String cleaned = input.replaceAll("[元块]", "").trim();
            if (cleaned.endsWith("万")) {
                cleaned = cleaned.substring(0, cleaned.length() - 1);
                return new BigDecimal(cleaned).multiply(new BigDecimal("10000"));
            }
            return new BigDecimal(cleaned);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
