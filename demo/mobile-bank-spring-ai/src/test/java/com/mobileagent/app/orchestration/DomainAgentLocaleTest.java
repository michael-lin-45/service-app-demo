package com.mobileagent.app.orchestration;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.mobileagent.app.execution.CancellableNode;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.i18n.PromptAssembler;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.orchestration.model.OrchestrationProperties;
import com.mobileagent.app.orchestration.model.StepTypeResolver;
import com.mobileagent.app.orchestration.tool.OrchestrationStateAccessor;
import com.mobileagent.app.data.SubGraphProperties;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.context.ApplicationContext;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

class DomainAgentLocaleTest {
    @org.junit.jupiter.api.Test
    void eachConfiguredAgentReportsItsOwnNameAfterAllAgentsAreBuilt() throws Exception {
        var config = new OrchAgentConfig();
        var properties = new OrchestrationProperties();
        var names = List.of("wealth_agent", "transfer_agent");
        properties.setAgents(names.stream().map(name -> {
            var def = new OrchestrationProperties.AgentDefinition();
            def.setName(name);
            def.setDomain(name.startsWith("wealth") ? "WEALTH" : "TRANSFER");
            def.setInstruction("Controlled instruction");
            def.setOutputKey("answer");
            def.setToolBeans(List.of("controlledTool"));
            return def;
        }).toList());
        var context = mock(ApplicationContext.class);
        var tool = mock(ToolCallback.class);
        when(tool.getToolDefinition()).thenReturn(DefaultToolDefinition.builder().name("controlledTool")
                .description("Controlled unused tool").inputSchema("{}").build());
        when(context.getBean("controlledTool", ToolCallback.class)).thenReturn(tool);
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(call ->
                new ChatResponse(List.of(new Generation(new AssistantMessage("controlled answer")))));
        var agents = config.domainAgents(properties, new SubGraphProperties(), model, context,
                mock(OrchestrationStateAccessor.class), mock(GraphExecutionEngine.class),
                mock(StepResultSinkRegistry.class), new HashMap<>(), mock(StepTypeResolver.class));
        assertThat(agents.keySet()).containsAll(names);
        // The SDK assigns hook names lazily when initializing the graph.
        for (String name : names) {
            agents.get(name).call("Controlled input", RunnableConfig.builder().threadId(name)
                    .addMetadata("_stream_", false).build());
        }
        var checks = names.stream().map(name -> java.util.concurrent.CompletableFuture.runAsync(() -> {
            var hooks = (List<?>) org.springframework.test.util.ReflectionTestUtils.getField(agents.get(name), "hooks");
            var hook = hooks.stream().filter(com.mobileagent.app.orchestration.hook.ProgressTraceHook.class::isInstance)
                    .map(com.mobileagent.app.orchestration.hook.ProgressTraceHook.class::cast).findFirst().orElseThrow();
            var state = hook.beforeAgent(mock(com.alibaba.cloud.ai.graph.OverAllState.class),
                    RunnableConfig.builder().build()).join();
            assertThat(state).containsEntry(com.mobileagent.app.orchestration.model.OrchestrationStateKeys.AGENT_NAME, name);
        })).toList();
        checks.forEach(java.util.concurrent.CompletableFuture::join);
    }


