/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.fastintent;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.deepagent.IntentDeepAgentBinder;
import com.openjiuwen.agents.intent.fast.FastIntentConfig;
import com.openjiuwen.agents.intent.fast.FastIntentBinding;
import com.openjiuwen.agents.intent.fast.FastIntentDeepAgentBinder;
import com.openjiuwen.agents.intent.initializer.DefaultIntentInitializer;
import com.openjiuwen.agents.intent.model.AgentCardInput;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.spi.IntentMatcher;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.example.fastintent.matcher.BusinessMessageProjector;
import com.openjiuwen.example.fastintent.matcher.ExternalIntentIdMapping;
import com.openjiuwen.example.fastintent.matcher.VersatileIntentEventExtractor;
import com.openjiuwen.example.fastintent.matcher.VersatileIntentWorkflowClient;
import com.openjiuwen.example.fastintent.matcher.VersatileWorkflowIntentMatcher;
import com.openjiuwen.example.fastintent.mock.DemoSlowModel;
import com.openjiuwen.example.fastintent.mock.DemoTaskCountRecognizer;
import com.openjiuwen.example.fastintent.runtime.FastIntentInvocationBindingRail;
import com.openjiuwen.example.fastintent.runtime.FastIntentJiuwenCoreAgentHandler;
import com.openjiuwen.example.fastintent.runtime.PlanResultA2AEnabledServeOrchestrator;
import com.openjiuwen.example.fastintent.runtime.RecordingRemoteAgentCaller;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.rails.TaskPlanningRail;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.tools.FileTodoStorage;
import com.openjiuwen.harness.tools.TodoItem;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.ext.external.A2ADelegateRail;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.A2AEnabledServeOrchestrator;

import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Explicit assembly: no change to Runtime auto-configuration or legacy installation.
 *
 * @since 0.1.1
 */
public final class DemoAssembly implements AutoCloseable {
    static final String SYSTEM_PROMPT = """
            你是银行业务统一入口。单一业务目标必须先调用 intent_match，不能自行选择下游工具。
            包含多个业务目标的请求必须先调用 todo_create 创建完整计划，不得在计划创建前调用 intent_match。
            创建计划后，每次只执行当前 in_progress 任务，并为该任务单独调用一次 intent_match。
            当前任务的 semantic 只能描述这个 in_progress 任务，不能包含已完成或尚未开始任务的名称、关键词、结果或摘要。
            intent_match 会在同一次调用中完成下游 Agent 执行。下游任务完成后，立即调用 todo_modify：将当前任务标为
            completed、写入结果摘要，并把下一任务标为 in_progress；所有任务完成后再汇总回答。
            账号、金额、银行卡选择等业务参数必须由下游工作流按自己的阶段询问和校验。你不能自行询问或收集这些参数，
            也不能用自然语言问题替代 intent_match。下游要求用户补充信息时会中断当前工具调用；用户回答后由原工具调用恢复，
            不得新建 intent_match、重新创建计划、重复已完成任务或跳过未完成任务。
            """;

    /**
     * Model used for slow-path task planning and execution.
     */
    public final Model model;

    /**
     * Deterministic task-count recognizer used by the demo.
     */
    public final DemoTaskCountRecognizer recognizer = new DemoTaskCountRecognizer();

    /**
     * A2A caller that records downstream calls for scenario verification.
     */
    public final RecordingRemoteAgentCaller remote;

    /**
     * DeepAgent configured with planning and fast-intent routing.
     */
    public final DeepAgent agent;

    /**
     * Rail that maintains the slow-path task plan across interruptions.
     */
    public final TaskPlanningRail taskPlanningRail;

    /**
     * Runtime handler that attaches trusted fast-intent invocation evidence.
     */
    public final FastIntentJiuwenCoreAgentHandler handler;

    /**
     * Runtime orchestrator that dispatches A2A calls and presents completed steps.
     */
    public final A2AEnabledServeOrchestrator orchestrator;

    public DemoAssembly(boolean enabled, VersatileIntentWorkflowClient client, Map<String, java.net.URI> endpoints) {
        this(enabled, client, endpoints, "意图返回", Map.of("BALANCE", "a2a:balance-agent:balance", "TRANSFER",
                "a2a:transfer-agent:transfer", "HOTEL", "a2a:hotel-agent:hotel"), 12, 2000, new DemoSlowModel(), 12,
                600D, testWorkspace());
    }

    public DemoAssembly(boolean enabled, VersatileIntentWorkflowClient client, Map<String, java.net.URI> endpoints,
            String resultNode, Map<String, String> intentMapping, int maxMessages, int maxChars) {
        this(enabled, client, endpoints, resultNode, intentMapping, maxMessages, maxChars, new DemoSlowModel(), 12,
                600D, testWorkspace());
    }

