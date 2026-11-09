package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.*;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.OrchestrationStateKeys;
import com.mobileagent.app.orchestration.node.StepPreparator;
import com.mobileagent.app.orchestration.node.OrchestrationCondition;
import com.mobileagent.app.orchestration.node.OrchestrationSummary;
import com.mobileagent.app.orchestration.listener.OrchestrationLifecycleListener;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.alibaba.cloud.ai.graph.StateGraph.*;

class PlannerNodeExecutionTest {
    @Test void completeProductionGraphActuallyRunsPlannerBeforeRouting() throws Exception {
        var calls = new AtomicInteger();
        var model = mock(ChatModel.class);
        var answer = new ChatResponse(List.of(new Generation(new AssistantMessage("{\"steps\":[]}"))));
        when(model.call(any(Prompt.class))).thenAnswer(ignored -> { calls.incrementAndGet(); return answer; });
        when(model.stream(any(Prompt.class))).thenAnswer(ignored -> { calls.incrementAndGet(); return Flux.just(answer); });
        var planner = new OrchAgentConfig().plannerAgent(model, new SubGraphProperties(), new StepResultSinkRegistry());
        var step = mock(StepPreparator.class);
        when(step.prepareStep(any())).thenReturn(Map.of());
        var condition = mock(OrchestrationCondition.class);
        when(condition.checkAndRoute(any())).thenReturn(Map.of(OrchestrationStateKeys.ORCH_STATUS, "WAITING_USER"));
        var graph = new OrchestrationGraphConfig().orchestrationGraph(step, condition, mock(OrchestrationSummary.class),
                new OrchestrationProperties(), planner, ReactAgent.builder().name("summarizeNode").model(model).build(),
                Map.of(), Map.of(), new OrchestrationLifecycleListener(), new java.util.concurrent.atomic.AtomicReference<>(), new MemorySaver());
        var config = RunnableConfig.builder().threadId(UUID.randomUUID().toString()).build();
        graph.graphResponseStream(Map.of("messages", List.of(new UserMessage("Recommend products and show my balance")),
                OrchestrationStateKeys.ORCH_STATUS, "PLANNING", OrchestrationStateKeys.TURN_LOCALE, "en-US",
                OrchestrationStateKeys.TURN_ID, "planner-turn", OrchestrationStateKeys.PRODUCT_CODE, "TLL-JJ"), config)
                .collectList().block(Duration.ofSeconds(10));
        assertThat(calls).as("production graph entered actual planner model body").hasValue(1);
        assertThat(graph.getState(config).state().value("orch_plan")).isPresent();
    }

    @Test void productionPlannerProducesPlanInsideParentStreamingGraph() throws Exception {
        var calls = new AtomicInteger();
        var model = mock(ChatModel.class);
        var answer = new ChatResponse(List.of(new Generation(new AssistantMessage("{\"steps\":[]}"))));
        when(model.call(any(Prompt.class))).thenAnswer(ignored -> { calls.incrementAndGet(); return answer; });
        when(model.stream(any(Prompt.class))).thenAnswer(ignored -> { calls.incrementAndGet(); return Flux.just(answer); });
        ReactAgent planner = new OrchAgentConfig().plannerAgent(model, new SubGraphProperties(), new StepResultSinkRegistry());
        var graph = new StateGraph(() -> new HashMap<>(Map.of("messages", new ReplaceStrategy(), "orch_plan", new ReplaceStrategy())))
                .addNode("planNode", planner.asNode(true, false)).addEdge(START, "planNode").addEdge("planNode", END)
                .compile(CompileConfig.builder().saverConfig(com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig.builder().register(new MemorySaver()).build()).build());
        var config = RunnableConfig.builder().threadId(UUID.randomUUID().toString()).build();
        graph.graphResponseStream(Map.of("messages", List.of(new UserMessage("Recommend products and show my balance"))), config)
                .collectList().block(Duration.ofSeconds(10));
        assertThat(calls).as("actual model body entered").hasValue(1);
        assertThat(graph.getState(config).state().value("orch_plan")).isPresent();
    }

    @Test void actualConfiguredPlannerReachesModelUnderFrozenEnglish() throws Exception {
        var captured = new ArrayList<Prompt>(); var model=mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(c->{captured.add(c.getArgument(0));return new ChatResponse(List.of(new Generation(new AssistantMessage("{\"steps\":[]}"))));});
        var factory=new OrchAgentConfig();
        var props=new SubGraphProperties();
        var domain=new SubGraphProperties.DomainProps();domain.setDescription("Registered source domain");props.setDomains(Map.of("WEALTH",domain));
        var agent=factory.plannerAgent(model,props,new StepResultSinkRegistry());
        var frozen=new com.mobileagent.app.i18n.TurnContext.Frozen("planner-en","en-US",null);
        var config=RunnableConfig.builder().threadId(UUID.randomUUID().toString()).addMetadata(com.mobileagent.app.execution.CancellableNode.TURN_METADATA,frozen).addMetadata("_stream_",false).build();
        // A normal renderer run records whether whitespace/escaping changes the static prefix.
        var baseline=ReactAgent.builder().name("baseline").instruction(agent.instruction()).model(model).build();
        baseline.call("Controlled input",RunnableConfig.builder().threadId(UUID.randomUUID().toString()).addMetadata("_stream_",false).build());
        String rendered=captured.get(0).getInstructions().stream().filter(m->m instanceof com.alibaba.cloud.ai.graph.serializer.AgentInstructionMessage).findFirst().orElseThrow().getText();
        assertThat(rendered.replace("\r\n","\n")).isEqualTo(agent.instruction().replace("\r\n","\n"));
        captured.clear(); agent.call("Controlled input",config);
        assertThat(captured).hasSize(1);
        assertThat(captured.get(0).getInstructions()).anyMatch(m->m.getText().startsWith("You are a multi-intent execution planner"));
    }
}