    @ParameterizedTest
    @CsvSource({"wealth_agent,en-US,true,call", "wealth_agent,zh-CN,false,call", "transfer_agent,en-US,false,call",
            "wealth_agent,en-US,true,node", "wealth_agent,zh-CN,false,node", "transfer_agent,en-US,false,node"})
    void actualConfiguredDomainLeafReceivesItsLanguageRole(String name,String locale,boolean responseBlock,String entry) throws Exception {
        var definition = new OrchestrationProperties.AgentDefinition();
        definition.setName(name);definition.setDomain(name.startsWith("wealth")?"WEALTH":"TRANSFER");
        definition.setInstruction("Controlled original system instruction");definition.setOutputKey("answer");
        definition.setToolBeans(List.of("controlledTool"));
        var properties = new OrchestrationProperties();properties.setAgents(List.of(definition));
        var context = mock(ApplicationContext.class);var tool=mock(ToolCallback.class);
        when(tool.getToolDefinition()).thenReturn(DefaultToolDefinition.builder().name("controlledTool")
                .description("Controlled unused tool").inputSchema("{\"type\":\"object\",\"properties\":{}}").build());
        when(context.getBean("controlledTool",ToolCallback.class)).thenReturn(tool);
        var prompts = new ArrayList<Prompt>();var model=mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(call->{prompts.add(call.getArgument(0));
            return new ChatResponse(List.of(new Generation(new AssistantMessage("controlled answer"))));});
        var config = new OrchAgentConfig();
        var agents = config.domainAgents(properties,new SubGraphProperties(),model,context,
                mock(OrchestrationStateAccessor.class),mock(GraphExecutionEngine.class),
                mock(StepResultSinkRegistry.class),new HashMap<>(),mock(StepTypeResolver.class));
        var frozen=new TurnContext.Frozen("domain-"+name+"-"+locale,locale,null);
        try {
            var runnable = RunnableConfig.builder().threadId(frozen.turnId())
                    .addMetadata(CancellableNode.TURN_METADATA,frozen).addMetadata("_stream_",false).build();
            if (entry.equals("node")) {
                new com.alibaba.cloud.ai.graph.StateGraph(() -> new HashMap<>(Map.of(
                        "messages", new com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy(),
                        "answer", new com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy())))
                        .addNode(name, agents.get(name).asNode(true,false))
                        .addEdge(com.alibaba.cloud.ai.graph.StateGraph.START,name)
                        .addEdge(name,com.alibaba.cloud.ai.graph.StateGraph.END).compile()
                        .invoke(Map.of("messages",List.of(new org.springframework.ai.chat.messages.UserMessage("Controlled input"))),runnable);
            } else {
                agents.get(name).call("Controlled input",runnable);
            }
            assertThat(prompts).hasSize(1);
            var system=prompts.get(0).getSystemMessage().getText();
            assertThat(prompts.get(0).getInstructions().stream().map(m -> m.getText()).toList())
                    .anyMatch(text -> text.contains("Controlled original system instruction"));
            assertThat(system.contains(PromptAssembler.RESPONSE_LANGUAGE)).isEqualTo(responseBlock);
            verify(tool,never()).call(any(String.class));
        } finally {TurnContext.bindCurrent(null);}
    }

    @org.junit.jupiter.api.Test
    void actualChatAgentInstructionUsesFrozenLocaleRatherThanRawInput() throws Exception {
        var definition=new OrchestrationProperties.AgentDefinition();definition.setName("chat_agent");definition.setDomain("CLARIFY");
        definition.setInstruction("prompts/chat-dialog.st");definition.setOutputKey("answer");
        var properties=new OrchestrationProperties();properties.setAgents(List.of(definition));
        var prompts=new ArrayList<Prompt>();var model=mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenAnswer(c->{prompts.add(c.getArgument(0));return new ChatResponse(List.of(new Generation(new AssistantMessage("controlled answer"))));});
        var tool=mock(ToolCallback.class);
        when(tool.getToolDefinition()).thenReturn(DefaultToolDefinition.builder().name("controlledTool").description("Unused observer").inputSchema("{\"type\":\"object\",\"properties\":{}}").build());
        var context=mock(ApplicationContext.class);when(context.getBean("controlledTool",ToolCallback.class)).thenReturn(tool);
        definition.setToolBeans(List.of("controlledTool"));
        var factory=new OrchAgentConfig();
        var agent=factory.domainAgents(properties,new SubGraphProperties(),model,context,mock(OrchestrationStateAccessor.class),mock(GraphExecutionEngine.class),mock(StepResultSinkRegistry.class),new HashMap<>(),mock(StepTypeResolver.class)).get("chat_agent");
        for(String locale:List.of("zh-CN","en-US","zh-CN")) {
            var frozen=new TurnContext.Frozen("active-"+locale,locale,null);
            agent.call(locale.equals("en-US")?"中文原始问题":"English raw question",RunnableConfig.builder().threadId(UUID.randomUUID().toString()).addMetadata(CancellableNode.TURN_METADATA,frozen).addMetadata("_stream_",false).build());
        }
        assertThat(prompts).hasSize(3);
        assertThat(prompts.get(0).getInstructions()).anyMatch(m->m.getText().startsWith("你是手机银行的对话澄清助手"));
        assertThat(prompts.get(1).getInstructions()).anyMatch(m->m.getText().startsWith("You are the mobile banking clarification assistant"));
        assertThat(prompts.get(1).getInstructions()).anyMatch(m->m.getText().equals("中文原始问题"));
        assertThat(prompts.get(2).getInstructions()).anyMatch(m->m.getText().startsWith("你是手机银行的对话澄清助手"));
    }
}
