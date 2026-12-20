package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.mobileagent.app.memory.SubGraphCheckpointSaverConfig;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.alibaba.cloud.ai.graph.action.AsyncEdgeAction;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import com.alibaba.cloud.ai.graph.state.strategy.AppendStrategy;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.skill.SkillParamDef;
import com.mobileagent.app.util.JsonParseUtils;
import com.mobileagent.app.observability.trace.GraphNodeIoProjection;
import com.mobileagent.app.observability.trace.GraphTraceLifecycleListener;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.mobileagent.app.execution.CancellableNode.node_async;

/**
 * Graph配置基类 - 提取4个子Graph共享的基础设施代码
 *
 * 子Graph共享的模式:
 * - extractJson / getLatestInput / getStringValue 等工具方法
 * - callExtractModel (buildExtractPrompt + LLM call + parseExtractResult)
 * - 取消信号处理:
 *   - cancelAwareExtractParams: 自动拦截_cancelSignal + LLM取消意图检测, 子类无需关心
 *   - cancelAwareParamRouter: 自动拦截_cancelSignal, 子类只需关心业务路由
 *   - askNode(): 创建ask节点时自动包装cancelAwareAsk + 注册interruptBefore, 子类无需手写样板代码
 *   - addCancelNode: 一行代码添加cancelExecution节点+END边
 *   - addCancelEdge: 一行代码给paramRouter的edges map添加CANCEL路由
 *   - detectCancelFromInput: 关键字+LLM分层检测取消意图(流程统一,关键字和提示词均可定制)
 * - 公共KeyStrategy注册 (messages, _latestUserInput, _question, _cancelSignal等)
 * - SaverConfig + CompileConfig构建
 * - ask节点条件路由 (CONTINUE→paramRouter / WAIT→END)
 *
 * 子类只需实现:
 * - getGraphName(): Graph名称 (用于日志)
 * - buildExtractPrompt(): 提取参数的prompt
 * - parseExtractResult(): 解析LLM返回的JSON
 * - registerCustomKeys(): 注册 Graph 专用 state keys（同时进入图节点 IO 白名单）
 * - getCancelDetectionContext(): 取消检测的上下文描述(如"正在询问收款人")
 *
 * 子类可覆盖:
 * - onCleanup(): 取消时的自定义清理逻辑 (如释放资源、回滚等)
 * - getCancelKeywords(): 领域特定取消关键词 (如"不转了""不查了")
 *
 * 子类构建Graph时的约定:
 * - ask节点: 使用askNode("name", this::logic) 代替 node_async(this::logic)
 * - 编译: 使用createInterruptCompileConfig() 代替 createCompileConfig("askX", "askY")
 * - 取消路由: 使用addCancelEdge(edges) + createCancelAwareRouter()
 * - ask条件边: 使用addAskConditionalEdges(graph, "askX")
 */
@Slf4j
public abstract class AbstractGraphConfig {

    protected final ChatModel chatModel;
    protected final ObjectMapper objectMapper;
    protected final SubGraphCheckpointSaverConfig.SubGraphCheckpointSaverFactory subGraphCheckpointSaverFactory;
    protected final MemorySessionStateStoreAdapter adapter;

    /**
     * 自动收集的interrupt节点列表 - 由askNode()自动填充, 无需手写interruptBefore数组
     *
     * askNode()每次调用时自动将节点名加入此列表, 编译时通过createInterruptCompileConfig()使用。
     * 子类无需手动维护interruptBefore列表, 杜绝"忘写interruptBefore"或"节点名拼写错误"的风险。
     */
    private final List<String> interruptNodes = new ArrayList<>();

    protected AbstractGraphConfig(ChatModel chatModel,
                                   ObjectMapper objectMapper,
                                   SubGraphCheckpointSaverConfig.SubGraphCheckpointSaverFactory subGraphCheckpointSaverFactory,
                                   MemorySessionStateStoreAdapter adapter) {
        this.chatModel = chatModel;
        this.objectMapper = objectMapper;
        this.subGraphCheckpointSaverFactory = subGraphCheckpointSaverFactory;
        this.adapter = adapter;
    }

    // ==================== 子类必须实现 ====================

    /** Graph名称, 用于日志 */
    protected abstract String getGraphName();

    /** 构建参数提取prompt */
    protected abstract String buildExtractPrompt(String userInput);

    /** 解析LLM返回的提取结果JSON */
    protected abstract Map<String, Object> parseExtractResult(String content);

    /** 注册 Graph 专用 state keys（如 transfer.receiver）；编译时自动进入图节点 IO 白名单 */
    protected abstract void registerCustomKeys(Map<String, KeyStrategy> strategies);

