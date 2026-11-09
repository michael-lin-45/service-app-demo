package com.mobileagent.app.orchestration;

import com.mobileagent.app.orchestration.node.StepInputEnricher;
import org.junit.jupiter.api.Test;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 定向验证：英文会话的编排注入标签必须本地化，中文会话保持原样（F8/F10）。
 */
class OrchestrationLocaleLabelsTest {

    private static final Pattern CJK = Pattern.compile("[\\u3400-\\u9fff\\uf900-\\ufaff]");

    private static int countCjk(String text) {
        Matcher matcher = CJK.matcher(text);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    @Test
    void historyLabelFollowsLocale() {
        assertEquals("[Conversation History]", GraphRunner.historyLabel(true));
        assertEquals("【对话历史】", GraphRunner.historyLabel(false));
    }

    @Test
    void englishStepBoundaryHasNoChineseSkeleton() {
        String text = StepInputEnricher.stepBoundaryText(0, 2, "s-1", "WEALTH_RECOMMEND", true);
        assertTrue(text.startsWith("\n\n[Step Boundary]"));
        assertTrue(text.contains("step 1/2"));
        assertTrue(text.contains("stepId=s-1"));
        assertTrue(text.contains("intent=WEALTH_RECOMMEND"));
        assertTrue(text.contains("Only call tools that match intent WEALTH_RECOMMEND"));
        assertEquals(0, countCjk(text), "英文步骤边界不得含汉字");
    }

    @Test
    void chineseStepBoundaryKeepsOriginalSkeleton() {
        String text = StepInputEnricher.stepBoundaryText(1, 3, "s-2", "BILL_ACCOUNT_QUERY", false);
        assertTrue(text.startsWith("\n\n【步骤边界】"));
        assertTrue(text.contains("第 2/3 步"));
        assertTrue(text.contains("stepId=s-2"));
        assertTrue(text.contains("intent=BILL_ACCOUNT_QUERY"));
        assertTrue(text.contains("只调用与意图 BILL_ACCOUNT_QUERY 匹配的工具"));
    }
}
