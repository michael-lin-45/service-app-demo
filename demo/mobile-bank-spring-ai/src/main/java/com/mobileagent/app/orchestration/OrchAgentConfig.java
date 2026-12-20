package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.agent.Builder;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.mobileagent.app.execution.AgentCancellationInterceptors;
import com.alibaba.cloud.ai.graph.agent.hook.AgentHook;
import com.alibaba.cloud.ai.graph.agent.hook.Hook;
import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.data.SubGraphProperties.SubGraphConfigProps;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.hook.ProgressTraceHook;
import com.mobileagent.app.orchestration.hook.WaitingUserHook;
import com.mobileagent.app.orchestration.interceptor.SkillStepToolInterceptor;
import com.mobileagent.app.orchestration.interceptor.StreamingMode;
import com.mobileagent.app.orchestration.interceptor.StreamingModelInterceptor;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationProperties.AgentDefinition;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import com.mobileagent.app.orchestration.tool.AskUserTool;
import com.mobileagent.app.orchestration.tool.L2GraphTool;
import com.mobileagent.app.orchestration.tool.MemoryQueryTool;
import com.mobileagent.app.orchestration.tool.OrchestrationStateAccessor;
import com.mobileagent.app.tools.ExecuteScriptTool;
import com.mobileagent.app.tools.ScriptProcessSupport;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * 编排Agent Spring Bean 配置
 *
 * <h3>核心设计：routing.intents 是唯一真相源</h3>
 * <pre>
 * routing.intents 中的 domain + graph-bean 两个字段，同时服务三层：
 * - L0/L1: 原有路由逻辑不变
 * - Orchestration: 自动推导每个 domainAgent 的默认 L2GraphTool
 *
 * 自动推导逻辑：
 * 1. agent.domain → 查找 routing.intents 中 domain 匹配的所有条目
 * 2. 去重 graph-bean → 每个 graph-bean 创建一个 L2GraphTool
 * 3. tool 名 = intent 名小写 (如 TRANSFER → transfer, BILL_QUERY → bill_query)
 * 4. orchestration.agents.tools → 仅用于跨域或额外工具
 * </pre>
 */
@Slf4j
@Configuration
public class OrchAgentConfig {

    @org.springframework.beans.factory.annotation.Autowired
    private com.mobileagent.app.observability.SpringToolExecutionMetrics toolMetrics;

    // ===== Helper Beans =====

    @Bean
    public ProgressTraceHook progressTraceHook() {
        return new ProgressTraceHook();
    }

    /** 共享引用 — L2GraphTool 通过此引用读取编排图 OverAllState 中的 pending L2 threadId */
    @Bean
    public AtomicReference<CompiledGraph> orchestrationGraphRef() {
        return new AtomicReference<>();
    }

    /** 编排状态读取器 — 统一 L2GraphTool/AskUserTool 的 state 解析样板代码 */
    @Bean
    public OrchestrationStateAccessor orchestrationStateAccessor(AtomicReference<CompiledGraph> orchestrationGraphRef) {
        return new OrchestrationStateAccessor(orchestrationGraphRef);
    }

    /** MemoryQueryTool — 查询冷存储历史记录，chatAgent 和 ChatService 共享 */
    @Bean
    public MemoryQueryTool memoryQueryTool(OrchestrationStateAccessor accessor,
                                            MemorySessionStateStoreAdapter sessionStore) {
        return new MemoryQueryTool(accessor, sessionStore);
    }

    /** AskUserTool — 向用户提问触发 WAITING_USER 中断，注册为 bean 供 tool-beans 引用 */
    @Bean
    public AskUserTool askUserTool(OrchestrationStateAccessor accessor,
                                    StepResultSinkRegistry sinkRegistry) {
        return new AskUserTool(accessor, sinkRegistry);
    }

    /** domain → SkillRegistry 映射 — StepPreparator 直接读取 SKILL.md fullContent 注入 prompt */
    @Bean
    public Map<String, SkillRegistry> domainSkillRegistries() {
        return new HashMap<>();
    }

