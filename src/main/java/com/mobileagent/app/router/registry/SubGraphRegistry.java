package com.mobileagent.app.router.registry;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.i18n.IntentCatalogText;
import jakarta.annotation.PostConstruct;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 子图注册中心 - 管理所有L2子Graph的意图元数据与Graph Bean绑定
 *
 * 核心职责:
 * - 从 application.yml 加载意图配置 (名称/描述/scope/intentType)
 * - 为每个意图绑定 CompiledGraph Bean (由各 GraphConfig 自注册)
 * - 支持意图组(IntentGroup): 共享前缀关键词的意图集合,用于消歧
 * - 提供模糊匹配与关键词推断
 *
 * 注册流程:
 * 1. @PostConstruct: 从 routing.intents / routing.intent-groups 读取元数据
 * 2. 各 GraphConfig 的 @Bean 方法中调用 bindGraph() 完成Graph绑定 (自注册模式)
 */
@Slf4j
@Component
public class SubGraphRegistry {

    private final SubGraphProperties routingProperties;
    private final Map<String, IntentConfig> registry = new LinkedHashMap<>();
    private final Map<String, IntentGroup> groups = new LinkedHashMap<>();

    public SubGraphRegistry(SubGraphProperties routingProperties) {
        this.routingProperties = routingProperties;
    }

    @Data
    public static class IntentConfig {
        private final String name;
        private final String description;
        private final String paramSchema;
        private final boolean writeOp;
        /** 意图类型: OPERATION / QUERY / CONSULTATION */
        private final String intentType;
        /** 本意图的处理范围描述，供SubGraphRouter判断belongs_to_domain */
        private final String scope;
        private CompiledGraph graph;
        /** 是否为流式Graph — 由GES读取，L0/L1不关心 */
        private boolean streamable;

        public IntentConfig(String name, String description, String paramSchema, boolean writeOp,
                            String intentType, String scope) {
            this.name = name;
            this.description = description;
            this.paramSchema = paramSchema;
            this.writeOp = writeOp;
            this.intentType = intentType;
            this.scope = scope;
        }
    }

    /**
     * 意图组 - 共享同一前缀关键词的意图集合
     * 当用户输入只匹配到组级别但无法区分具体意图时,触发消歧追问
     */
    @Data
    public static class IntentGroup {
        private final String groupId;
        private final String displayName;
        private final List<String> intentNames;
        private final String disambiguationQuestion;
    }

    @PostConstruct
    public void init() {
        // 从 application.yml 读取意图配置并注册(不含graph,graph由各GraphConfig自注册)
        // 只注册有 graph-bean 的 intent（L2 可路由的）；无 graph-bean 的 intent（Skill 类型）由编排层直接读取 yml
        for (SubGraphProperties.SubGraphConfigProps props : routingProperties.getIntents()) {
            if (props.getGraphBean() != null && !props.getGraphBean().isEmpty()) {
                register(props.getName(), props.getDescription(), props.getParamSchema(),
                        props.isWriteOp(), props.getIntentType(), props.getScope());
            } else {
                log.info("[SubGraphRegistry] Skipping non-L2 intent: {} (no graph-bean, consumed by orchestration)", props.getName());
            }
        }

        // 从 application.yml 读取意图组配置并注册
        for (SubGraphProperties.SubGraphGroupProps groupProps : routingProperties.getIntentGroups()) {
            registerGroup(groupProps.getGroupId(), groupProps.getDisplayName(),
                    groupProps.getIntentNames(), groupProps.getDisambiguationQuestion());
        }

        log.info("[SubGraphRegistry] Initialized with {} intents: {}", registry.size(), registry.keySet());
        log.info("[SubGraphRegistry] IntentGroups: {}", groups.keySet());
    }

    public void register(String name, String description, String paramSchema, boolean writeOp,
                          String intentType, String scope) {
        registry.put(name, new IntentConfig(name, description, paramSchema, writeOp, intentType, scope));
    }

    /** 绑定Graph到意图 — 由各GraphConfig在@Bean方法中自注册调用 */
    public void bindGraph(String intentName, CompiledGraph graph, boolean streamable) {
        IntentConfig config = registry.get(intentName);
        if (config != null) {
            config.setGraph(graph);
            config.setStreamable(streamable);
            log.info("[SubGraphRegistry] Bound graph to intent: {} (streamable={})", intentName, streamable);
        } else {
            log.warn("[SubGraphRegistry] Attempted to bind graph to unknown intent: {}", intentName);
        }
    }

    /** 绑定Graph — 默认非流式 */
    public void bindGraph(String intentName, CompiledGraph graph) {
        bindGraph(intentName, graph, false);
    }

    /** GES读取: 意图是否为流式Graph */
    public boolean isStreamable(String intentName) {
        IntentConfig config = registry.get(intentName);
        return config != null && config.isStreamable();
    }