    /**
     * 取消检测上下文 - 子类必须实现, 描述当前Graph正在做什么
     *
     * 用于LLM判断用户是否想取消, 例如:
     * - TransferGraph: "正在向用户询问转账收款人"
     * - BillQueryGraph: "正在向用户询问账单查询时间范围"
     * - WealthFilterGraph: "正在向用户询问风险偏好"
     * - WealthInterpretGraph: "正在向用户询问理财产品名称"
     */
    protected abstract String getCancelDetectionContext();

    /**
     * 子Graph专属取消关键字 - 子类可覆盖以添加领域特定的取消关键词
     *
     * 基类提供通用取消关键词, 子类调用super后追加自己的关键词:
     *   protected List<String> getCancelKeywords() {
     *       List<String> keywords = new ArrayList<>(super.getCancelKeywords());
     *       keywords.addAll(List.of("不转了", "别转了", "取消转账"));
     *       return keywords;
     *   }
     *
     * 匹配流程: 先匹配关键字(0ms), 不匹配再调LLM(200-500ms)
     */
    protected List<String> getCancelKeywords() {
        return List.of("取消", "算了", "不要了", "放弃", "不了");
    }

    // ==================== 公共工具方法 ====================

    /** 从OverAllState获取最新的用户输入 */
    protected String getLatestInput(OverAllState state) {
        Object input = state.value("_latestUserInput").orElse(null);
        if (input != null && !input.toString().isEmpty()) {
            return input.toString();
        }
        // fallback: 从messages取最后一条
        Object messages = state.value("messages").orElse(null);
        if (messages instanceof List<?> list && !list.isEmpty()) {
            return String.valueOf(list.get(list.size() - 1));
        }
        return "";
    }

    /** 从OverAllState获取字符串值 */
    protected String getStringValue(OverAllState state, String key) {
        Object value = state.value(key).orElse(null);
        return value != null ? value.toString() : null;
    }

    /**
     * 合并LLM提取结果到result，但不覆盖state中已有的非空参数值。
     *
     * 解决resume场景下的问题: graph重新执行时extractParamsNode会用LLM从新userInput重新提取参数，
     * 如果新userInput不包含原始参数信息(如"继续推荐"不含"科技类")，LLM会返回null覆盖已有的值。
     * 此方法确保: 已收集的参数不会被LLM的null/空值覆盖，只有新提取到的非空值才会写入。
     *
     * @param result 要写入的result map
     * @param extracted LLM提取的结果
     * @param state 当前graph state，用于检查已有值
     */
    protected void mergeExtractedWithoutOverwrite(Map<String, Object> result,
                                                   Map<String, Object> extracted,
                                                   OverAllState state) {
        for (Map.Entry<String, Object> entry : extracted.entrySet()) {
            String key = entry.getKey();
            Object newValue = entry.getValue();

            // 检查state中是否已有非空值
            Object existingValue = state.value(key).orElse(null);
            boolean hasExisting = existingValue != null && !existingValue.toString().isEmpty();

            if (hasExisting) {
                // state中已有值: 只有新值也是非空时才覆盖(允许用户更新参数)
                if (newValue != null && !newValue.toString().isEmpty()) {
                    result.put(key, newValue);
                    log.debug("[{}.mergeExtracted] Overwrite existing: key={} old={} new={}",
                            getGraphName(), key, existingValue, newValue);
                } else {
                    log.debug("[{}.mergeExtracted] Keep existing: key={} value={} (LLM returned null/empty)",
                            getGraphName(), key, existingValue);
                }
            } else {
                // state中无值: 新值非空才写入
                if (newValue != null && !newValue.toString().isEmpty()) {
                    result.put(key, newValue);
                } else if (GraphNodeIoProjection.include(key)) {
                    // 空提取也写入，图节点 output 才能看到「抽了但都是 null」
                    result.put(key, newValue);
                }
            }
        }
        if (extracted != null) {
            result.put("_extractResult", extracted);
        }
    }

    /** 调用LLM提取参数: buildExtractPrompt → SYSTEM+USER → LLM call → parseExtractResult */
    protected Map<String, Object> callExtractModel(String userInput) {
        Prompt prompt = toExtractPrompt(buildExtractPrompt(userInput), userInput);
        long startMs = System.currentTimeMillis();
        ChatResponse response = chatModel.call(prompt);
        long elapsedMs = System.currentTimeMillis() - startMs;
        String content = response.getResult().getOutput().getText();
        log.info("[{}.callExtractModel] LLM call completed in {}ms | inputChars={}",
                getGraphName(), elapsedMs, userInput == null ? 0 : userInput.length());
        log.debug("[{}.callExtractModel] LLM raw response: {}", getGraphName(), content);
        return parseExtractResult(content);
    }

