package com.mobileagent.app.workflow;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.JumpTo;
import com.mobileagent.app.tools.ExecuteScriptStatefulTool;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class L2QuestionHookCompletionTest {
    @Test void actualConfirmationToolStopsTheAgentBeforeAnotherModelCall() throws Exception {
        var script = mock(ScriptExecutor.class);
        var result = mock(ScriptExecutor.ScriptResult.class);
        when(result.isSuccess()).thenReturn(true);
        when(result.getData()).thenReturn(Map.of("confirmed", true, "confirmationId", "CFM-controlled"));
        when(result.getStateUpdates()).thenReturn(Map.of("fundPurchase.confirmed", true, "fundPurchase.confirmationId", "CFM-controlled"));
        when(script.execute(anyString(), any(String[].class))).thenReturn(result);
        var calls = new AtomicInteger(); var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(ignored -> {
            assertThat(calls.incrementAndGet()).as("no model iteration after structured confirmation").isEqualTo(1);
            var call = new AssistantMessage.ToolCall("verify", "function", "execute_script_stateful",
                    "{\"command\":\"python scripts/wealth/FUND_PURCHASE/fund_purchase.py --action verify_confirm --confirmed true\"}");
            return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").toolCalls(List.of(call)).build())));
        });
        var agent = ReactAgent.builder().name("confirmationSkill").model(model)
                .tools(new ExecuteScriptStatefulTool(script))
                .hooks(new L2QuestionHook("fundPurchase.confirmed")).build();
        var output = agent.invoke(Map.of("messages", List.of(new UserMessage("confirmed details"))),
                RunnableConfig.builder().threadId("confirm-completion").addMetadata("_stream_", false).build());
        assertThat(output.orElseThrow().value("fundPurchase.confirmed")).contains(true);
        assertThat(calls).hasValue(1);
        verify(script, times(1)).execute(anyString(), any(String[].class));
    }

    @Test void defaultQuestionHookDoesNotAcquirePurchaseSpecificCompletionSemantics() {
        var state = new OverAllState(Map.of("fundPurchase.confirmed", true));
        assertThat(new L2QuestionHook().beforeModel(state, RunnableConfig.builder().build()).join()).isEmpty();
    }

    @Test void onlyAnActualBooleanCompletionStopsTheConfiguredHook() {
        var hook = new L2QuestionHook("fundPurchase.confirmed");
        for (var values : List.of(Map.<String, Object>of(), Map.<String, Object>of("fundPurchase.confirmed", false),
                Map.<String, Object>of("fundPurchase.confirmed", "true")))
            assertThat(hook.beforeModel(new OverAllState(values), RunnableConfig.builder().build()).join()).isEmpty();
        assertThat(hook.beforeModel(new OverAllState(Map.of("_question", "Please confirm")), RunnableConfig.builder().build()).join())
                .containsEntry("jump_to", JumpTo.end);
    }

    @Test void completionHookDoesNotGrantValidationOrBypassTheExistingGate() {
        var state = new OverAllState(Map.of("fundPurchase.confirmed", true, "fundPurchase.validated", false));
        assertThat(new L2QuestionHook("fundPurchase.confirmed").beforeModel(state, RunnableConfig.builder().build()).join())
                .containsEntry("jump_to", JumpTo.end);
        assertThat(state.value("fundPurchase.validated")).contains(false);
        assertThat(WealthPurchaseGraphConfig.confirmationNext(true, false)).isEqualTo("NEED_CONFIRM");
    }
}