    public CompiledGraph getGraph(String intentName) {
        IntentConfig config = registry.get(intentName);
        return config != null ? config.getGraph() : null;
    }

    public IntentConfig getConfig(String intentName) {
        return registry.get(intentName);
    }

    public Set<String> getIntentNames() {
        return Collections.unmodifiableSet(registry.keySet());
    }

    public boolean hasIntent(String name) {
        return registry.containsKey(name);
    }

    /**
     * 检查意图是否是 Skill-only（在 yml 中定义但无 graph-bean，不在 L1 registry 中）
     * 用于 SubGraphResolver 判断是否需要 REROUTE 到 ORCHESTRATION
     */
    public boolean isSkillOnlyIntent(String name) {
        if (name == null) return false;
        // Not in L1 registry, but defined in yml (check routingProperties)
        if (registry.containsKey(name)) return false; // L2 intent, not skill-only
        for (SubGraphProperties.SubGraphConfigProps props : routingProperties.getIntents()) {
            if (name.equals(props.getName())) {
                // Defined in yml but not in registry → must be skill-only (no graph-bean)
                return true;
            }
        }
        return false;
    }

    // --- 意图组管理 ---

    public void registerGroup(String groupId, String displayName,
                              List<String> intentNames, String disambiguationQuestion) {
        // Filter: only include L2 intents (registered in registry, i.e. have graph-bean)
        // Skill-only intents (not in registry) are invisible to L1 disambiguation
        List<String> l2Intents = intentNames.stream()
                .filter(registry::containsKey)
                .toList();
        if (l2Intents.isEmpty()) {
            log.info("[SubGraphRegistry] Skipping intent group {}: all intents are Skill-only (no L2)", groupId);
            return;
        }
        if (l2Intents.size() < intentNames.size()) {
            List<String> skillOnly = intentNames.stream()
                    .filter(name -> !registry.containsKey(name))
                    .toList();
            log.info("[SubGraphRegistry] Intent group {} has Skill-only intents filtered from L1 disambiguation: {}", groupId, skillOnly);
        }
        groups.put(groupId, new IntentGroup(groupId, displayName, l2Intents, disambiguationQuestion));
        log.debug("[SubGraphRegistry] Registered intent group: {} -> {}", groupId, l2Intents);
    }

    /** 查找意图所属的组(如果该意图属于某个歧义组) */
    public IntentGroup findGroupByIntent(String intentName) {
        if (intentName == null) return null;
        for (IntentGroup group : groups.values()) {
            if (group.getIntentNames().contains(intentName)) {
                return group;
            }
        }
        return null;
    }

    /** 通过组ID查找意图组 */
    public IntentGroup getGroup(String groupId) {
        return groups.get(groupId);
    }

    /** 检查意图名是否是一个组ID(而非具体意图) */
    public boolean isGroupName(String name) {
        return groups.containsKey(name);
    }

    // --- 意图模糊匹配 ---

    /**
     * 生成本领域意图的范围描述(含intentType+scope)，供SubGraphRouter做belongs_to_domain判断
     *
     * 格式: - TRANSFER [OPERATION]: 资金转账操作，将钱转给他人或理财产品等
     */
    public String getDomainIntentScopeDescription(List<String> domainIntentNames) {
        return getDomainIntentScopeDescription(domainIntentNames, false);
    }

    public String getDomainIntentScopeDescription(List<String> domainIntentNames, boolean english) {
        StringBuilder sb = new StringBuilder();
        for (String intentName : domainIntentNames) {
            IntentConfig config = registry.get(intentName);
            if (config != null) {
                sb.append("- ").append(config.getName());
                if (config.getIntentType() != null) {
                    sb.append(" [").append(config.getIntentType()).append("]");
                }
                if (config.getScope() != null) {
                    sb.append(": ").append(english
                        ? IntentCatalogText.scope(config.getName(), config.getScope())
                        : config.getScope());
                }
                sb.append("\n");
            }
        }
        return sb.toString().trim();
    }

    /**
     * 模糊匹配意图 - 当LLM返回的intent不在注册表中时尝试匹配
     * 优先匹配已注册意图名,其次检查组名,最后基于关键词推断
     *
     * @param intent LLM返回的意图名(可能不准确)
     * @param userInput 用户原始输入(用于关键词推断)
     * @return 匹配到的意图名(可能是具体意图、组名、或null)
     */
    public String fuzzyMatchIntent(String intent, String userInput) {
        if (intent == null) return guessIntentFromInput(userInput);
        String upper = intent.toUpperCase().replace("-", "_").replace(" ", "_");
        for (String registeredIntent : registry.keySet()) {
            if (upper.contains(registeredIntent) || registeredIntent.contains(upper)) {
                return registeredIntent;
            }
        }
        // 检查是否匹配到意图组名(如"WEALTH")
        if (groups.containsKey(upper)) {
            return upper; // 返回组名,Controller层后续处理消歧
        }
        // 基于关键词的简单匹配
        if (upper.contains("TRANSFER") || upper.contains("转账")) return "TRANSFER";
        if (upper.contains("BILL") || upper.contains("账单")) return "BILL_QUERY";
        if (upper.contains("WEALTH") || upper.contains("理财")) return "WEALTH";
        // LLM返回UNKNOWN时,从用户输入推断
        return guessIntentFromInput(userInput);
    }

