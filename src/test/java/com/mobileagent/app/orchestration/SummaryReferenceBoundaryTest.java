package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.state.StateSnapshot;
import com.mobileagent.app.data.ChunkType;
import com.mobileagent.app.execution.CancellableNode;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.orchestration.model.*;
import com.mobileagent.app.router.domain.DomainRouter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.time.Duration;
import java.util.*;
import static com.alibaba.cloud.ai.graph.StateGraph.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Inject only the final model summary. The real public runner must enforce the projection. */
class SummaryReferenceBoundaryTest {
    @ParameterizedTest
    @ValueSource(strings={"Product code FUND-FAKE is held.", "Fund ID ALPHA-GROWTH is held.", "基金代码 FUND-FAKE 已持有。"})
    void explicitAlphabeticProductCodesRequireRecordedEvidence(String summary) throws Exception {
        assertThat(run(state("en-US", summary)).getContent()).contains(ACCOUNT, "Recorded results")
                .doesNotContain("FUND-FAKE", "ALPHA-GROWTH");
    }

    private static final String ACCOUNT = "Total assets CNY328650.00; available balance CNY78650.00.";

    @ParameterizedTest
    @ValueSource(strings={"WP2024-PRO", "wp2024-pro", "WP2024_PRO", "WP2024\u2011PRO", "WP2024PRO",
            "WP-2024-PRIME", "wp-2024-prime", "WP_2024_PRIME", "ZX-UNKNOWN", "zx-unknown", "WL-XNY-JJ"})
    void ungroundedCodesFallBackToActualResultsWithoutRewritingRawSummary(String code) throws Exception {
        var data = state("en-US", "Wealth products (e.g., " + code + ") are held.");
        var raw = data.get(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT);
        var output = run(data);
        assertThat(output.getType()).isEqualTo(ChunkType.COMPLETE);
        assertThat(output.getContent()).contains(ACCOUNT, "Recorded results").doesNotContain(code);
        assertThat(data.get(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT)).isEqualTo(raw);
        assertThat(data.get("operation_name")).isEqualTo("stable_machine_name");
    }

    @ParameterizedTest @ValueSource(strings={"Product code 999999 is held.","Product code AB12 is held.","基金代码999999已持有。"})
    void explicitProductContextRejectsUnknownNumericAndShortCodes(String summary) throws Exception {
        assertThat(run(state("en-US",summary)).getContent()).contains(ACCOUNT,"Recorded results").doesNotContain("999999","AB12");
    }