    /** 把「用户输入: …」从提取规则里剥出，拆成 SystemMessage + UserMessage。 */
    static Prompt toExtractPrompt(String full, String userInput) {
        return com.mobileagent.app.util.ChatPromptComposer.fromTemplateWithUser(full, userInput);
    }

    static String stripEmbeddedUserInput(String full, String userInput) {
        return com.mobileagent.app.util.ChatPromptComposer.stripEmbeddedUserInput(full, userInput);
    }

    /** 从LLM返回内容中提取JSON */
    protected String extractJson(String content) {
        return JsonParseUtils.extractJson(content);
    }

    /** 判断字符是否为标点或空格(用于精确词匹配的边界判断) */
    private boolean isPunctuationOrSpace(char c) {
        return c == ' ' || c == '\t' || c == ',' || c == '，' || c == '.'
                || c == '。' || c == '!' || c == '！' || c == '?' || c == '？'
                || c == ';' || c == '；' || c == '、';
    }

    // ==================== 取消信号处理 ====================

    /** 检查是否收到取消信号 */
    protected boolean isCancelled(OverAllState state) {
        Object signal = state.value("_cancelSignal").orElse(null);
        return Boolean.TRUE.equals(signal);
    }

    /**
     * 使用关键字+LLM检测用户输入是否表达取消意图
     *
     * 检测策略 (分层优化):
     * 1. 关键字匹配 (0ms): 常见取消表达如"取消""算了""不转了"等直接命中
     * 2. LLM判断 (200-500ms): 关键字未命中时, 由LLM理解上下文判断
     *
     * 子类定制:
     * - getCancelKeywords(): 配置领域特定关键词 (如Transfer: "不转了""别转了")
     * - getCancelDetectionContext(): LLM判断时的上下文描述
     *
     * @param state 当前Graph状态
     * @return true表示用户想取消当前操作
     */
    protected boolean detectCancelFromInput(OverAllState state) {
        String userInput = getLatestInput(state);
        if (userInput == null || userInput.isBlank()) return false;

        // 已有cancel信号则无需再检测
        if (isCancelled(state)) return true;

        // 第1层: 关键字匹配 (0ms, 快速路径)
        // 精确词匹配: 取消词必须独立出现，不能是更长表达的一部分
        // 例: "算了" 应匹配 "算了" "算了，" 但不匹配 "算了查账单"
        List<String> keywords = getCancelKeywords();
        String trimmedInput = userInput.trim();
        for (String keyword : keywords) {
            // 精确匹配: 输入完全等于关键词，或关键词后紧跟标点/结尾
            if (trimmedInput.equals(keyword)) {
                log.info("[{}.detectCancel] Keyword exact matched: keyword={}, input={}", getGraphName(), keyword, userInput);
                return true;
            }
            // 关键词 + 标点结尾: "算了。" "算了，" "取消！"
            if (trimmedInput.length() > keyword.length()
                    && trimmedInput.startsWith(keyword)
                    && isPunctuationOrSpace(trimmedInput.charAt(keyword.length()))) {
                log.info("[{}.detectCancel] Keyword+ punct matched: keyword={}, input={}", getGraphName(), keyword, userInput);
                return true;
            }
        }

        // 第2层: LLM判断 (200-500ms, 兜底路径)
        String context = getCancelDetectionContext();
        String prompt = String.format("""
            你是手机银行智能助手。判断用户是否想取消/放弃当前操作。

            当前场景: %s
            用户输入: %s

            判断标准:
            - 取消: 用户明确表达不想继续当前操作(如"取消""算了""不要了""不查了""不转了""别转了""放弃")
            - 取消: 用户表达的否定意图针对当前操作, 而非回答问题
            - 不是取消: 用户只是暂时切换到其他任务(如"先看看账单""先查一下""先转个账")，"先X"表示用户要先做另一件事，不是取消当前操作
            - 不是取消: 简单的否定回答(如"不是""不对")
            - 不是取消: 用户提出了其他领域的请求(如"查账单""推荐理财")，这是意图切换不是取消

            只输出JSON:
            {"cancel": true或false}
            """, context, userInput);

        if (com.mobileagent.app.i18n.AppLocale.isEnglish(com.mobileagent.app.i18n.TurnContext.locale())) {
            prompt = "You detect explicit cancellation of the CURRENT mobile banking operation.\nCurrent operation (source context): "
                    + context + "\nUser input: " + userInput
                    + "\nCancel only if the user explicitly abandons the current operation. Temporarily doing another task, switching intents, or a simple negative parameter answer is NOT cancellation."
                    + "\nReturn JSON only with the unchanged boolean field: {\"cancel\":true} or {\"cancel\":false}";
        }

        try {
            long startMs = System.currentTimeMillis();
            ChatResponse response = chatModel.call(toExtractPrompt(prompt, userInput));
            long elapsedMs = System.currentTimeMillis() - startMs;
            String content = response.getResult().getOutput().getText().trim();
            log.info("[{}.detectCancel] LLM call completed in {}ms | input={}", getGraphName(), elapsedMs, userInput);
            String json = extractJson(content);
            var node = objectMapper.readTree(json);
            boolean cancel = node.has("cancel") && node.get("cancel").asBoolean();
            if (cancel) {
                log.info("[{}.detectCancel] LLM detected cancel intent: input={}", getGraphName(), userInput);
            } else {
                log.debug("[{}.detectCancel] LLM no cancel: input={}", getGraphName(), userInput);
            }
            return cancel;
        } catch (Exception e) {
            log.warn("[{}.detectCancel] LLM call failed, defaulting to no cancel", getGraphName(), e);
            return false;
        }
    }