    // ===== PlannerAgent =====

    @Bean
    public ReactAgent plannerAgent(@Qualifier("orchPlannerModel") ChatModel model,
                                    SubGraphProperties routingProps,
                                    StepResultSinkRegistry sinkRegistry) {
        // 从 routing.intents 动态生成可用域/意图列表（包含 intent-type + prerequisites，供 PlannerAgent 选择意图）
        String domainIntentList = com.mobileagent.app.i18n.IntentCatalogText
            .plannerIntentList(routingProps.getIntents(), false);
        String domainIntentListEn = com.mobileagent.app.i18n.IntentCatalogText
            .plannerIntentList(routingProps.getIntents(), true);

        // 校验: prerequisites 只允许 SKILL 类型意图配置，OPERATION/QUERY/CONSULTATION 不应有前置依赖
        for (SubGraphConfigProps intent : routingProps.getIntents()) {
            if (intent.getPrerequisites() != null && !intent.getPrerequisites().isEmpty()
                    && !"SKILL".equals(intent.getIntentType())) {
                log.warn("[OrchAgentConfig] Intent '{}' has prerequisites but intent-type='{}' (not SKILL) — prerequisites only apply to SKILL type, ignoring",
                    intent.getName(), intent.getIntentType());
            }
        }

        // 从 routing.domains 生成域描述列表（供 PlannerAgent 理解各域能力全景）
        String domainDescList = com.mobileagent.app.i18n.IntentCatalogText
            .domainDescriptionList(routingProps.getDomains(), false);
        String domainDescListEn = com.mobileagent.app.i18n.IntentCatalogText
            .domainDescriptionList(routingProps.getDomains(), true);

        // 从 prompts/orch-planner.st 加载 instruction 模板，注入动态意图列表 + 域描述
        String template = com.mobileagent.app.util.TemplateUtils.loadTemplate("prompts/orch-planner.st");
        String instruction = template
            .replace("{domains}", domainDescList)
            .replace("{intents}", domainIntentList);
        log.info("[OrchAgentConfig] Planner instruction loaded from prompts/orch-planner.st with {} intents", routingProps.getIntents().size());

        return ReactAgent.builder()
            .name("planNode")
            .model(model)
            .instruction(instruction)
            .outputKey(OrchestrationStateKeys.ORCH_PLAN)
            .interceptors(List.of(
                AgentCancellationInterceptors.model(com.mobileagent.app.i18n.PromptRole.MACHINE, instruction,
                    com.mobileagent.app.i18n.PromptTemplateResolver.resolve("orch-planner", "en-US")
                        .replace("{domains}", domainDescListEn).replace("{intents}", domainIntentListEn)),
                AgentCancellationInterceptors.tool(),
                new StreamingModelInterceptor(sinkRegistry, StreamingMode.THINK, Set.of())
            ))
            .build();
    }

    // ===== Domain Agents — 从 routing.intents 自动推导 =====

