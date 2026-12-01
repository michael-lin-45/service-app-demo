package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.mobileagent.app.execution.AgentCancellationInterceptors;
import com.mobileagent.app.i18n.DisplayPhrases;
import com.mobileagent.app.fixture.P10FixtureDataset;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.memory.SubGraphCheckpointSaverConfig;
import com.mobileagent.app.observability.trace.GraphDefinitionRegistry;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.banking.BankingPort;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import com.mobileagent.app.observability.SpringToolExecutionMetrics;
import com.mobileagent.app.skill.SkillParamDef;
import com.mobileagent.app.skill.SkillParamParser;
import com.mobileagent.app.util.ChatPromptComposer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.mobileagent.app.execution.CancellableNode.node_async;

/**
 * 理财推荐Graph配置 - 使用 ReactAgent 作为执行节点，提供个性化理财推荐
 *
 * <p>参数提取由 SKILL.md frontmatter 的 parameters 段驱动，
 * 通过 {@link SkillParamParser} 解析为 {@link SkillParamDef} 列表，
 * 再由 {@link AbstractGraphConfig} 的通用方法自动生成 extractPrompt / parseResult / paramRouter / askNode 逻辑。
 *
 * <p><b>加新参数只需改 SKILL.md，不需要改 Java 代码。</b>
 *
 * <h3>节点流程</h3>
 * <pre>
 * START → extractParams → paramRouter → askXxx (interruptBefore, 按需动态生成)
 *                                       ↘ prepareRecommendInput → recommendAgent (ReactAgent) → formatOutput → END
 *                                       ↘ cancelExecution → END
 * askXxx → paramRouter (循环)
 * </pre>
 */
@Slf4j
@Configuration
public class WealthRecommendGraphConfig extends AbstractGraphConfig {

    private static final String PARAM_PREFIX = "wealthRecommend";
    private static final String SKILL_PATH = "skills/wealth/domain/wealth-recommend/SKILL.md";

    private final BankingPort mockBankingService;
    private final SubGraphRegistry subGraphRegistry;
    private final ChatModel recommendChatModel;
    private final ChatClient recommendChatClient;

    @org.springframework.beans.factory.annotation.Value("${observability.trace.wealth-recommend-process-facts:false}")
    private boolean observeRecommendProcess;

    /** 从 SKILL.md 解析的参数定义 — 懒加载 */
    private volatile List<SkillParamDef> paramDefs;

    public WealthRecommendGraphConfig(@Qualifier("paramExtractChatModel") ChatModel chatModel,
                                       SubGraphCheckpointSaverConfig.SubGraphCheckpointSaverFactory subGraphCheckpointSaverFactory,
                                       BankingPort mockBankingService,
                                       @Qualifier("wealthRecommendChatModel") ChatModel recommendChatModel,
                                       @Qualifier("wealthRecommendChatClient") ChatClient recommendChatClient,
                                       ObjectMapper objectMapper,
                                       SubGraphRegistry subGraphRegistry,
                                       MemorySessionStateStoreAdapter adapter) {
        super(chatModel, objectMapper, subGraphCheckpointSaverFactory, adapter);
        this.mockBankingService = mockBankingService;
        this.recommendChatModel = recommendChatModel;
        this.recommendChatClient = recommendChatClient;
        this.subGraphRegistry = subGraphRegistry;
    }

    @Autowired
    private SpringToolExecutionMetrics toolMetrics;

    @Autowired(required = false)
    private P10FixtureDataset p10Fixture;

    /** 懒加载 SKILL.md 参数定义 */
    private List<SkillParamDef> getParamDefs() {
        if (paramDefs == null) {
            synchronized (this) {
                if (paramDefs == null) {
                    paramDefs = SkillParamParser.parse(java.nio.file.Path.of(SKILL_PATH));
                    if (paramDefs.isEmpty()) {
                        log.warn("[WealthRecommendGraph] No params parsed from SKILL.md!");
                    } else {
                        log.info("[WealthRecommendGraph] Loaded {} param defs from SKILL.md: {}",
                                paramDefs.size(), paramDefs.stream().map(SkillParamDef::getName).toList());
                    }
                }
            }
        }
        return paramDefs;
    }

