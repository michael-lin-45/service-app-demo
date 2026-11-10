package com.mobileagent.app.data;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 子图配置属性 - 从 application.yml 的 routing 段读取
 *
 * 包含:
 * - intents: 子图配置(名称/描述/scope/intentType)
 * - intent-groups: 子图消歧组(共享关键词的子图集合)
 * - domains: 领域关键词(供L0判断belongs_to_domain)
 *
 * 新增领域时只需修改 yml,不动 Java 代码
 */
@Data
@Component
@ConfigurationProperties(prefix = "routing")
public class SubGraphProperties {

    /** 子图配置列表 */
    private List<SubGraphConfigProps> intents = new ArrayList<>();

    /** 子图消歧组 */
    private List<SubGraphGroupProps> intentGroups = new ArrayList<>();

    /** 领域关键词映射: domain名 → 关键词列表 */
    private Map<String, DomainProps> domains = new LinkedHashMap<>();

    /** L0 deterministic routing rules. */
    private DeterministicProps deterministic = new DeterministicProps();

    @Data
    public static class DeterministicProps {
        private List<String> cancelKeywords = new ArrayList<>();
        private String shortAnswerPattern;
    }

    @Data
    public static class SubGraphConfigProps {
        private String name;
        /** 所属领域 — 用于编排层自动推导 domainAgent 的默认 L2GraphTool */
        private String domain;
        /** 对应的 L2 CompiledGraph Bean 名 — 用于编排层自动绑定默认工具 */
        private String graphBean;
        private String description;
        private String paramSchema;
        private boolean isWriteOp;
        /** 意图类型: OPERATION / QUERY / CONSULTATION / SKILL */
        private String intentType;
        /** SKILL 类型意图对应的 skill 名（与 skills/ 目录下的子目录名一致）— StepPreparator 据此引导 ReactAgent 调用 read_skill */
        private String skillName;
        /** 本意图的处理范围描述，供SubGraphRouter判断belongs_to_domain */
        private String scope;
        /** 前置依赖意图列表 — SKILL 类型意图声明执行前必须完成的其他意图，PlannerAgent 据此展开多步骤计划 */
        private List<String> prerequisites = new ArrayList<>();
        /** 本意图能提供的数据字段列表 — 供 ConditionFieldProviderResolver 反查"条件字段→提供者意图"，
         *  当条件引用了计划中不存在步骤所提供的字段时，自动编排该意图作为前置查询步骤。
         *  只允许声明真实可提供、且同义同范围（同账户、同币种）的字段 */
        private List<String> providesFields = new ArrayList<>();
        /** 本意图能识别、但当前数据源无法提供的字段（如总资产、持仓）—
         *  条件引用这些字段时必须判为不可评估，不得被 provides-fields 的同义别名顶替 */
        private List<String> unavailableFields = new ArrayList<>();
        /** 是否支持流式输出 — 仅 SKILL 类型意图有效。设为 true 时，ReactAgent 的推理过程逐 token 推送到前端 */
        private boolean streamable;
        /** C2 fix: 标记为 clarify-peer 步骤 — 绕过 decompose、触发 REPLANNING/complete 路由、排除出 PENDING 业务步骤计数 */
        private boolean clarifyPeer;
    }

    @Data
    public static class SubGraphGroupProps {
        private String groupId;
        private String displayName;
        private List<String> intentNames = new ArrayList<>();
        private String disambiguationQuestion;
    }

    @Data
    public static class DomainProps {
        /** 领域描述 — 供 PlannerAgent 理解域的全景能力 */
        private String description;
        /** 领域关键词列表 */
        private List<String> keywords = new ArrayList<>();
    }
}