    /**
     * 取消时的自定义清理逻辑 - 子类可覆盖
     *
     * 典型场景: 释放锁、回滚临时数据、记录审计日志等
     * 默认实现: 无操作
     *
     * @param state 当前Graph状态 (包含已收集的参数)
     * @return 需要写入state的额外数据 (通常返回Map.of())
     */
    protected Map<String, Object> onCleanup(OverAllState state) {
        return Map.of();
    }

    /**
     * 取消执行节点 - 调用子类onCleanup()后设置取消输出并终止Graph
     */
    protected Map<String, Object> cancelExecutionNode(OverAllState state) {
        log.info("[{}.cancelExecution] Cancel signal received, calling cleanup", getGraphName());
        Map<String, Object> cleanupResult = onCleanup(state);
        Map<String, Object> result = new HashMap<>();
        result.put("_outputContent", "操作已取消");
        result.put("_outputType", "TEXT");
        result.put("_isFinal", true);
        result.put("_cancelSignal", null);
        result.put("_question", null);
        result.put("_summaryContent", "用户取消了操作");
        if (cleanupResult != null && !cleanupResult.isEmpty()) {
            result.putAll(cleanupResult);
        }
        return result;
    }

    /**
     * 带取消检查的extractParams - 自动拦截_cancelSignal,子类无需关心
     *
     * 子类的extractParamsNode实现应使用此方法包装:
     *   private Map<String, Object> extractParamsNode(OverAllState state) {
     *       Map<String, Object> cancelResult = cancelAwareExtractParams(state);
     *       if (cancelResult != null) return cancelResult;
     *       // ... 原有extractParams逻辑 ...
     *   }
     *
     * 检测逻辑: 只检查_cancelSignal信号(由编排层CancelOperation→StepPreparator注入)
     * 不再检测用户输入中的取消意图——取消由编排层统一处理，L2子图不直接面对用户。
     *
     * @return 非null表示检测到取消(子类应直接return此结果), null表示正常执行
     */
    protected Map<String, Object> cancelAwareExtractParams(OverAllState state) {
        if (isCancelled(state)) {
            log.info("[{}.extractParams] Cancel signal detected, skipping LLM", getGraphName());
            return Map.of("_cancelSignal", true);
        }
        return null;
    }

    /**
     * 带取消检查的paramRouter - 自动拦截_cancelSignal,子类无需关心
     *
     * 子类的paramRouterNode实现应使用此方法包装:
     *   private Map<String, Object> paramRouterNode(OverAllState state) {
     *       Map<String, Object> cancelResult = cancelAwareParamRouter(state);
     *       if (cancelResult != null) return cancelResult;
     *       // ... 原有paramRouter逻辑 ...
     *   }
     *
     * @return 非null表示检测到取消信号(子类应直接return此结果), null表示正常执行
     */
    protected Map<String, Object> cancelAwareParamRouter(OverAllState state) {
        if (isCancelled(state)) {
            log.info("[{}.paramRouter] Cancel signal → CANCEL", getGraphName());
            return Map.of("_paramName", "CANCEL");
        }
        return null;
    }