    @ParameterizedTest @ValueSource(strings={"clean","stale"})
    void realLifecycleSkillResultIsUsedInsteadOfStaleL2Display(String mode) throws Exception {
        var data=state("en-US","Product code WP2024-PRO is held.");
        var step=steps(data).get(0);step.setStepType(StepType.SKILL);step.setDomain("WEALTH");step.setIntent("WEALTH_MARKET_INSIGHT");step.setStatus(StepStatus.RUNNING);
        String actual="Market insight Demo snapshot: CSI 300 gained 2.3%.";
        data.remove(OrchestrationStateKeys.STEP_PUBLIC_RESULTS);
        data.put("wealth_result",new org.springframework.ai.chat.messages.AssistantMessage(actual));
        data.remove(OrchestrationStateKeys.STEP_SUMMARIES);
        data.put(OrchestrationStateKeys.STEP_RESULTS,new HashMap<>());
        if(mode.equals("stale")) data.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT,"Stale other-step Product code WP2024-PRO");
        var resolver=mock(DomainOutputKeyResolver.class);when(resolver.getOutputKey("WEALTH")).thenReturn("wealth_result");
        var manager=new com.mobileagent.app.orchestration.listener.StepLifecycleManager(resolver,
                mock(MemorySessionStateStoreAdapter.class),mock(com.mobileagent.app.orchestration.listener.StepLifecycleEventEmitter.class));
        Map<String,Object> updates=new HashMap<>();manager.markStepCompleted(new OverAllState(data),step,"owned-fixture",updates);
        data.putAll(updates);
        assertThat(run(data).getContent()).contains(actual,"Recorded results").doesNotContain("WP2024-PRO","Stale other-step");
    }

    @Test void actualL2DirectOutputFallbackIsNotTreatedAsMachineSummary() throws Exception {
        var data=state("en-US","Product code WP2024-PRO is held.");
        data.remove(OrchestrationStateKeys.STEP_SUMMARIES);results(data).clear();results(data).put("s-0",ACCOUNT);
        assertThat(run(data).getContent()).contains(ACCOUNT,"Recorded results");
    }

    @Test void completedL2PublicBodySurvivesCleanupOfTransientToolSummaries() throws Exception {
        var data=state("en-US","Recommended WL-XNY-JJ and product code WP2024-PRO.");
        var step=steps(data).get(0);step.setDomain("WEALTH");step.setIntent("WEALTH_RECOMMEND");step.setStatus(StepStatus.RUNNING);
        data.remove(OrchestrationStateKeys.STEP_PUBLIC_RESULTS);
        String shown="Actual recommendation: Code WL-XNY-JJ; New Energy; 5.8%.";
        data.put(OrchestrationStateKeys.STEP_DISPLAY_CONTENT,shown);
        data.put(OrchestrationStateKeys.STEP_SUMMARIES,Map.of("s-0","WEALTH_RECOMMEND: riskLevel=稳健"));
        var resolver=mock(DomainOutputKeyResolver.class);when(resolver.getOutputKey("WEALTH")).thenReturn("wealth_result");
        var manager=new com.mobileagent.app.orchestration.listener.StepLifecycleManager(resolver,
                mock(MemorySessionStateStoreAdapter.class),mock(com.mobileagent.app.orchestration.listener.StepLifecycleEventEmitter.class));
        Map<String,Object> updates=new HashMap<>();manager.markStepCompleted(new OverAllState(data),step,"owned-fixture",updates);
        data.putAll(updates);data.remove(OrchestrationStateKeys.STEP_SUMMARIES);
        assertThat(run(data).getContent()).contains(shown,"Recorded results").doesNotContain("riskLevel", "稳健", "WP2024-PRO");
    }

    @Test void recordedNativeFailureIsRejectedAtTheRealPublicBoundary() throws Exception {
        try(var input=getClass().getResourceAsStream("/i18n/i25-summary-failure.json")) {
            var evidence=new com.fasterxml.jackson.databind.ObjectMapper().readTree(input);
            var data=state("en-US",evidence.get("generated_summary").asText());
            results(data).put("s-0_display",evidence.get("upstream_visible_step_results").asText());
            publicResults(data).put("s-0",evidence.get("upstream_visible_step_results").asText());
            var out=run(data);
            assertThat(out.getContent()).contains("Recorded results", "328650", "CSI 300").doesNotContain("WP2024-PRO");
        }
    }

    @Test void groundedCodeAndFinancialTextPassUnchanged() throws Exception {
        String original="Product WL-XNY-JJ: R5, CNY10000, USD2400 gold, CSI300, 2026-11-03. Medium-low risk; short-term and new-energy.";
        var data=state("en-US", original);
        results(data).put("s-0_display", ACCOUNT+" Product WL-XNY-JJ.");
        publicResults(data).put("s-0",ACCOUNT+" Product WL-XNY-JJ.");
        assertThat(run(data).getContent()).isEqualTo(original);
    }

    @ParameterizedTest
    @ValueSource(strings={
            "Allocation is risk-adjusted, investment-grade, and year-to-date.",
            "Allocation is risk\u2011adjusted, investment\u2011grade, and year\u2011to\u2011date."
    })
    void unlistedOrdinaryCompoundsAreNotProductReferences(String summary) throws Exception {
        assertThat(run(state("en-US", summary)).getContent()).isEqualTo(summary);
    }

    @Test void ordinaryFinancialTextDoesNotNeedAProductSource() throws Exception {
        String text="CNY328650.00 and USD2400 gold; R2, CSI300, 2026-11-03. Medium-low risk; short-term and new-energy, 3-month term.";
        assertThat(run(state("en-US",text)).getContent()).isEqualTo(text);
    }

    @Test void normalizesSourceSeparatorsAndCase() throws Exception {
        var data=state("en-US","Product wl_xny_jj.");
        results(data).put("s-0_display", "Actual product WL-XNY-JJ.");
        publicResults(data).put("s-0","Actual product WL-XNY-JJ.");
        assertThat(run(data).getContent()).isEqualTo("Product wl_xny_jj.");
    }

    @Test void missingDisplayCannotUseMachineOrPendingResultsAsEvidence() throws Exception {
        var data=state("en-US","Product WP2024-PRO.");
        var step=new OrchestrationStep(); step.setStepId("s-1");step.setIntent("WEALTH_INTERPRET");step.setStatus(StepStatus.PENDING);
        data.put(OrchestrationStateKeys.STEPS,List.of(steps(data).get(0),step));
        results(data).put("s-0", "Product WP2024-PRO");
        results(data).put("s-1_display", "Product WP2024-PRO");
        assertThat(run(data).getContent()).contains(ACCOUNT).doesNotContain("WP2024-PRO");
    }

    @ParameterizedTest @ValueSource(strings={"CANCELLED","INTERRUPTED","SKIPPED","RUNNING","PENDING"})
    void nonCompletedResultsDoNotAuthorizeCodes(String status) throws Exception {
        var data=state("en-US","Product WP2024-PRO.");
        steps(data).get(0).setStatus(StepStatus.valueOf(status));
        results(data).put("s-0_display","Product WP2024-PRO.");
        var out=run(data);
        assertThat(out.getType()).isEqualTo(ChunkType.ERROR);
        assertThat(out.getErrorMessage()).doesNotContain("WP2024-PRO");
    }

    @Test void chineseFallbackUsesChineseNoticeAndRecordedChineseResult() throws Exception {
        var data=state("zh-CN","产品WP2024-PRO已持有。");
        results(data).put("s-0_display","账户总资产 CNY328650.00。");
        publicResults(data).put("s-0","账户总资产 CNY328650.00。");
        assertThat(run(data).getContent()).contains("已记录", "账户总资产").doesNotContain("WP2024-PRO");
    }

    @Test void partialMissingResultsAreDisclosed() throws Exception {
        var data=state("en-US","Product WP2024-PRO.");
        var step=new OrchestrationStep();step.setStepId("s-1");step.setStatus(StepStatus.COMPLETED);step.setIntent("WEALTH_MARKET_INSIGHT");
        data.put(OrchestrationStateKeys.STEPS,List.of(steps(data).get(0),step));
        assertThat(run(data).getContent()).contains(ACCOUNT,"Some completed results are unavailable");
    }

    @ParameterizedTest @ValueSource(strings={"TRANSFER","WEALTH_PURCHASE","UNKNOWN_INTENT"})
    void writeOrUnknownPlansKeepTheirOriginalReceipt(String intent) throws Exception {
        var data=state("en-US","Receipt WP2024-PRO ACCEPTED");
        steps(data).get(0).setIntent(intent);
        assertThat(run(data).getContent()).isEqualTo("Receipt WP2024-PRO ACCEPTED");
    }

    @Test void planFailureIsNotTurnedIntoSuccessfulFallback() throws Exception {
        var data=state("en-US","Plan error WP2024-PRO");data.put(OrchestrationStateKeys.ORCH_PLAN_FAILED,true);
        var out=run(data);assertThat(out.getType()).isEqualTo(ChunkType.ERROR);
        assertThat(out.getErrorMessage()).isEqualTo("Plan error WP2024-PRO");
    }

    private Map<String,Object> state(String locale,String summary) {
        var s=new OrchestrationStep();s.setStepId("s-0");s.setStepType(StepType.L2);s.setIntent("BILL_ACCOUNT_QUERY");s.setStatus(StepStatus.COMPLETED);
        var data=new HashMap<String,Object>();data.put(OrchestrationStateKeys.STEPS,List.of(s));
        data.put(OrchestrationStateKeys.STEP_RESULTS,new HashMap<>(Map.of("s-0_display",ACCOUNT)));
        data.put(OrchestrationStateKeys.STEP_PUBLIC_RESULTS,new HashMap<>(Map.of("s-0",ACCOUNT)));
        data.put(OrchestrationStateKeys.STEP_SUMMARIES,Map.of("s-0","available=78650"));
        data.put(OrchestrationStateKeys.TURN_LOCALE,locale);data.put(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT,summary);
        data.put("operation_name","stable_machine_name");return data;
    }
    @SuppressWarnings("unchecked") private Map<String,Object> results(Map<String,Object> data) { return (Map<String,Object>)data.get(OrchestrationStateKeys.STEP_RESULTS); }
    @SuppressWarnings("unchecked") private Map<String,String> publicResults(Map<String,Object> data) { return (Map<String,String>)data.get(OrchestrationStateKeys.STEP_PUBLIC_RESULTS); }
    @SuppressWarnings("unchecked") private List<OrchestrationStep> steps(Map<String,Object> data) { return (List<OrchestrationStep>)data.get(OrchestrationStateKeys.STEPS); }
    private com.mobileagent.app.data.StreamChunk run(Map<String,Object> data) throws Exception {
        var real=new StateGraph(() -> new HashMap<>()).addNode("unused",CancellableNode.node_async(s -> Map.of()))
                .addEdge(START,"unused").addEdge("unused",END).compile();
        var graph=spy(real);var snapshot=mock(StateSnapshot.class);var state=new OverAllState(data);
        Object originalSummary=state.value(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT).orElse(null);
        when(snapshot.state()).thenReturn(state);
        doReturn(snapshot).when(graph).getState(any(RunnableConfig.class));
        doReturn(reactor.core.publisher.Flux.empty()).when(graph).graphResponseStream(anyMap(),any(RunnableConfig.class));
        var scanner=mock(L1InterruptScanner.class);
        when(scanner.scan(anyString(),anyString())).thenReturn(new L1InterruptScanner.L1InterruptScanResult(null,List.of()));
        var runner=new GraphRunner(graph,new StepResultSinkRegistry(),mock(DomainRouter.class),mock(MemorySessionStateStoreAdapter.class),new OrchestrationProperties(),scanner);
        var output=runner.startOrchestration("i25-session","market and balance").blockLast(Duration.ofSeconds(5));
        assertThat(state.value(OrchestrationStateKeys.ORCH_OUTPUT_CONTENT).orElse(null)).isEqualTo(originalSummary);
        return output;
    }
}
