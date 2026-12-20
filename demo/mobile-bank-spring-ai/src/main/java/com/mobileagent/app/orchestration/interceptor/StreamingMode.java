package com.mobileagent.app.orchestration.interceptor;

/**
 * 流式输出模式 — StreamingModelInterceptor 的行为分支轴
 *
 * <ul>
 *   <li>{@link #SKILL} — streamable SKILL agent 的最终文本输出。
 *       过滤 tool-call 轮次（只推非 tool-call 的 AssistantMessage），
 *       推送 CHUNK 类型，不自动推 done（由 OrchestrationCondition 推 streamingDone）。</li>
 *   <li>{@link #THINK} — PlannerAgent 的 LLM 思考过程。
 *       无 tool-call 过滤（PlannerAgent 无工具），
 *       推送 THINK 类型，模型调用完成后自动推 thinkingDone（单轮，无 ReactAgent 循环）。</li>
 * </ul>
 */
public enum StreamingMode {
    SKILL,
    THINK
}
