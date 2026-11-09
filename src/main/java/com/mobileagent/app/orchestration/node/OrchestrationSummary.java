package com.mobileagent.app.orchestration.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.model.OrchestrationStep;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.model.StepFinder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * Summary helper — builds the final summary from all step results.
 * Provides the data that SummaryAgent will use to generate a user-facing summary.
 */
@Slf4j
@Component
public class OrchestrationSummary {

    /**
     * Build summary context from orchestration state for SummaryAgent.
     * This provides the data that SummaryAgent will use to generate a user-facing summary.
     *
     * @param state Current OverAllState containing all step results
     * @return Map with "messages" containing the summary prompt
     */
    public Map<String, Object> buildSummaryPrompt(OverAllState state) {
        boolean english = com.mobileagent.app.i18n.AppLocale.isEnglish(
                state.<String>value(OrchestrationStateKeys.TURN_LOCALE).orElse("zh-CN"));
        String originalRequest = (String) state.value(OrchestrationStateKeys.ORIGINAL_REQUEST).orElse("");
        @SuppressWarnings("unchecked")
        List<Object> stepsRaw = (List<Object>) state.value(OrchestrationStateKeys.STEPS).orElse(List.of());

        StringBuilder sb = new StringBuilder();
        sb.append(english ? "Summarize actual execution results for this multi-intent request:\n\n" : "请汇总以下多意图请求的执行结果：\n\n");
        sb.append(english ? "Original user request: " : "用户原始请求：").append(originalRequest).append("\n\n");

        for (OrchestrationStep step : StepFinder.stream(stepsRaw).toList()) {
            sb.append(String.format(english ? "Step %d [%s-%s]: %s -> status: %s" : "步骤%d [%s-%s]: %s → 状态: %s",
                step.getIndex(),
                step.getDomain(),
                step.getIntent(),
                step.getDescription(),
                step.getStatus()));
            if (step.getCancelReason() != null) {
                sb.append(english ? " (Reason: " : " (原因: ").append(step.getCancelReason()).append(")");
            }
            // For SKIPPED steps with condition, explain why they were skipped
            if (step.getStatus() == com.mobileagent.app.orchestration.model.StepStatus.SKIPPED
                    && step.getCondition() != null && !step.getCondition().isEmpty()) {
                sb.append(english ? " (Skipped because the user's condition [" : " (跳过原因: 用户设定的条件「")
                  .append(step.getCondition())
                  .append(english ? "] was not met. Report that actual reason; do not invent permissions or system restrictions.)"
                          : "」未满足，因此未执行此步骤。必须如实告知用户是因为该条件未满足，不得编造其他理由如权限不足、系统限制等)");
            }
            // For PENDING steps, explicitly mark as NOT executed to prevent LLM hallucination
            if (step.getStatus() == com.mobileagent.app.orchestration.model.StepStatus.PENDING
                    || step.getStatus() == com.mobileagent.app.orchestration.model.StepStatus.INTERRUPTED) {
                sb.append(english ? " NOT EXECUTED: no result exists. Do not invent a completed outcome."
                        : " ⚠️此步骤未执行，没有产生任何结果，不得编造执行结果");
            }
            sb.append("\n");
        }

        // Append step result summaries for completed steps
        @SuppressWarnings("unchecked")
        Map<String, Object> stepResults = (Map<String, Object>) state.value(OrchestrationStateKeys.STEP_RESULTS).orElse(Map.of());
        if (!stepResults.isEmpty()) {
            List<String> resultSummaries = new ArrayList<>();
            for (Map.Entry<String, Object> entry : stepResults.entrySet()) {
                String key = entry.getKey();
                // Only include stepId-keyed summaries (structured output, not _display variants)
                if (key.startsWith("s-") && !key.endsWith("_display")) {
                    Object val = entry.getValue();
                    if (val != null) {
                        String text = val instanceof String s ? s : val.toString();
                        // The paired display result contains the actual recorded currency, labels and product codes.
                        // Chinese must use it too: the machine summary may omit the returned products entirely,
                        // which previously left the Chinese summary with no product code to cite.
                        // This is a prompt projection; condition evaluation keeps the machine result.
                        Object display = stepResults.get(key + "_display");
                        if (display instanceof String shown && !shown.isBlank()) text = shown;
                        if (!text.isEmpty()) {
                            resultSummaries.add(key + ": " + displaySummary(text, english));
                        }
                    }
                }
            }
            if (!resultSummaries.isEmpty()) {
                sb.append(english ? "\nRecorded step results:\n" : "\n各步骤执行结果：\n");
                for (String s : resultSummaries) {
                    sb.append("- ").append(s).append("\n");
                }
            }
        }

        sb.append(english ? "\nReply in English with 3-5 concise sentences summarizing only the actual results. "
                + "The original request is a goal, not evidence. Preserve no-match findings, alternatives and unmet requirements. "
                + "A completed step does not mean all requested constraints were met. When a recommendation contains product codes, "
                + "cite at least one actual code. Never describe a broad alternative as a dedicated theme match."
                : "\n请用简洁自然的语言向用户汇报执行结果。\n原始请求描述的是目标，不是结果证据。必须保留实际结果中的无匹配、替代方案和未满足条件；"
                + "步骤完成不等于原要求全部满足。推荐结果有产品代码时，至少引用一个实际推荐代码，"
                + "不得将更宽范围的替代产品说成已匹配原主题。金额、余额、份额等数值必须保留本次工具实返的原始写法"
                + "（如 328650.00、78650.00），不得改写为“32.87万元”“7.87万元”等约数；确需换算单位时必须同时保留原值。");
        if (english) {
            sb.append("\nKeep recorded currency codes for account and transaction amounts. "
                    + "Never replace CNY with a dollar sign or USD. Product-card demo symbols do not change account currency.");
        }

        log.info("[OrchestrationSummary.buildSummaryPrompt] Summary prompt:\n{}", sb.toString());

        return Map.of("messages", List.of(new UserMessage(sb.toString())));
    }
    /** Project only a known machine-generated summary; never mutate state or guess custom text. */
    static String displaySummary(String text, boolean english) {
        if (!english) return text;
        return switch (text) {
            case "WEALTH_RECOMMEND: riskLevel=激进" -> "WEALTH_RECOMMEND: riskLevel=Aggressive";
            case "WEALTH_RECOMMEND: riskLevel=稳健" -> "WEALTH_RECOMMEND: riskLevel=Balanced";
            case "WEALTH_RECOMMEND: riskLevel=保守" -> "WEALTH_RECOMMEND: riskLevel=Conservative";
            case "WEALTH_RISK_ASSESSMENT: riskLevel=激进" -> "WEALTH_RISK_ASSESSMENT: riskLevel=Aggressive";
            case "WEALTH_RISK_ASSESSMENT: riskLevel=稳健" -> "WEALTH_RISK_ASSESSMENT: riskLevel=Balanced";
            case "WEALTH_RISK_ASSESSMENT: riskLevel=保守" -> "WEALTH_RISK_ASSESSMENT: riskLevel=Conservative";
            case "WEALTH_RISK_ASSESSMENT: riskLevel=平衡" -> "WEALTH_RISK_ASSESSMENT: riskLevel=Balanced";
            case "WEALTH_RISK_ASSESSMENT: riskLevel=进取" -> "WEALTH_RISK_ASSESSMENT: riskLevel=Aggressive";
            default -> text;
        };
    }

}