    // ==================== 基类抽象方法实现 — 全部委托给 SkillParamDef 通用方法 ====================

    @Override
    protected String getGraphName() {
        return "WealthRecommendGraph";
    }

    @Override
    protected String getCancelDetectionContext() {
        return "正在向用户询问理财推荐的风险偏好";
    }

    @Override
    protected List<String> getCancelKeywords() {
        List<String> keywords = new ArrayList<>(super.getCancelKeywords());
        keywords.addAll(List.of("不想推荐了", "取消推荐", "不用推荐了"));
        return keywords;
    }

    /** 动态注册参数 state keys — 从 SKILL.md 参数定义自动生成 */
    @Override
    protected void registerCustomKeys(Map<String, KeyStrategy> strategies) {
        for (SkillParamDef param : getParamDefs()) {
            strategies.put(param.stateKey(PARAM_PREFIX), new ReplaceStrategy());
        }
        strategies.putAll(RecommendationSourceGuard.keys());
        strategies.put("__readonlyCards", new ReplaceStrategy());
        strategies.put("recommend_result", new ReplaceStrategy());  // ReactAgent outputKey
    }

    @Override
    protected String buildExtractPrompt(String userInput) {
        return buildExtractPromptFromParams(userInput, getParamDefs());
    }

    @Override
    protected Map<String, Object> parseExtractResult(String content) {
        return parseExtractResultFromParams(content, PARAM_PREFIX, getParamDefs());
    }

    // ==================== Graph 构建 ====================

    @Bean("wealthRecommendGraph")
    public CompiledGraph wealthRecommendGraph() throws GraphStateException {
        List<SkillParamDef> params = getParamDefs();

        // 参数路由边 — 从 SkillParamDef 自动生成
        Map<String, String> paramEdges = buildParamEdges(PARAM_PREFIX, params, "prepareRecommendInput");
        addCancelEdge(paramEdges);

        // 构建 ReactAgent — 加载静态 SKILL.md 作为 system prompt（英文轮用 SKILL.en.md）
        String skillContent = loadSkillContent();
        String englishSkillContent = loadEnglishSkillContent();
        String agentNodeName = "recommendAgent";
        ReactAgent recommendAgent = ReactAgent.builder()
                .name(agentNodeName)
                .model(recommendChatModel)
                .interceptors(AgentCancellationInterceptors.systemPrompt(skillContent, englishSkillContent),
                        AgentCancellationInterceptors.model(com.mobileagent.app.i18n.PromptRole.USER_VISIBLE),
                        RecommendationSourceGuard.instructions(), AgentCancellationInterceptors.tool())
                .hooks(new RecommendationSourceGuard.SourceHook(p10Fixture))
                .systemPrompt(skillContent)
                .tools(new RecommendationSourceGuard.QueryTool(mockBankingService, observeRecommendProcess, toolMetrics))
                .outputKey("recommend_result")
                .build();

        // 构建图
        StateGraph graph = new StateGraph(createKeyStrategyFactory())
                .addNode("extractParams", node_async(this::extractParamsNode))
                .addNode("paramRouter", node_async(this::paramRouterNode));

        // 为每个必填参数动态生成 askNode
        for (SkillParamDef param : params) {
            if (param.isRequired()) {
                graph.addNode(param.askNodeName(),
                        askNode(param.askNodeName(),
                                state -> fixtureAwareAnswer(state, param, params)));
                log.info("[WealthRecommendGraph] Registered askNode: {} → route: {}",
                        param.askNodeName(), param.routeName());
            }
        }

        if (p10Fixture != null) {
            paramEdges.put("FIXTURE_UNSUPPORTED", "fixtureUnsupported");
            graph.addNode("fixtureUnsupported", node_async(this::fixtureUnsupportedNode))
                    .addEdge("fixtureUnsupported", END);
        }

        graph.addNode("prepareRecommendInput", node_async(this::prepareRecommendInputNode))
             .addNode(agentNodeName, recommendAgent.asNode(true, false))
             .addNode("formatOutput", node_async(this::formatOutputNode))
             .addEdge(START, "extractParams")
             .addEdge("extractParams", "paramRouter")
             .addConditionalEdges("paramRouter", createCancelAwareRouter(), paramEdges)
             .addEdge("prepareRecommendInput", agentNodeName)
             .addEdge(agentNodeName, "formatOutput")
             .addEdge("formatOutput", END);

        addCancelNode(graph);

        // 为每个必填参数的 askNode 添加条件路由
        for (SkillParamDef param : params) {
            if (param.isRequired()) {
                addAskConditionalEdges(graph, param.askNodeName());
            }
        }

        GraphDefinitionRegistry.register(getGraphName(), graph); // 0906 P1-1：图定义快照（B-3 解法）

        CompiledGraph compiled = graph.compile(createInterruptCompileConfig());
        subGraphRegistry.bindGraph("WEALTH_RECOMMEND", compiled, true);  // 流式Graph

        log.info("[WealthRecommendGraph] Compiled successfully — params={}, required={}, interruptNodes={}",
                params.size(),
                params.stream().filter(SkillParamDef::isRequired).map(SkillParamDef::getName).toList(),
                params.stream().filter(SkillParamDef::isRequired).map(SkillParamDef::askNodeName).toList());
        return compiled;
    }