    /**
     * 从用户输入关键词推断意图
     *
     * @param userInput 用户原始输入
     * @return 推断的意图名(可能是具体意图、组名、或null)
     */
    public String guessIntentFromInput(String userInput) {
        if (userInput == null || userInput.isBlank()) {
            return null;
        }
        String text = userInput.toLowerCase();
        // 购买必须先于「理财产品→解读」：用户说「购买理财产品」是下单，不是解读。
        if (containsAny(text, "购买", "买入", "申购", "要买", "想买")) {
            return "WEALTH_PURCHASE";
        }
        if (text.contains("买") && containsAny(text, "金额", "元", "万")
                && !containsAny(text, "有什么", "哪些", "可以买")) {
            return "WEALTH_PURCHASE";
        }
        if (containsAny(text, "转账", "转钱", "汇款", "transfer")) {
            return "TRANSFER";
        }
        if (containsAny(text, "账单", "明细", "消费", "支出", "bill")) {
            return "BILL_QUERY";
        }
        if (containsAny(text, "理财推荐", "理财筛选", "理财咨询")) {
            return "WEALTH_FILTER";
        }
        if (containsAny(text, "理财解读")) {
            return "WEALTH_INTERPRET";
        }
        // 确定性补偿：对比类任务缺产品参数时也应进入 WEALTH_PORTFOLIO_COMPARE 由业务层追问，
        // 不能因槽位为空而回落 CHAT/UNKNOWN。条件=对比词 + 产品对象；排除=板块/大盘/行业/市场级比较
        // （那类属于通用知识/市场分析，仍交 L0）。优先级在购买/转账/账单/解读之后、泛“理财”之前。
        boolean compareSignal = containsAny(text, "对比", "比较", "compare", "comparison");
        boolean productObject = containsAny(text, "理财", "产品", "基金", "两只", "两个",
                "fund", "product", "these", "those", "two");
        boolean marketLevel = containsAny(text, "板块", "大盘", "行业", "市场", "收益最高", "sector", "market");
        if (compareSignal && productObject && !marketLevel) {
            return "WEALTH_PORTFOLIO_COMPARE";
        }
        if (text.contains("理财")) {
            return "WEALTH";
        }
        return null;
    }

    private static boolean containsAny(String text, String... needles) {
        for (String needle : needles) {
            if (text.contains(needle)) {
                return true;
            }
        }
        return false;
    }

    /** 生成LLM可理解的意图列表描述(含组信息) */
    public String getIntentListDescription() {
        return getIntentListDescription(false);
    }

    /**
     * 意图目录描述。中文分支保持原样；英文分支只本地化描述/范围文案与标签，
     * 意图名、参数键、组 ID、前置关系等机器标识不变（F17）。
     */
    public String getIntentListDescription(boolean english) {
        StringBuilder sb = new StringBuilder();
        for (IntentConfig config : registry.values()) {
            if (english) {
                sb.append("- ").append(config.getName())
                  .append(": ").append(IntentCatalogText.description(config.getName(), config.getDescription()))
                  .append(" (parameters: ").append(config.getParamSchema()).append(")");
                if (config.getScope() != null && !config.getScope().isEmpty()) {
                    sb.append(" [scope: ")
                      .append(IntentCatalogText.scope(config.getName(), config.getScope())).append("]");
                }
                sb.append("\n");
                continue;
            }
            sb.append("- ").append(config.getName())
              .append(": ").append(config.getDescription())
              .append(" (参数: ").append(config.getParamSchema()).append(")");
            if (config.getScope() != null && !config.getScope().isEmpty()) {
                sb.append(" [适用场景: ").append(config.getScope()).append("]");
            }
            sb.append("\n");
        }
        if (!groups.isEmpty()) {
            sb.append(english
                ? "\nIntent groups (match at group level when the input is ambiguous; disambiguate):\n"
                : "\n意图组(用户输入模糊时可能匹配到组级别,需要消歧):\n");
            for (IntentGroup group : groups.values()) {
                String displayName = english
                    ? IntentCatalogText.groupDisplayName(group.getGroupId(), group.getDisplayName())
                    : group.getDisplayName();
                sb.append("- ").append(group.getGroupId())
                  .append(" (").append(displayName).append(")")
                  .append(" → ").append(String.join(" / ", group.getIntentNames()))
                  .append("\n");
            }
        }
        return sb.toString().trim();
    }
}