    /**
     * 带取消检查的ask节点 - 由askNode()内部调用, 子类不再需要手动调用
     *
     * 检测逻辑: 只检查_cancelSignal信号(由编排层注入)
     * 不再检测用户输入中的取消意图——取消由编排层统一处理，L2子图不直接面对用户。
     *
     * @return 非null表示检测到取消, null表示正常执行
     */
    private Map<String, Object> cancelAwareAsk(OverAllState state) {
        if (isCancelled(state)) {
            log.info("[{}.askNode] Cancel signal detected", getGraphName());
            return Map.of("_cancelSignal", true);
        }
        return null;
    }

    /**
     * 创建带取消检测 + 自动interruptBefore的ask节点
     *
     * 一站式完成三件事:
     * 1. 自动包装cancelAwareAsk取消检测 (无需在ask逻辑中手写两行样板代码)
     * 2. 自动注册到interruptBefore列表 (无需手写节点名数组, 杜绝拼写错误/遗漏)
     * 3. 转换为AsyncNodeAction (无需手写node_async())
     *
     * 子类用法:
     *   .addNode("askReceiver", askNode("askReceiver", this::askReceiverLogic))
     *
     * askReceiverLogic只需写纯业务逻辑, 不需要cancelAwareAsk样板:
     *   private Map<String, Object> askReceiverLogic(OverAllState state) {
     *       // 直接写业务逻辑, 取消检测已由askNode自动处理
     *       String userInput = getLatestInput(state);
     *       ...
     *   }
     *
     * @param nodeName 节点名 (同时用于interruptBefore注册和图节点标识)
     * @param askLogic 纯业务逻辑 (不需要包含取消检测代码)
     * @return 包装了取消检测的AsyncNodeAction
     */
    protected AsyncNodeActionWithConfig askNode(String nodeName, java.util.function.Function<OverAllState, Map<String, Object>> askLogic) {
        interruptNodes.add(nodeName);
        return node_async(state -> {
            Map<String, Object> cancelResult = cancelAwareAsk(state);
            if (cancelResult != null) return cancelResult;
            return askLogic.apply(state);
        });
    }

    /**
     * 添加cancelExecution节点 + END边 - 子类Graph构建时调用
     *
     * 用法: 在graph构建链中调用
     *   .addNode("cancelExecution", node_async(this::cancelExecutionNode))
     *   ...
     *   addCancelEdge(graph);
     */
    protected void addCancelNode(StateGraph graph) throws GraphStateException {
        graph.addNode("cancelExecution", node_async(this::cancelExecutionNode))
             .addEdge("cancelExecution", END);
    }

    /**
     * 给paramRouter的条件边map添加CANCEL路由 - 子类Graph构建时调用
     *
     * 用法:
     *   Map<String, String> edges = new HashMap<>(Map.of(
     *       "ASK_TIME", "askTime",
     *       "ALL_GOOD", "executeBillQuery"
     *   ));
     *   addCancelEdge(edges);
     */
    protected void addCancelEdge(Map<String, String> edges) {
        edges.put("CANCEL", "cancelExecution");
    }

    /**
     * 创建带取消检查的paramRouter条件路由函数
     *
     * 用法:
     *   .addConditionalEdges("paramRouter",
     *       createCancelAwareRouter(),
     *       edgeMap)
     */
    protected AsyncEdgeAction createCancelAwareRouter() {
        return edge_async(state -> {
            if (isCancelled(state)) return "CANCEL";
            Object param = state.value("_paramName").orElse("ALL_GOOD");
            return param.toString();
        });
    }

    // ==================== SkillParamDef 驱动的通用提参流程 ====================

