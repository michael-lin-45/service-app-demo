package com.mobileagent.app.orchestration.node.condition;

/**
 * Condition type classification — determines evaluation strategy.
 *
 * <p>Classification examines the condition string ONLY, never stepResults.
 * This prevents semantic conditions from being hijacked by numbers in results.
 *
 * <ul>
 *   <li>NUMERIC — has comparison operator + numeric threshold + field name (e.g., "收入>10000")</li>
 *   <li>SEMANTIC — natural language condition without numeric comparison (e.g., "如果发了工资")</li>
 *   <li>COMPOUND — multiple sub-conditions joined by conjunctions (e.g., "余额>50000且发了工资")</li>
 * </ul>
 *
 * <p>Status conditions ("如果到账了"/"如果成功") are classified as SEMANTIC —
 * the LLM template already handles status judgment internally.
 */
public enum ConditionType {
    /** Numeric comparison: field + operator + threshold (e.g., "收入>10000", "余额>=5万") */
    NUMERIC,
    /** Semantic/natural language: no numeric comparison (e.g., "如果发了工资", "余额够的话") */
    SEMANTIC,
    /** Compound: multiple sub-conditions with conjunctions (e.g., "余额>50000且发了工资") */
    COMPOUND
}
