package com.mobileagent.app.i18n;
import com.mobileagent.app.router.domain.DomainRouter;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.observability.ObservabilityMetrics;
import com.mobileagent.app.data.SubGraphProperties;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.prompt.Prompt;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class ActivePromptLocaleTest {
 @Test void realRouterSelectsFromFrozenAndNeverFromInputLanguage() {
  var prompts=new ArrayList<Prompt>();var model=mock(ChatModel.class);
  when(model.call(any(Prompt.class))).thenAnswer(c->{prompts.add(c.getArgument(0));return new ChatResponse(List.of(new Generation(new AssistantMessage("{\"domain\":\"CHAT\",\"unsupported_feature\":null}"))));});
  var router=new DomainRouter(ChatClient.create(model),mock(MemorySessionStateStoreAdapter.class),mock(ObservabilityMetrics.class),new SubGraphProperties(),new ObjectMapper(),10,5,mock(CompiledGraph.class));
  try {
   for(String locale:List.of("zh-CN","en-US","zh-CN")) {
    TurnContext.bindCurrent(new TurnContext.Frozen("probe-"+locale,locale,null));
    assertThat(router.route("probe",locale.equals("en-US")?"不含领域词的普通消息":"An unclassified message",Set.of()).domain()).isEqualTo("CHAT");
   }
   assertThat(prompts).hasSize(3);
   assertThat(prompts.get(0).getSystemMessage().getText()).startsWith("你是手机银行领域路由器");
   assertThat(prompts.get(1).getSystemMessage().getText()).startsWith("You are the mobile banking domain router");
   assertThat(prompts.get(2).getSystemMessage().getText()).isEqualTo(prompts.get(0).getSystemMessage().getText());
   assertThat(prompts.get(1).getUserMessage().getText()).isEqualTo("不含领域词的普通消息");
  } finally {TurnContext.bindCurrent(null);}
 }

 @Test void screenshotIntentAndContextEntrypointsUseEnglishWhileKeepingHistoryAndJson() {
  var prompts=new ArrayList<Prompt>();var model=mock(ChatModel.class);
  when(model.call(any(Prompt.class))).thenAnswer(c->{Prompt p=c.getArgument(0);prompts.add(p);
   String body=p.getSystemMessage().getText().startsWith("You are the intent classifier")
    ? "{\"intent_name\":\"WEALTH_FILTER\",\"rewritten_input\":\"原始问题\",\"belongs_to_domain\":true,\"is_ambiguous\":false,\"candidate_intents\":[]}"
    : "{\"route_type\":\"FOLLOW\"}";
   return new ChatResponse(List.of(new Generation(new AssistantMessage(body))));});
  var registry=mock(com.mobileagent.app.router.registry.SubGraphRegistry.class);
  when(registry.getIntentListDescription()).thenReturn("WEALTH_FILTER: registered scope");
  var context=new com.mobileagent.app.router.subgraph.ContextRouter(ChatClient.create(model),registry,new ObjectMapper());
  var intent=new com.mobileagent.app.router.subgraph.SubGraphRouter(ChatClient.create(model),registry,new ObjectMapper());
  try {
   TurnContext.bindCurrent(new TurnContext.Frozen("screenshot", "en-US",null));
   var history=List.<Message>of(new AssistantMessage("历史原文保持不动"));
   var phase=context.route("screenshot","原始问题","WEALTH_FILTER",true,"prompts/l1-context-rules.st","WEALTH",history,"原始追问");
   assertThat(phase.getRouteType()).isEqualTo("FOLLOW");
   var resolved=intent.rewriteAndIdentify("screenshot","原始问题",phase,"WEALTH_FILTER","source state",null,"prompts/l1-intention-rules.st",history,"WEALTH_FILTER: registered scope");
   assertThat(resolved.getIntentName()).isEqualTo("WEALTH_FILTER");
   assertThat(resolved.getRewrittenInput()).isEqualTo("原始问题");
   assertThat(prompts).hasSize(2);
   assertThat(prompts.get(0).getSystemMessage().getText()).startsWith("You are the mobile banking intent context router").contains("原始追问");
   assertThat(prompts.get(1).getSystemMessage().getText()).startsWith("You are the intent classifier");
   for(var p:prompts) {
    assertThat(p.getInstructions()).anyMatch(m->m.getText().equals("历史原文保持不动"));
    assertThat(p.getUserMessage().getText()).isEqualTo("原始问题");
   }
  } finally {TurnContext.bindCurrent(null);}
 }
 @Test void fixedResourceRegistryRejectsPathsAndNeverFallsBackOnMissingResource() {
  assertThatThrownBy(()->PromptTemplateResolver.resolve("../../secret","en-US")).isInstanceOf(IllegalArgumentException.class);
  assertThatThrownBy(()->PromptTemplateResolver.current("/arbitrary")).isInstanceOf(IllegalStateException.class);
  String chinese=PromptTemplateResolver.resolve("orch-summary","zh-CN");
  String english=PromptTemplateResolver.resolve("orch-summary","en-US");
  assertThat(chinese).startsWith("你是");assertThat(english).startsWith("You summarize");
  assertThat(PromptTemplateResolver.resolve("orch-summary","invalid")).isEqualTo(chinese);
  assertThat(PromptTemplateResolver.resolve("orch-summary","en-US")).isEqualTo(english);
 }
 @Test void chineseSummaryKeepsRunValuesAndCodesWhileEnglishTemplateStaysFrozen() {
  String chinese=PromptTemplateResolver.resolve("orch-summary","zh-CN");
  String english=PromptTemplateResolver.resolve("orch-summary","en-US");
  assertThat(chinese).contains("【数值原样】").contains("【代码原样】").contains("万元");
  assertThat(english).doesNotContain("数值原样").doesNotContain("代码原样").doesNotContain("万元");
  assertThat(english).contains("Never invent facts");
 }
}