    /**
     * 从 SkillParamDef 列表自动生成参数提取 prompt
     *
     * <p>子类的 buildExtractPrompt() 可直接委托此方法:
     * <pre>
     * protected String buildExtractPrompt(String userInput) {
     *     return buildExtractPromptFromParams(userInput, paramDefs);
     * }
     * </pre>
     *
     * @param userInput 用户输入
     * @param params    参数定义列表 (来自 SKILL.md frontmatter)
     * @return 自动生成的 LLM 提取 prompt
     */
    protected String buildExtractPromptFromParams(String userInput, List<SkillParamDef> params) {
        if (com.mobileagent.app.i18n.AppLocale.isEnglish(com.mobileagent.app.i18n.TurnContext.locale())) {
            StringBuilder english = new StringBuilder("You extract parameters for mobile banking. Extract only explicitly supplied information; never guess.\n\nUser input: ")
                    .append(userInput).append("\n\nParameters (internal values are canonical; do not translate them):\n");
            for (SkillParamDef param : params) {
                english.append("- ").append(param.getName()).append(": ");
                if ("enum".equals(param.getType()) && param.getEnumValues() != null)
                    english.append("exactly one of ").append(param.getEnumValues());
                else english.append("free text");
                if (param.getExtractionHints() != null && !param.getExtractionHints().isEmpty())
                    english.append("; input alias -> canonical value: ").append(param.getExtractionHints());
                if (!param.isRequired()) english.append("; optional; absent input -> null, never infer a default");
                english.append("\n");
            }
            english.append("\nOutput JSON only. Preserve these field names; unknown/absent values must be JSON null:\n{\n");
            english.append(params.stream().map(param -> "  \"" + param.getName() + "\": null")
                    .collect(java.util.stream.Collectors.joining(",\n")));
            return english.append("\n}\n").toString();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("你是一个银行理财参数提取器。从用户输入中提取以下参数。\n\n");
        sb.append("用户输入: ").append(userInput).append("\n\n");
        sb.append("提取规则:\n");

        for (SkillParamDef param : params) {
            sb.append("- ").append(param.getName()).append(": ");
            if ("enum".equals(param.getType()) && param.getEnumValues() != null) {
                sb.append("只能为").append(String.join("、",
                        param.getEnumValues().stream().map(v -> "\"" + v + "\"").toList()))
                  .append("之一");
            } else {
                sb.append("自由文本");
            }
            if (param.getExtractionHints() != null && !param.getExtractionHints().isEmpty()) {
                sb.append("\n  映射规则:");
                param.getExtractionHints().forEach((keyword, value) ->
                        sb.append(" 如果用户说\"").append(keyword).append("\"等 → ").append(value).append(";"));
            }
            if (!param.isRequired()) {
                sb.append(" (可选)");
                if (param.getDefaultValue() != null) {
                    sb.append(", 默认=").append(param.getDefaultValue());
                }
                sb.append(", 用户没提 → null(不要猜测)");
            }
            sb.append("\n");
        }
        sb.append("- 只提取用户明确提到的参数,不猜测\n\n");

        sb.append("严格输出JSON:\n{\n");
        for (SkillParamDef param : params) {
            sb.append("  \"").append(param.getName()).append("\": \"");
            if ("enum".equals(param.getType()) && param.getEnumValues() != null) {
                sb.append(String.join("/", param.getEnumValues()));
            }
            sb.append("或null\",\n");
        }
        sb.append("}\n");

        return sb.toString();
    }

    /**
     * 从 SkillParamDef 列表自动解析 LLM 返回的提取结果
     *
     * <p>子类的 parseExtractResult() 可直接委托此方法:
     * <pre>
     * protected Map&lt;String, Object&gt; parseExtractResult(String content) {
     *     return parseExtractResultFromParams(content, "wealthRecommend", paramDefs);
     * }
     * </pre>
     *
     * @param content LLM 返回内容
     * @param prefix  state key 前缀 (如 "wealthRecommend", 生成 key="wealthRecommend_riskLevel")
     * @param params  参数定义列表
     * @return 解析结果, key = prefix + "_" + param.name, value = 归一化后的值
     */
    protected Map<String, Object> parseExtractResultFromParams(String content, String prefix,
                                                                List<SkillParamDef> params) {
        Map<String, Object> result = new HashMap<>();
        try {
            String json = extractJson(content);
            var node = objectMapper.readTree(json);
            for (SkillParamDef param : params) {
                if (!node.has(param.getName()) || node.get(param.getName()).isNull()) continue;
                String raw = node.get(param.getName()).asText();
                if (raw == null || raw.isEmpty()) continue;

                String normalized = normalizeWithHints(raw, param);
                if (normalized != null && !normalized.isEmpty()) {
                    result.put(param.stateKey(prefix), normalized);
                }
            }
        } catch (Exception e) {
            log.warn("[{}.parseExtractResultFromParams] Failed to parse: {}", getGraphName(), content, e);
        }
        return result;
    }

    /**
     * 使用 extractionHints 归一化参数值
     *
     * 逻辑:
     * 1. 如果 raw 已是合法枚举值 → 直接返回
     * 2. 遍历 extractionHints, raw 包含 keyword → 返回映射值
     * 3. 无匹配 → 返回 null (让 paramRouter 继续追问)
     */
    protected String normalizeWithHints(String raw, SkillParamDef param) {
        if (raw == null) return null;
        // 已是合法枚举值
        if (param.getEnumValues() != null && param.getEnumValues().contains(raw)) {
            return raw;
        }
        // 通过 extractionHints 映射
        if (param.getExtractionHints() != null) {
            String lower = raw.toLowerCase();
            for (Map.Entry<String, String> entry : param.getExtractionHints().entrySet()) {
                if (lower.contains(entry.getKey().toLowerCase())) {
                    return entry.getValue();
                }
            }
        }
        // 无映射 — 非枚举类型直接返回 raw, 枚举类型返回 null
        return (param.getEnumValues() != null && !param.getEnumValues().isEmpty()) ? null : raw;
    }

    /**
     * 从 SkillParamDef 列表自动生成 paramRouter 的条件边映射
     *
     * <p>用法:
     * <pre>
     * Map&lt;String, String&gt; paramEdges = buildParamEdges("wealthRecommend", paramDefs);
     * paramEdges.put("ALL_GOOD", "prepareRecommendInput");
     * addCancelEdge(paramEdges);
     * </pre>
     *
     * @param prefix      state key 前缀
     * @param params      参数定义列表
     * @param allGoodNode 所有参数就绪后跳转的节点名
     * @return 条件边映射: ASK_RISK_LEVEL → askRiskLevel, ALL_GOOD → allGoodNode
     */
    protected Map<String, String> buildParamEdges(String prefix, List<SkillParamDef> params,
                                                   String allGoodNode) {
        Map<String, String> edges = new HashMap<>();
        for (SkillParamDef param : params) {
            if (param.isRequired()) {
                edges.put(param.routeName(), param.askNodeName());
            }
        }
        edges.put("ALL_GOOD", allGoodNode);
        return edges;
    }

    /**
     * SkillParamDef 驱动的通用 paramRouter 逻辑
     *
     * <p>按 required 参数定义顺序, 检查第一个缺失的必填参数, 路由到对应 askNode。
     * 所有必填参数就绪 → ALL_GOOD。
     *
     * <p>子类的 paramRouterNode 可直接委托:
     * <pre>
     * private Map&lt;String, Object&gt; paramRouterNode(OverAllState state) {
     *     Map&lt;String, Object&gt; cancelResult = cancelAwareParamRouter(state);
     *     if (cancelResult != null) return cancelResult;
     *     return paramRouterFromParams(state, "wealthRecommend", paramDefs);
     * }
     * </pre>
     */
    protected Map<String, Object> paramRouterFromParams(OverAllState state, String prefix,
                                                         List<SkillParamDef> params) {
        Map<String, Object> result = new HashMap<>();
        for (SkillParamDef param : params) {
            if (!param.isRequired()) continue;
            String value = getStringValue(state, param.stateKey(prefix));
            if (value == null || value.isEmpty()) {
                String question = param.getQuestion();
                if (com.mobileagent.app.i18n.AppLocale.isEnglish(getStringValue(state, "turn.locale"))
                        && param.getQuestionEn() != null && !param.getQuestionEn().isBlank()) {
                    question = param.getQuestionEn();
                }
                result.put("_question", question);
                result.put("_paramName", param.routeName());
                log.info("[{}.paramRouter] Missing {} → {}", getGraphName(), param.getName(), param.routeName());
                return result;
            }
        }
        result.put("_question", null);
        result.put("_paramName", "ALL_GOOD");
        log.info("[{}.paramRouter] All required params present → ALL_GOOD", getGraphName());
        return result;
    }

    /**
     * SkillParamDef 驱动的通用 askNode 逻辑 — 处理用户对某个参数的回答
     *
     * <p>逻辑:
     * 1. 读取用户输入
     * 2. 调用 LLM 提取所有参数 (不仅限于当前追问的参数)
     * 3. 清空 _latestUserInput
     *
     * <p>子类 askNode 用法:
     * <pre>
     * .addNode("askRiskLevel", askNode("askRiskLevel",
     *     state -> askLogicForParam(state, "wealthRecommend", paramDefs)))
     * </pre>
     *
     * @param state  当前 Graph 状态
     * @param prefix state key 前缀
     * @param params 所有参数定义 (提取时一并处理所有参数, 避免遗漏)
     * @return 状态更新
     */
    protected Map<String, Object> askLogicForParam(OverAllState state, String prefix,
                                                    List<SkillParamDef> params) {
        String userInput = getLatestInput(state);
        log.info("[{}.askLogicForParam] inputChars={}", getGraphName(), userInput == null ? 0 : userInput.length());

        Map<String, Object> result = new HashMap<>();
        if (userInput == null || userInput.isEmpty()) {
            log.info("[{}.askLogicForParam] No user input, will route to END", getGraphName());
            return result;
        }

        try {
            Map<String, Object> extracted = callExtractModel(userInput);
            for (SkillParamDef param : params) {
                String key = param.stateKey(prefix);
                Object value = extracted.get(key);
                if (value != null && !value.toString().isEmpty()) {
                    result.put(key, value);
                    log.info("[{}.askLogicForParam] Extracted {}={}", getGraphName(), param.getName(), value);
                }
            }
        } catch (Exception e) {
            log.error("[{}.askLogicForParam] Extraction failed", getGraphName(), e);
        }
        result.put("_latestUserInput", "");
        return result;
    }

    // ==================== 公共构建方法 ====================

    /** 创建包含公共keys + 子类自定义keys的KeyStrategyFactory */
    protected KeyStrategyFactory createKeyStrategyFactory() {
        return () -> {
            Map<String, KeyStrategy> strategies = new HashMap<>();
            // 公共keys
            strategies.put("messages", new AppendStrategy());
            strategies.put("_latestUserInput", new ReplaceStrategy());
            strategies.put("_question", new ReplaceStrategy());
            strategies.put("_paramName", new ReplaceStrategy());
            strategies.put("_outputContent", new ReplaceStrategy());
            strategies.put("_outputType", new ReplaceStrategy());
            strategies.put("_isFinal", new ReplaceStrategy());
            strategies.put("_cancelSignal", new ReplaceStrategy());
            strategies.put("_sessionId", new ReplaceStrategy());
            strategies.put("turn.locale", new ReplaceStrategy());
            strategies.put("turn.id", new ReplaceStrategy());
            strategies.put("turn.productCode", new ReplaceStrategy());
            strategies.put("turn.productCodes", new ReplaceStrategy());
            strategies.put("_summaryContent", new ReplaceStrategy());
            strategies.put("_extractResult", new ReplaceStrategy());
            // 子类自定义keys — 登记到图节点 IO 白名单，新增 L2 不必再改 listener
            registerCustomKeys(strategies);
            GraphTraceLifecycleListener.registerGraphIoKeys(strategies.keySet());
            return strategies;
        };
    }

    /** 构建带CheckpointSaver的SaverConfig — 每次编译Graph创建独立的saver实例 */
    protected SaverConfig createSaverConfig() {
        BaseCheckpointSaver saver = subGraphCheckpointSaverFactory.create();
        return SaverConfig.builder()
                .register(saver)
                .build();
    }

    /** 构建CompileConfig: saverConfig + interruptBefore + recursionLimit */
    protected CompileConfig createCompileConfig(String... interruptBeforeNodes) {
        return CompileConfig.builder()
                .saverConfig(createSaverConfig())
                .interruptBefore(interruptBeforeNodes)
                .recursionLimit(50)
                .withLifecycleListener(GraphTraceLifecycleListener.usingGlobalTelemetry(getGraphName()))
                .build();
    }

    /**
     * 使用askNode()自动收集的interruptNodes构建CompileConfig
     *
     * 子类用法:
     *   graph.compile(createInterruptCompileConfig())
     *
     * 无需手写节点名数组, 所有通过askNode()注册的节点自动成为interruptBefore节点。
     * 替代旧方式: graph.compile(createCompileConfig("askReceiver", "askAmount"))
     */
    protected CompileConfig createInterruptCompileConfig() {
        return createCompileConfig(interruptNodes.toArray(new String[0]));
    }

    /**
     * 从L2子图的OverAllState中提取业务数据快照
     *
     * L2子图执行中断或完成时, L1域服务调用此方法将L2的业务数据打包为Map,
     * 再封装为SubAgentState写回MemorySessionStateStoreAdapter的DomainState.subAgents中。
     *
     * 各子图只需覆盖此方法, 声明自己关心的state key即可:
     *   @Override
     *   protected Map<String, Object> extractSubAgentDataSnapshot(OverAllState state) {
     *       Map<String, Object> data = new HashMap<>();
     *       getStringValue(state, "transfer.receiver").ifPresent(v -> data.put("receiver", v));
     *       return data;
     *   }
     *
     * 默认实现返回空Map, 不提取任何数据。
     *
     * @param state L2子图的OverAllState
     * @return 业务数据快照, key由各子图自行定义
     */
    protected Map<String, Object> extractSubAgentDataSnapshot(OverAllState state) {
        return new HashMap<>();
    }

    /** 创建ask节点的条件路由 (有用户输入→paramRouter, 无→END) */
    protected void addAskConditionalEdges(StateGraph graph, String askNodeName) throws GraphStateException {
        graph.addConditionalEdges(askNodeName,
                com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async(state -> {
                    String input = getLatestInput(state);
                    boolean hasInput = input != null && !input.isEmpty();
                    log.info("[{}.{}→route] hasInput={} → {}", getGraphName(), askNodeName, hasInput, hasInput ? "CONTINUE" : "WAIT");
                    return hasInput ? "CONTINUE" : "WAIT";
                }),
                Map.of("CONTINUE", "paramRouter", "WAIT", StateGraph.END));
    }
}
