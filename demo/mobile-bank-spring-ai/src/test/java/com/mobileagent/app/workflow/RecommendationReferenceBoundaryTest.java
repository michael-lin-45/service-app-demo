package com.mobileagent.app.workflow;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.*;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.i18n.TurnContext;
import com.mobileagent.app.mock.MockBankingService;
import com.mobileagent.app.observability.*;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.*;
import org.springframework.ai.chat.model.*;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import java.time.Duration;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
class RecommendationReferenceBoundaryTest {
 @ParameterizedTest @ValueSource(strings={"RAW_UNKNOWN","RAW_ALPHA","RAW_UNQUERIED","REVOICE_UNKNOWN","REVOICE_ALPHA","NO_TOOL","HISTORY_ONLY","VALID_EN","VALID_ZH"})
 void actualGraphShowsOnlyThisRunsVerifiedProductIdentities(String mode) throws Exception {
  String locale=mode.equals("VALID_ZH")?"zh-CN":"en-US";
  String valid="Verified allocation: WL-XNY-WJ 100%.";
  String generated=switch(mode){case "RAW_UNKNOWN"->"Allocate 40% to Money Market Fund (WL-MMF-01).";case "RAW_ALPHA"->"Allocate 60% to WL-XNY-WJ and 40% to Product code ABC.";case "RAW_UNQUERIED"->"Allocate 40% to product 519066.";default->valid;};
  var extract=mock(ChatModel.class);
  when(extract.call(any(Prompt.class))).thenReturn(answer("{\"riskLevel\":\"稳健\",\"investGoal\":\"短期\"}"));
  var model=mock(ChatModel.class);
  when(model.call(any(Prompt.class))).thenAnswer(c->{Prompt prompt=c.getArgument(0);
   boolean queried=prompt.getInstructions().stream().anyMatch(m->m instanceof ToolResponseMessage);
   if(!mode.equals("NO_TOOL")&&!mode.equals("HISTORY_ONLY")&&!queried)return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall("query-real","function","query_products","{\"riskLevel\":\"稳健\",\"productType\":\"理财\",\"focusArea\":\"新能源\"}"))).build())));
   return answer(generated);
  });
  when(model.stream(any(Prompt.class))).thenAnswer(c->{Prompt prompt=c.getArgument(0);return Flux.just(model.call(prompt));});
  var revoice=mock(ChatModel.class);
  when(revoice.stream(any(Prompt.class))).thenAnswer(call->{
   Prompt prompt=call.getArgument(0);
   assertThat(prompt.getSystemMessage().getText()).startsWith(locale.equals("en-US")?"Repeat the following recommendation exactly":"请将以下理财推荐内容原样输出");
   return mode.equals("REVOICE_ALPHA")?Flux.just(answer("Allocate 60% to WL-XNY-WJ and 40% to Product code ABC.")):mode.equals("REVOICE_UNKNOWN")?Flux.just(answer("UNVERIFIED_PARTIAL_ALLOCATION: "),answer("WL-MMF-01 40%.")):Flux.just(answer(valid));
  });
  var bank=spy(new MockBankingService());
  var registry=new SubGraphRegistry(new SubGraphProperties());registry.register("WEALTH_RECOMMEND","controlled recommendation","{}",false,"CONSULTATION",null);
  var definition=new WealthRecommendGraphConfig(extract,MemorySaver::new,bank,model,ChatClient.create(revoice),new ObjectMapper(),registry,null);
  var graph=definition.wealthRecommendGraph();var engine=new GraphExecutionEngine(registry,mock(ObservabilityMetrics.class),mock(MetricsRegistry.class));
  String session="source-"+mode;var frozen=new TurnContext.Frozen(session,locale,null);TurnContext.open(session,frozen);
  try {
   Object input=mode.equals("HISTORY_ONLY")?List.of(
     AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall("old-query","function","query_products","{}"))).build(),
     ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("old-query","query_products","{\"success\":true,\"content\":\"Code WL-XNY-WJ\",\"verifiedProductCodes\":[\"WL-XNY-WJ\"]}"))).build(),
     new UserMessage("Recommend balanced short-term new-energy products")):"Recommend balanced short-term new-energy products";
   var chunks=engine.executeGraph(graph,"WEALTH_RECOMMEND",new HashMap<>(Map.of("messages",input)),session+"-graph").collectList().block(Duration.ofSeconds(15));
   assertThat(chunks.get(chunks.size()-1).getType()).isEqualTo(ChunkType.COMPLETE);
   String shown=chunks.stream().map(c->c.getContent()==null?"":c.getContent()).collect(java.util.stream.Collectors.joining());
   if(mode.startsWith("VALID")) {
    assertThat(shown).isEqualTo(valid);
    var cards=chunks.get(chunks.size()-1).getCards();
    assertThat(cards).isNotEmpty();
    assertThat(String.valueOf(cards)).contains("WL-XNY-WJ", "buyEnabled=false");
   }
   else {
    assertThat(shown).doesNotContain("WL-MMF-01","519066","40%","60%","Product code ABC","UNVERIFIED_PARTIAL_ALLOCATION");
    if((mode.equals("NO_TOOL")||mode.equals("HISTORY_ONLY"))) {assertThat(shown).containsIgnoringCase("unavailable");verify(bank,never()).wealthFilter(any(),any(),any(),any(String.class));}
    else assertThat(shown).contains(locale.equals("en-US")?"WL-XNY-WJ":"新能源稳健理财");
    if(mode.startsWith("RAW")||mode.equals("NO_TOOL")||mode.equals("HISTORY_ONLY"))verify(revoice,never()).stream(any(Prompt.class));
   }
  } finally {TurnContext.close(session,frozen.turnId());TurnContext.bindCurrent(null);AgentSpanContext.clear();}
 }
 @org.junit.jupiter.api.Test
 void parallelRunsCannotBorrowAnotherRunsActualProductResults() throws Exception {
  var extract=mock(ChatModel.class);when(extract.call(any(Prompt.class))).thenReturn(answer("{\"riskLevel\":\"稳健\",\"investGoal\":\"短期\"}"));
  var model=mock(ChatModel.class);
  java.util.function.Function<Prompt,ChatResponse> provider=prompt->{
   boolean beta=prompt.getInstructions().stream().anyMatch(m->m.getText().contains("beta-request"));
   if(prompt.getInstructions().stream().noneMatch(m->m instanceof ToolResponseMessage)) {
    String arguments=beta?"{\"riskLevel\":\"激进\",\"productType\":\"基金\",\"focusArea\":\"科技\"}":"{\"riskLevel\":\"稳健\",\"productType\":\"理财\",\"focusArea\":\"新能源\"}";
    return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall("parallel-query","function","query_products",arguments))).build())));
   }
   // Both claim beta's fund. Only beta actually queried it.
   return answer("Portfolio: JJ-KJ-CZ 100%.");
  };
  when(model.call(any(Prompt.class))).thenAnswer(c->provider.apply(c.getArgument(0)));
  when(model.stream(any(Prompt.class))).thenAnswer(c->Flux.just(provider.apply(c.getArgument(0))));
  var revoice=mock(ChatModel.class);when(revoice.stream(any(Prompt.class))).thenAnswer(c->{Prompt prompt=c.getArgument(0);return Flux.just(answer(prompt.getUserMessage().getText()));});
  var bank=spy(new MockBankingService());var barrier=new java.util.concurrent.CyclicBarrier(2);
  doAnswer(c->{Object actual=c.callRealMethod();barrier.await(10,java.util.concurrent.TimeUnit.SECONDS);return actual;}).when(bank).wealthFilter(any(),any(),any(),any(String.class));
  var registry=new SubGraphRegistry(new SubGraphProperties());registry.register("WEALTH_RECOMMEND","parallel","{}",false,"CONSULTATION",null);
  var graph=new WealthRecommendGraphConfig(extract,MemorySaver::new,bank,model,ChatClient.create(revoice),new ObjectMapper(),registry,null).wealthRecommendGraph();
  var engine=new GraphExecutionEngine(registry,mock(ObservabilityMetrics.class),mock(MetricsRegistry.class));
  var pool=java.util.concurrent.Executors.newFixedThreadPool(2);
  try {
   var tasks=new ArrayList<java.util.concurrent.Callable<String>>();
   for(String name:List.of("alpha-request","beta-request")) tasks.add(()->{
    var frozen=new TurnContext.Frozen(name,"en-US",null);TurnContext.open(name,frozen);
    try {return engine.executeGraph(graph,"WEALTH_RECOMMEND",new HashMap<>(Map.of("messages",name)),name+"-graph")
      .map(c->c.getType()==ChunkType.CHUNK&&c.getContent()!=null?c.getContent():"").collectList().map(parts->String.join("",parts)).block(Duration.ofSeconds(20));}
    finally {TurnContext.close(name,frozen.turnId());TurnContext.bindCurrent(null);AgentSpanContext.clear();}
   });
   var outputs=pool.invokeAll(tasks);
   assertThat(outputs.get(0).get()).contains("WL-XNY-WJ").doesNotContain("JJ-KJ-CZ");
   assertThat(outputs.get(1).get()).isEqualTo("Portfolio: JJ-KJ-CZ 100%.");
  } finally {pool.shutdownNow();}
 }
 private static ChatResponse answer(String body){return new ChatResponse(List.of(new Generation(new AssistantMessage(body))));}
}