    // ==================== 节点实现 ====================

    private Map<String, Object> extractParamsNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareExtractParams(state);
        if (cancelResult != null) return cancelResult;

        String userInput = getLatestInput(state);
        log.info("[WealthRecommendGraph.extractParams] inputChars={}", userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new java.util.HashMap<>();
        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            mergeExtractedWithoutOverwrite(result, extracted, state);
            log.info("[WealthRecommendGraph.extractParams] extracted: {}", extracted);
        } catch (Exception e) {
            log.error("[WealthRecommendGraph.extractParams] LLM extraction failed", e);
        }
        return result;
    }

    private Map<String, Object> paramRouterNode(OverAllState state) {
        Map<String, Object> cancelResult = cancelAwareParamRouter(state);
        if (cancelResult != null) return cancelResult;
        String risk = getStringValue(state, "wealthRecommend_riskLevel");
        if (p10Fixture != null && risk != null && !risk.isBlank() && !p10Fixture.supportsRiskPreference(risk)) {
            return Map.of("_paramName", "FIXTURE_UNSUPPORTED", "_question", "");
        }
        return paramRouterFromParams(state, PARAM_PREFIX, getParamDefs());
    }

    private Map<String, Object> fixtureAwareAnswer(OverAllState state, SkillParamDef param, List<SkillParamDef> params) {
        String input = getLatestInput(state);
        if (p10Fixture != null && "riskLevel".equals(param.getName()) && input != null
                && java.util.Set.of("激进", "稳健", "保守").contains(input.strip())) {
            return Map.of(param.stateKey(PARAM_PREFIX), input.strip(), "_latestUserInput", "");
        }
        return askLogicForParam(state, PARAM_PREFIX, params);
    }

    private Map<String, Object> fixtureUnsupportedNode(OverAllState state) {
        String locale = state.value("turn.locale", com.mobileagent.app.i18n.TurnContext.locale());
        return Map.of("_outputContent", p10Fixture.unsupportedWealthMessage(locale),
                "_outputType", "TEXT", "_isFinal", true, "_summaryContent", "WEALTH_RECOMMEND: fixture scope",
                "__readonlyCards", List.of());
    }

    /** 构建给 ReactAgent 的用户消息 — 从 state 读取已收集参数 */
    private Map<String, Object> prepareRecommendInputNode(OverAllState state) {
        String riskLevel = getStringValue(state, "wealthRecommend_riskLevel");
        String investGoal = getStringValue(state, "wealthRecommend_investGoal");

        // 可选参数使用默认值
        if (investGoal == null || investGoal.isEmpty()) {
            investGoal = getParamDefs().stream()
                    .filter(p -> "investGoal".equals(p.getName()))
                    .map(SkillParamDef::getDefaultValue)
                    .findFirst().orElse(null);
        }

        boolean english = com.mobileagent.app.i18n.AppLocale.isEnglish(
                state.value("turn.locale", com.mobileagent.app.i18n.TurnContext.locale()));
        String userPrompt = recommendUserPrompt(riskLevel, investGoal, getLatestInput(state), english);
        log.info("[WealthRecommendGraph.prepareRecommendInput] userPrompt={}", userPrompt);

        Map<String, Object> result = new java.util.HashMap<>();
        result.put("messages", List.of(new UserMessage(userPrompt)));
        return result;
    }

    /** 推荐提示词；包级可见供定向单测，英文轮用英文规范值，中文分支逐字保留 */
    static String recommendUserPrompt(String riskLevel, String investGoal, String originalInput, boolean english) {
        StringBuilder promptBuilder = new StringBuilder();
        promptBuilder.append(english ? "Provide personalized investment recommendations for this user:\n" : "请为以下用户提供个性化理财推荐：\n");
        promptBuilder.append(english ? "Risk preference: " : "风险偏好：")
                .append(english ? DisplayPhrases.riskPreference(riskLevel) : (riskLevel != null ? riskLevel : "稳健"))
                .append("\n");
        if (investGoal != null && !investGoal.isEmpty()) {
            promptBuilder.append(english ? "Investment horizon: " : "投资期限：")
                    .append(english ? DisplayPhrases.horizonPreference(investGoal) : investGoal).append("\n");
        }
        if (originalInput != null && !originalInput.isBlank()) {
            promptBuilder.append(english ? "Original request (verbatim; retain all constraints): " : "用户原始需求（保留所有限定）：")
                    .append(originalInput).append("\n");
        }
        promptBuilder.append(english
                ? "Use query_products to obtain actual product data, then propose an allocation consistent with the user's preferences."
                : "请根据风险偏好制定配置方案，调用query_products获取真实产品数据，然后给出推荐。");
        return promptBuilder.toString();
    }

    private Map<String, Object> formatOutputNode(OverAllState state) {
        Map<String, Object> result = new java.util.HashMap<>();
        Object outputObj = state.value("recommend_result").orElse(null);

        String content;
        if (outputObj instanceof AssistantMessage am) {
            content = am.getText();
        } else if (outputObj != null) {
            content = outputObj.toString();
        } else {
            throw new IllegalStateException("Recommendation model output missing");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalStateException("Recommendation model output empty");
        }

        String locale = state.value("turn.locale", com.mobileagent.app.i18n.TurnContext.locale());
        var initial = RecommendationSourceGuard.project(state, content, locale);
        result.put("__readonlyCards", RecommendationSourceGuard.cards(state));
        if (initial.rejected()) {
            result.put("streaming_output", verifiedText(initial.content()));
            result.put("_outputContent", initial.content());
            result.put("_outputType", "TEXT");
            result.put("_isFinal", true);
            result.put("_summaryContent", "WEALTH_RECOMMEND: verified source fallback");
            return result;
        }

        // 流式输出：将 ReactAgent 生成的完整推荐文本通过 ChatClient.stream() 流式重述
        // 框架的 NodeExecutor.getEmbedFlux() 自动检测 Map 中的 Flux 值，
        // 每个 ChatResponse → StreamingOutput(GRAPH_NODE_STREAMING) → StreamChunk.chunk()
        try {
            Flux<ChatResponse> responseFlux = recommendChatClient.prompt()
                    .messages(ChatPromptComposer.compose(
                            com.mobileagent.app.i18n.AppLocale.isEnglish(state.value("turn.locale", com.mobileagent.app.i18n.TurnContext.locale()))
                                    ? "Repeat the following recommendation exactly. Do not change, add, remove or summarize anything."
                                    : "请将以下理财推荐内容原样输出，不要修改、增减或总结。",
                            content == null ? "" : content))
                    .stream()
                    .chatResponse();

            // No generated increment is public until the whole revoice passes source checks.
            Flux<ChatResponse> checked = Flux.defer(() -> {
                var characters = new java.util.concurrent.atomic.AtomicInteger();
                return responseFlux.<ChatResponse>handle((response, sink) -> {
                    String piece = response.getResult() == null ? "" : response.getResult().getOutput().getText();
                    if (characters.addAndGet(piece == null ? 0 : piece.length()) > 32768)
                        sink.error(new IllegalStateException("Recommendation output exceeds governed limit"));
                    else sink.next(response);
                }).collectList().flatMapMany(responses -> {
                    String text = responses.stream().map(response -> response.getResult() == null ? ""
                                    : response.getResult().getOutput().getText())
                            .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.joining());
                    var projection = RecommendationSourceGuard.project(state, text, locale);
                    return projection.rejected() ? verifiedText(projection.content()) : Flux.fromIterable(responses);
                });
            });
            result.put("streaming_output", checked);
            log.info("[WealthRecommendGraph.formatOutput] mode=STREAMING, contentLen={}", content != null ? content.length() : 0);
        } catch (Exception e) {
            log.warn("[WealthRecommendGraph.formatOutput] LLM streaming init failed, falling back to non-streaming", e);
            com.mobileagent.app.execution.CancellationGuard.rethrowIfCancelled(e);
            result.put("_outputContent", content);
            result.put("streaming_output", verifiedText(content));
        }

        result.put("_outputType", "TEXT");
        result.put("_isFinal", true);
        result.put("_summaryContent", "WEALTH_RECOMMEND: riskLevel=" + getStringValue(state, "wealthRecommend_riskLevel"));
        return result;
    }

    private static Flux<ChatResponse> verifiedText(String text) {
        return Flux.just(new ChatResponse(List.of(new org.springframework.ai.chat.model.Generation(new AssistantMessage(text)))));
    }

    // ==================== SubAgent数据快照 ====================

    @Override
    protected Map<String, Object> extractSubAgentDataSnapshot(OverAllState state) {
        Map<String, Object> data = new java.util.HashMap<>();
        for (SkillParamDef param : getParamDefs()) {
            String value = getStringValue(state, param.stateKey(PARAM_PREFIX));
            if (value != null && !value.isEmpty()) {
                data.put(param.getName(), value);
            }
        }
        return data;
    }

    // ==================== 工具方法 ====================

    private String loadSkillContent() {
        try {
            return java.nio.file.Files.readString(java.nio.file.Path.of(SKILL_PATH));
        } catch (Exception e) {
            log.warn("[WealthRecommendGraph] Failed to load SKILL.md, using fallback instruction", e);
            return "你是一位理财顾问，根据用户风险偏好推荐理财产品。调用wealth_consult工具获取产品数据，制定个性化配置方案。";
        }
    }

    /** 英文轮的 system prompt：优先 SKILL.en.md，缺失按机制回落 SKILL.md；仅读取失败时用英文兜底。 */
    private String loadEnglishSkillContent() {
        try {
            return com.mobileagent.app.skill.SkillContentLoader.loadFromPath(
                    java.nio.file.Path.of(SKILL_PATH), true);
        } catch (Exception e) {
            log.warn("[WealthRecommendGraph] Failed to load SKILL.en.md, using fallback instruction", e);
            return "You are a wealth advisor. Recommend wealth products for the customer's risk preference. "
                    + "Call query_products to obtain real product data, then propose a personalized allocation.";
        }
    }
}
