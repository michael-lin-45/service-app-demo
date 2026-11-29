package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.memory.SubGraphCheckpointSaverConfig;
import com.mobileagent.app.observability.trace.GraphDefinitionRegistry;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.banking.BankingPort;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.Map;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.mobileagent.app.execution.CancellableNode.node_async;

/**
 * 账户余额查询Graph配置
 *
 * 简单流程，无需 interrupt:
 * START → executeBalanceQuery → END
 *
 * 无需 askNode — 余额查询不需要追问用户
 */
@Slf4j
@Configuration
public class AccountBalanceGraphConfig extends AbstractGraphConfig {

    private final BankingPort mockBankingService;
    private final SubGraphRegistry subGraphRegistry;

    public AccountBalanceGraphConfig(@Qualifier("paramExtractChatModel") ChatModel chatModel,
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
        return "AccountBalanceGraph";
    }

    @Override
    protected String getCancelDetectionContext() {
        return "正在查询账户余额";
    }

    @Override
    protected void registerCustomKeys(Map<String, KeyStrategy> strategies) {
        strategies.put("__readonlyCards", new ReplaceStrategy());
    }

    @Bean("accountBalanceGraph")
    public CompiledGraph accountBalanceGraph() throws GraphStateException {
        StateGraph graph = new StateGraph(createKeyStrategyFactory())
                .addNode("executeBalanceQuery", node_async(this::executeBalanceQueryNode))
                .addEdge(START, "executeBalanceQuery")
                .addEdge("executeBalanceQuery", END);

        GraphDefinitionRegistry.register(getGraphName(), graph); // 0906 P1-1：图定义快照（B-3 解法）

        CompiledGraph compiled = graph.compile(createCompileConfig());
        subGraphRegistry.bindGraph("BILL_ACCOUNT_QUERY", compiled);
        log.info("[AccountBalanceGraph] Compiled successfully (simple flow, no interrupt)");
        return compiled;
    }

    // ==================== 节点实现 ====================

    private Map<String, Object> executeBalanceQueryNode(OverAllState state) {
        log.info("[AccountBalanceGraph.executeBalanceQuery] Querying account balance");
        MockBankingService.AccountBalanceResult result = mockBankingService.accountBalanceQuery(
                com.mobileagent.app.i18n.TurnContext.locale());
        Map<String, Object> output = new HashMap<>();
        output.put("_outputContent", result.message());
        output.put("_outputType", "TEXT");
        output.put("_isFinal", true);
        output.put("_summaryContent", result.summary());
        output.put("__readonlyCards", result.cards());
        return output;
    }

    // ==================== AbstractGraphConfig必需方法 (本Graph不使用) ====================

    @Override
    protected String buildExtractPrompt(String userInput) {
        return "";
    }

    @Override
    protected Map<String, Object> parseExtractResult(String content) {
        return Map.of();
    }
}
