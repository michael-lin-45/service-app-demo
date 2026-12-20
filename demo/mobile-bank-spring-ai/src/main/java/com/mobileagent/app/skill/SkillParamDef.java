package com.mobileagent.app.skill;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Skill参数定义 — 从 SKILL.md frontmatter 的 parameters 段解析
 *
 * <p>SKILL.md 示例:
 * <pre>
 * ---
 * name: wealth-recommend
 * parameters:
 *   - name: riskLevel
 *     required: true
 *     type: enum
 *     enum: [激进, 稳健, 保守]
 *     question: 请问您的风险偏好是什么？(激进/稳健/保守)
 *     extraction_hints:
 *       高风险/进取: 激进
 *       低风险/安全: 保守
 *       中等/平衡: 稳健
 *   - name: investGoal
 *     required: false
 *     type: enum
 *     enum: [短期, 中期, 长期]
 *     question: 请问您的投资期限？
 *     extraction_hints:
 *       几个月/半年: 短期
 *       一两年/1-3年: 中期
 *       长期/3年以上: 长期
 * ---
 * </pre>
 *
 * <h3>字段说明</h3>
 * <ul>
 *   <li>name: 参数名，同时作为 L2 state key 的后缀（如 prefix="wealthRecommend" → key="wealthRecommend_riskLevel"）</li>
 *   <li>required: 是否必填，必填参数缺失时 paramRouter 会路由到对应 askNode</li>
 *   <li>type: 参数类型，目前仅支持 "enum"</li>
 *   <li>enumValues: 合法枚举值列表</li>
 *   <li>question: 追问用户时的提问文本</li>
 *   <li>extractionHints: 提取映射 — key为用户可能说的关键词，value为归一化后的标准值</li>
 *   <li>defaultValue: 可选参数的默认值（required=false 时生效）</li>
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SkillParamDef {

    /** 参数名 (如 riskLevel) */
    private String name;

    /** 是否必填 */
    private boolean required;

    /** 参数类型 (enum / string) */
    private String type;

    /** 枚举合法值 (type=enum 时) */
    private List<String> enumValues;

    /** 追问文本 (required=true 时必须有) */
    private String question;

    /** Optional English display question; internal parameter/enum values are unchanged. */
    private String questionEn;

    /** 提取映射: 用户关键词 → 标准值 */
    private Map<String, String> extractionHints;

    /** 默认值 (required=false 且用户未提及时使用) */
    private String defaultValue;

    /**
     * 生成 L2 state key — prefix + "_" + name
     * 例如: prefix="wealthRecommend", name="riskLevel" → "wealthRecommend_riskLevel"
     */
    public String stateKey(String prefix) {
        return prefix + "_" + name;
    }

    /**
     * 生成 paramRouter 路由名 — ASK_ + SCREAMING_SNAKE_CASE(name)
     * 例如: name="riskLevel" → "ASK_RISK_LEVEL"
     */
    public String routeName() {
        return "ASK_" + name.replaceAll("([a-z])([A-Z])", "$1_$2").toUpperCase();
    }

    /**
     * 生成 askNode 节点名 — ask + PascalCase(name)
     * 例如: name="riskLevel" → "askRiskLevel"
     */
    public String askNodeName() {
        return "ask" + name.substring(0, 1).toUpperCase() + name.substring(1);
    }
}