    /**
     * 创建域Agent映射 — 自动从 routing.intents 推导默认 L2GraphTool
     *
     * <p><b>Circular Dependency Prevention</b>: Uses ApplicationContext.getBean() by name
     * instead of injecting Map&lt;String, CompiledGraph&gt;, which would pull in the
     * orchestrationGraph bean and create a cycle: orchestrationGraph → domainAgents → graphBeans → orchestrationGraph.
     *
     * <p>推导过程：
     * <ol>
     *   <li>遍历 orchestration.agents，每个 agent 有 domain 字段</li>
     *   <li>查找 routing.intents 中 domain 匹配的所有条目</li>
     *   <li>去重 graphBean → 每个 graphBean 用 ApplicationContext 按名查找</li>
     *   <li>tool 名 = intent 名小写</li>
     *   <li>额外 tools（跨域）从 orchestration.agents.tools 读取</li>
     * </ol>
     */
    @Bean
    public Map<String, ReactAgent> domainAgents(
            OrchestrationProperties props,
            SubGraphProperties routingProps,
            @Qualifier("orchModel") ChatModel chatModel,
            ApplicationContext applicationContext,
            ProgressTraceHook progressTraceHook,
            OrchestrationStateAccessor stateAccessor,
            com.mobileagent.app.execution.GraphExecutionEngine graphExecutionEngine,
            StepResultSinkRegistry sinkRegistry,
            Map<String, SkillRegistry> domainSkillRegistries,
            StepTypeResolver stepTypeResolver) {

        // 预处理：按 domain 分组 routing.intents
        Map<String, List<SubGraphConfigProps>> intentsByDomain = routingProps.getIntents().stream()
            .filter(i -> i.getDomain() != null && !i.getDomain().isEmpty())
            .collect(Collectors.groupingBy(SubGraphConfigProps::getDomain, LinkedHashMap::new, Collectors.toList()));

        // 预处理：构建意图列表文本 — 供 .st 模板 {intents} 占位符替换（B1+D1: chat-dialog.st 需要）
        String domainIntentList = com.mobileagent.app.i18n.IntentCatalogText
            .plannerIntentList(routingProps.getIntents(), false, false);
        String domainIntentListEn = com.mobileagent.app.i18n.IntentCatalogText
            .plannerIntentList(routingProps.getIntents(), true, false);

        // 预处理：构建 streamable SKILL 意图集合 — 供 StreamingModelInterceptor 判断是否推送流式 CHUNK
        Set<String> streamableIntents = new HashSet<>();
        for (SubGraphConfigProps intent : routingProps.getIntents()) {
            if ("SKILL".equals(intent.getIntentType()) && intent.isStreamable() && intent.getName() != null) {
                streamableIntents.add(intent.getName());
            }
        }
        log.info("[OrchAgentConfig] streamableIntents={}", streamableIntents);

        Map<String, ReactAgent> agents = new LinkedHashMap<>();
        for (AgentDefinition def : props.getAgents()) {
            try {
                List<ToolCallback> allTools = new ArrayList<>();

                // 1. 从 routing.intents 自动推导本域工具
                String domain = def.getDomain();
                if (domain != null && !domain.isEmpty()) {
                    List<SubGraphConfigProps> domainIntents = intentsByDomain.getOrDefault(domain, List.of());
                    // 按 graphBean 去重，保留每个 graphBean 的第一个 intent 信息
                    // SKILL 类型意图不绑定 L2GraphTool（由 StepPreparator 注入 Skill 内容 + ReactAgent 综合）
                    Map<String, SubGraphConfigProps> graphToFirstIntent = new LinkedHashMap<>();
                    for (SubGraphConfigProps intent : domainIntents) {
                        if ("SKILL".equals(intent.getIntentType())) {
                            log.debug("[OrchAgentConfig] Intent '{}' is SKILL type, skipping L2GraphTool derivation", intent.getName());
                            continue;
                        }
                        String gb = intent.getGraphBean();
                        if (gb != null && !gb.isEmpty()) {
                            graphToFirstIntent.putIfAbsent(gb, intent);
                        }
                    }

                    for (Map.Entry<String, SubGraphConfigProps> entry : graphToFirstIntent.entrySet()) {
                        String graphBeanName = entry.getKey();
                        SubGraphConfigProps firstIntent = entry.getValue();
                        CompiledGraph graph;
                        try {
                            graph = applicationContext.getBean(graphBeanName, CompiledGraph.class);
                        } catch (Exception e) {
                            log.warn("[OrchAgentConfig] graphBean '{}' for domain '{}' not found, skipping",
                                graphBeanName, domain);
                            continue;
                        }

                        // tool 名 = intent 名小写 (TRANSFER → transfer, BILL_QUERY → bill_query)
                        String toolName = firstIntent.getName().toLowerCase();
                        String toolDesc = firstIntent.getDescription() != null
                            ? firstIntent.getDescription()
                            : "执行" + domain.toLowerCase() + "操作";

                        allTools.add(new L2GraphTool(graph, graphExecutionEngine, stateAccessor, toolName, toolDesc, sinkRegistry, props, stepTypeResolver));
                        log.info("[OrchAgentConfig] Auto-derived tool: {} → graphBean={} (from routing.intents domain={})",
                            toolName, graphBeanName, domain);
                    }
                }

                // 2. 添加跨域/额外工具（从 orchestration.agents.tools）
                for (OrchestrationProperties.ToolDefinition td : def.getTools()) {
                    String graphBeanName = td.getGraphBean();
                    if (graphBeanName == null || graphBeanName.isEmpty()) {
                        log.warn("[OrchAgentConfig] Extra tool '{}' has no graph-bean, skipping", td.getName());
                        continue;
                    }
                    CompiledGraph graph;
                    try {
                        graph = applicationContext.getBean(graphBeanName, CompiledGraph.class);
                    } catch (Exception e) {
                        log.warn("[OrchAgentConfig] graphBean '{}' for extra tool '{}' not found, skipping",
                            graphBeanName, td.getName());
                        continue;
                    }
                    allTools.add(new L2GraphTool(graph, graphExecutionEngine, stateAccessor, td.getName(), td.getDescription(), sinkRegistry, props, stepTypeResolver));
                    log.info("[OrchAgentConfig] Extra tool: {} → graphBean={}", td.getName(), graphBeanName);
                }

                // 2.5 解析 tool-beans — 从 ApplicationContext 按 bean 名解析 ToolCallback（如 MemoryQueryTool、AskUserTool）
                if (def.getToolBeans() != null) {
                    for (String beanName : def.getToolBeans()) {
                        if (beanName == null || beanName.isEmpty()) continue;
                        try {
                            ToolCallback tool = applicationContext.getBean(beanName, ToolCallback.class);
                            allTools.add(tool);
                            log.info("[OrchAgentConfig] Tool-bean resolved: {} → {}", beanName, tool.getClass().getSimpleName());
                        } catch (Exception e) {
                            log.warn("[OrchAgentConfig] Tool-bean '{}' not found, skipping", beanName);
                        }
                    }
                }

                // 3. 跳过无工具且无 skills 的 agent
                boolean hasSkills = def.getSkills() != null && def.getSkills().getDirectory() != null
                        && !def.getSkills().getDirectory().isEmpty();
                if (allTools.isEmpty() && !hasSkills) {
                    log.warn("[OrchAgentConfig] Agent '{}' (domain='{}') has no tools and no skills — skipping.",
                        def.getName(), domain);
                    continue;
                }

                // 3.5 为 Skill agent 添加 ask_user + execute_script 工具
                if (hasSkills) {
                    allTools.add(new AskUserTool(stateAccessor, sinkRegistry));
                    allTools.add(new ExecuteScriptTool(
                            ScriptProcessSupport.resolveProjectRoot().toString(), toolMetrics));
                    log.info("[OrchAgentConfig] Added AskUserTool + ExecuteScriptTool for Skill agent: {}", def.getName());
                }

                // 4. 构建 hooks 列表
                List<Hook> agentHooks = new ArrayList<>();
                agentHooks.add(progressTraceHook);
                agentHooks.add(new WaitingUserHook());  // BEFORE_MODEL: 检测 WAITING_USER → jump_to=end → 终止 ReactAgent 死循环

                if (hasSkills) {
                    SkillsAgentHook skillsHook = buildSkillsHook(def);
                    agentHooks.add(skillsHook);
                    // ★ 调试：验证 hook tools 是否包含 read_skill
                    List<ToolCallback> hookTools = skillsHook.getTools();
                    log.info("[OrchAgentConfig] SkillsAgentHook added for agent '{}': directory={}, autoReload={}, hookTools={}",
                        def.getName(), def.getSkills().getDirectory(), def.getSkills().isAutoReload(),
                        hookTools.stream().map(t -> t.getToolDefinition().name()).collect(Collectors.joining(", ")));
                    // ★ 调试：验证 SkillRegistry 是否加载了技能
                    log.info("[OrchAgentConfig] SkillsAgentHook skillCount={}, skills={}",
                        skillsHook.getSkillCount(),
                        skillsHook.listSkills().stream().map(m -> m.getName()).collect(Collectors.joining(", ")));
                    // 存入 domainSkillRegistries — StepPreparator 直接读取 SKILL.md fullContent
                    if (domain != null) {
                        domainSkillRegistries.put(domain, skillsHook.getSkillRegistry());
                        log.info("[OrchAgentConfig] Registered SkillRegistry for domain={}: skillCount={}",
                            domain, skillsHook.getSkillCount());
                    }
                }

                // 5. 构建 ReactAgent
                // ★ B1+D1 fix: instruction 从 .st 文件加载 + 替换 {intents}（与 plannerAgent 同模式）
                String agentInstruction;
                String rawInstruction = def.getInstruction();
                if (rawInstruction != null && rawInstruction.endsWith(".st")) {
                    String loaded = com.mobileagent.app.util.TemplateUtils.loadTemplate(rawInstruction);
                    agentInstruction = loaded.replace("{intents}", domainIntentList.toString());
                    log.info("[OrchAgentConfig] Agent '{}' instruction loaded from '{}' with intents injected", def.getName(), rawInstruction);
                } else {
                    agentInstruction = rawInstruction;
                }

                String englishInstruction = def.getInstructionEn();
                if (englishInstruction != null && englishInstruction.endsWith(".st")) {
                    if (!englishInstruction.startsWith("prompts/") || !englishInstruction.endsWith(".en.st"))
                        throw new IllegalArgumentException("Invalid English instruction resource");
                    String id = englishInstruction.substring(8, englishInstruction.length() - 6);
                    englishInstruction = com.mobileagent.app.i18n.PromptTemplateResolver.resolve(id, "en-US");
                } else if (englishInstruction == null && rawInstruction != null && rawInstruction.endsWith(".st")) {
                    englishInstruction = com.mobileagent.app.i18n.PromptTemplateResolver.resolve(
                        rawInstruction.substring(8, rawInstruction.length() - 3), "en-US");
                }
                if (englishInstruction != null) englishInstruction = englishInstruction.replace("{intents}", domainIntentListEn);

                Builder agentBuilder = ReactAgent.builder()
                    .name(def.getName())
                    .model(chatModel)
                    .instruction(agentInstruction)
                    .hooks(agentHooks)
                    // ask_user 使用控制：INTERRUPTED 禁用 + 非 SKILL 禁用；SKILL 禁用 L2 由 L2GraphTool 内部守卫处理
                    // StreamingModelInterceptor：SKILL 模式推送流式 CHUNK，THINK 模式推送流式 THINK
                    // intent 从 request.context（state.data()）派生，无共享可变状态
                    .interceptors(List.of(
                        AgentCancellationInterceptors.model(com.mobileagent.app.i18n.PromptRole.ofAgentName(def.getName()), agentInstruction, englishInstruction),
                        AgentCancellationInterceptors.tool(),
                        new SkillStepToolInterceptor(stepTypeResolver),
                        new StreamingModelInterceptor(sinkRegistry, StreamingMode.SKILL, streamableIntents)
                    ))
                    .outputKey(def.getOutputKey());

                if (!allTools.isEmpty()) {
                    agentBuilder.tools(allTools.toArray(new ToolCallback[0]));
                }

                ReactAgent agent = agentBuilder.build();

                agents.put(def.getName(), agent);
                int autoCount = domain != null && intentsByDomain.containsKey(domain)
                    ? (int) intentsByDomain.get(domain).stream()
                        .map(SubGraphConfigProps::getGraphBean)
                        .filter(Objects::nonNull)
                        .distinct()
                        .count()
                    : 0;
                log.info("[OrchAgentConfig] Created agent: name={} domain={} tools={} ({} auto + {} extra) outputKey={}",
                    def.getName(), domain, allTools.size(), autoCount, allTools.size() - autoCount, def.getOutputKey());

                // ★ 打印 intent→tool 映射关系（调试必备）
                if (domain != null && intentsByDomain.containsKey(domain)) {
                    log.info("[OrchAgentConfig] ── {} intent→tool mapping ──", def.getName());
                    for (SubGraphConfigProps intentCfg : intentsByDomain.get(domain)) {
                        String toolName = "SKILL(no-tool)";
                        if (!"SKILL".equals(intentCfg.getIntentType()) && intentCfg.getGraphBean() != null) {
                            toolName = intentCfg.getName().toLowerCase() + " → " + intentCfg.getGraphBean();
                        }
                        log.info("[OrchAgentConfig]   intent={} type={} → tool={}",
                            intentCfg.getName(), intentCfg.getIntentType(), toolName);
                    }
                }
            } catch (Exception e) {
                log.error("[OrchAgentConfig] Failed to create domain agent: name={}", def.getName(), e);
            }
        }

        log.info("[OrchAgentConfig] Created {} domain agents from yaml config", agents.size());
        return agents;
    }

