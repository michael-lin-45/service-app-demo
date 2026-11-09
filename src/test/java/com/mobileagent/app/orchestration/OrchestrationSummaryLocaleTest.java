package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.node.OrchestrationSummary;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.messages.UserMessage;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class OrchestrationSummaryLocaleTest {
    @org.junit.jupiter.api.Test void englishSummaryRequestFrameworkDoesNotForceChineseOutput() {
        var state=new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE,"en-US",
                OrchestrationStateKeys.ORIGINAL_REQUEST,"Show my balance",OrchestrationStateKeys.STEP_RESULTS,
                Map.of("s-0","BILL_ACCOUNT_QUERY: total=328650.00","s-0_display","Total assets: CNY 328650.00")));
        var updates=new OrchestrationSummary().buildSummaryPrompt(state);
        String prompt=((UserMessage)((List<?>)updates.get("messages")).get(0)).getText();
        assertThat(prompt).contains("Summarize actual execution results","Recorded step results","Reply in English")
                .doesNotContain("请汇总","用户原始请求","请用简洁自然的语言");
    }
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"en-US", "zh-CN"})
    void actualNoMatchAndAlternativeResultIsAvailableWithoutMutatingMachineState(String locale) {
        String shown = "No dedicated new-energy product matches. A broader alternative is WLB-WJ.";
        var results = new LinkedHashMap<String,Object>(Map.of("s-0", "WEALTH_RECOMMEND: riskLevel=稳健",
                "s-0_display", shown));
        var state = new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE, locale,
                OrchestrationStateKeys.STEP_RESULTS, results));
        var original = new LinkedHashMap<>(results);
        var updates = new OrchestrationSummary().buildSummaryPrompt(state);
        String prompt = ((UserMessage)((List<?>)updates.get("messages")).get(0)).getText();
        if (locale.equals("en-US")) assertThat(prompt).contains(shown);
        assertThat(results).containsExactlyEntriesOf(original);
        assertThat(results.get("s-0")).isEqualTo("WEALTH_RECOMMEND: riskLevel=稳健");
    }
    @ParameterizedTest
    @CsvSource({"激进,Aggressive", "稳健,Balanced", "保守,Conservative"})
    void knownMachineRiskIsProjectedOnlyForEnglishSummary(String canonical, String english) {
        for (String locale : List.of("en-US", "zh-CN")) {
            String original = "WEALTH_RECOMMEND: riskLevel=" + canonical;
            Map<String,Object> results = new LinkedHashMap<>(Map.of("s-0", original));
            var state = new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE, locale,
                    OrchestrationStateKeys.STEP_RESULTS, results));
            var updates = new OrchestrationSummary().buildSummaryPrompt(state);
            String prompt = ((UserMessage)((List<?>)updates.get("messages")).get(0)).getText();
            assertThat(prompt).contains("WEALTH_RECOMMEND: riskLevel=" + (locale.equals("en-US") ? english : canonical));
            if (locale.equals("en-US")) assertThat(prompt).doesNotContain(original);
            assertThat(results).containsExactlyEntriesOf(Map.of("s-0",original));
            assertThat(state.data().get(OrchestrationStateKeys.STEP_RESULTS)).isEqualTo(results);
        }
    }

    @org.junit.jupiter.api.Test void englishSummaryUsesActualDisplayCurrencyWithoutChangingMachineResults() {
        var results = new LinkedHashMap<String,Object>(Map.of("s-1", "BILL_ACCOUNT_QUERY: total=328650.00",
                "s-1_display", "Total assets: CNY 328650.00; Available balance: CNY 78650.00."));
        var original = new LinkedHashMap<>(results);
        var state = new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE, "en-US", OrchestrationStateKeys.STEP_RESULTS, results));
        var updates = new OrchestrationSummary().buildSummaryPrompt(state);
        String prompt = ((UserMessage)((List<?>)updates.get("messages")).get(0)).getText();
        assertThat(prompt).contains("Total assets: CNY 328650.00", "Available balance: CNY 78650.00", "Keep recorded currency codes");
        assertThat(results).containsExactlyEntriesOf(original);
    }

    @ParameterizedTest
    @CsvSource({"CUSTOM: riskLevel=稳健", "WEALTH_RECOMMEND: riskLevel=自定义", "用户原话：稳健"})
    void unknownOrQuotedContentIsPreserved(String original) {
        var state = new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE, "en-US",
                OrchestrationStateKeys.STEP_RESULTS, Map.of("s-0",original)));
        var updates = new OrchestrationSummary().buildSummaryPrompt(state);
        assertThat(((UserMessage)((List<?>)updates.get("messages")).get(0)).getText()).contains(original);
    }
}