    public DemoAssembly(boolean enabled, VersatileIntentWorkflowClient client, Map<String, java.net.URI> endpoints,
            String resultNode, Map<String, String> intentMapping, int maxMessages, int maxChars, Model model,
            int maxIterations, double completionTimeout, String workspacePath) {
        this.model = Objects.requireNonNull(model, "model");
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        List<AgentCardInput> cards = new ArrayList<>();
        for (String name : List.of("balance", "transfer", "hotel")) {
            AgentCard card = AgentCard.builder().name(name).description(name + " demo").version("1.0")
                    .capabilities(new AgentCapabilities(true, false, false, null))
                    .defaultInputModes(List.of("text/plain")).defaultOutputModes(List.of("text/plain"))
                    .skills(List.of(new AgentSkill(name, name, name, List.of("demo"), List.of(name), null, null, null)))
                    .supportedInterfaces(List
                            .of(new AgentInterface("JSONRPC", endpoints.get(name + "-agent").toString(), null, "1.0")))
                    .build();
            registry.register(name + "-agent", card);
            cards.add(new AgentCardInput(card, name + "-agent"));
        }
        remote = new RecordingRemoteAgentCaller(
                new com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient(registry));
        IntentMatcher matcher = new VersatileWorkflowIntentMatcher(client,
                new VersatileIntentEventExtractor(resultNode), new ExternalIntentIdMapping(intentMapping),
                new BusinessMessageProjector(maxMessages, maxChars));
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer(new DefaultIntentInitializer()).matcher(matcher).build();
        suite.replaceCatalog(new IntentCatalogInput(cards, List.of(), null));
        taskPlanningRail = new TaskPlanningRail();
        DeepAgentConfig config = DeepAgentConfig.builder().systemPrompt(SYSTEM_PROMPT).model(model).enableTaskLoop(true)
                .enableTaskPlanning(true).maxIterations(maxIterations).completionTimeout(completionTimeout)
                .workspacePath(workspacePath).rails(List.of(new IntentOnlyToolVisibilityRail(), taskPlanningRail,
                        new PlannedIntentSemanticRail(taskPlanningRail)))
                .build();
        com.openjiuwen.core.singleagent.schema.AgentCard agentCard = com.openjiuwen.core.singleagent.schema.AgentCard
                .builder().id("fast-intent-demo-" + UUID.randomUUID()).name("FastIntentDemo")
                .description("Fast intent and planned fallback demo").build();
        Workspace workspace = Workspace.builder().rootPath(workspacePath).language("zh-CN").build();
        agent = HarnessFactory.createDeepAgent(agentCard, config, workspace);
        // Initialize the shared demo agent before accepting concurrent first requests.
        agent.ensureInitialized();
        agent.getAgent().registerRail(new A2ADelegateRail(registry));
        IntentDeepAgentBinder legacy = new IntentDeepAgentBinder();
        legacy.bind(agent, suite);
        if (enabled) {
            agent.getAgent().getAbilityManager().add(ToolCard.builder().id("a2a_delegate").name("a2a_delegate")
                    .description("Internal Runtime dispatch").inputParams(Map.of()).build());
            agent.getAgent().registerRail(new FastIntentInvocationBindingRail());
            FastIntentBinding binding = new FastIntentBinding(suite, FastIntentConfig.defaults(), model, recognizer,
                    matcher);
            new FastIntentDeepAgentBinder(legacy).bind(agent, binding);
        }
        handler = new FastIntentJiuwenCoreAgentHandler(agent, enabled, "fast-intent:");
        orchestrator = new PlanResultA2AEnabledServeOrchestrator(handler, new InMemoryTaskStore(), remote,
                new ActiveStreamRegistry(), "fast-intent-demo", 4, 32, 10, taskPlanningRail);
    }

    /**
     * Returns mock model invocation count, or -1 for a real model.
     *
     * @return mock model invocation count, or -1 when using a real model
     */
    public int modelCalls() {
        return model instanceof DemoSlowModel demoModel ? demoModel.calls() : -1;
    }

    /**
     * Loads the persisted task plan for the supplied session.
     *
     * @param sessionId session identifier whose persisted plan is loaded
     * @return persisted todo items for the session
     */
    public List<TodoItem> loadTodos(String sessionId) {
        try {
            return new FileTodoStorage(agent.getWorkspace().root().resolve(".todo")).load(sessionId);
        } catch (java.io.IOException exception) {
            throw new IllegalStateException("Cannot load demo task plan", exception);
        }
    }

    private static String testWorkspace() {
        return "target/fast-intent-test-workspaces/" + UUID.randomUUID();
    }

    /**
     * Closes the resources owned by this component.
     */
    public void close() {
        remote.close();
        agent.close();
    }
}