    // ===== Domain → Agent 映射（供 OrchestrationGraphConfig 使用） =====

    /**
     * 从 orchestration.agents 的 domain 字段自动推导 domain→agentName 映射
     * 替代原来的 orchestration.routing.intents 配置段
     */
    @Bean
    public Map<String, String> domainToAgentMap(OrchestrationProperties props) {
        Map<String, String> mapping = new LinkedHashMap<>();
        for (AgentDefinition def : props.getAgents()) {
            if (def.getDomain() != null && !def.getDomain().isEmpty()) {
                mapping.put(def.getDomain(), def.getName());
            }
        }
        log.info("[OrchAgentConfig] Domain→Agent mapping: {}", mapping);
        return mapping;
    }

    // ===== Skills Hook Builder =====

    /**
     * 构建 SkillsAgentHook — 从 yml 的 skills 配置创建 FileSystemSkillRegistry + SkillsAgentHook。
     *
     * <p>SkillsAgentHook 提供：
     * <ul>
     *   <li>getTools() → [read_skill, search_skills, disable_skill] — ReactAgent LLM 可调用</li>
     *   <li>getModelInterceptors() → [SkillsInterceptor] — 渐进式披露，read_skill 后动态注入 groupedTools</li>
     * </ul>
     *
     * <p>DefaultBuilder 会自动合并 hook tools 和 builder tools，并按名去重。
     * 所以即使 .tools() 为空（纯 Skill agent），read_skill/search_skills/disable_skill 仍然可用。
     */
    private SkillsAgentHook buildSkillsHook(AgentDefinition def) {
        OrchestrationProperties.SkillsConfig skillsConfig = def.getSkills();
        String directory = skillsConfig.getDirectory();

        FileSystemSkillRegistry registry = FileSystemSkillRegistry.builder()
            .projectSkillsDirectory(directory)
            .build();

        return SkillsAgentHook.builder()
            .skillRegistry(new com.mobileagent.app.skill.LocaleAwareSkillRegistry(registry))
            .autoReload(skillsConfig.isAutoReload())
            .build();
    }

    // ===== SummaryAgent =====

    @Bean
    public ReactAgent summaryAgent(@Qualifier("orchModel") ChatModel model) {
        String instruction = com.mobileagent.app.util.TemplateUtils.loadTemplate("prompts/orch-summary.st");
        log.info("[OrchAgentConfig] Summary instruction loaded from prompts/orch-summary.st");
        return ReactAgent.builder()
            .name("summarizeNode")
            .model(model)
            .interceptors(AgentCancellationInterceptors.model(com.mobileagent.app.i18n.PromptRole.USER_VISIBLE, instruction, com.mobileagent.app.i18n.PromptTemplateResolver.resolve("orch-summary", "en-US")), AgentCancellationInterceptors.tool())
            .instruction(instruction)
            .outputKey(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT)
            .build();
    }
}
