package com.bankdemo.jiuwen.workflow;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.*;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.export.*;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.common.CompletableResultCode;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class WorkflowModelIoTest {
 @Test void ordinaryProjectionStripsReasoningAndMasksOnlySensitiveValuesWithoutMutatingModelResponse() throws Exception {
  var original=AssistantMessage.builder().content("账户 622202123456789012 手机 13800138000 密钥 sk-abcdefgh1234")
    .reasoningContent("private-raw").toolCalls(List.of(ToolCall.builder().id("t").name("query_balance").arguments("{}").build())).build();
  Object safe=WorkflowModelIo.ordinaryPayload(Map.of("outputs",original));
  String json=new ObjectMapper().writeValueAsString(safe);
  assertThat(json).contains("query_balance","[REDACTED_KEY]","138****8000")
    .doesNotContain("private-raw","reasoning_content","reasoningContent","13800138000","622202123456789012","sk-abcdefgh1234");
  assertThat(original.getReasoningContent()).isEqualTo("private-raw");
  assertThat(String.valueOf(original.getContent())).contains("13800138000");
 }
 @Test void governedIoPreservesSystemHistoryToolAndCurrentUserMessages() {
  var values=new ArrayList<SpanData>();
  SpanExporter exporter=new SpanExporter() {
   public CompletableResultCode export(Collection<SpanData> spans){values.addAll(spans);return CompletableResultCode.ofSuccess();}
   public CompletableResultCode flush(){return CompletableResultCode.ofSuccess();}
   public CompletableResultCode shutdown(){return CompletableResultCode.ofSuccess();}
  };
  var provider=SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build();
  var span=provider.get("test").spanBuilder("model").startSpan();
  Object input=WorkflowModelIo.ordinaryPayload(Map.of("messages",List.of(
    new SystemMessage("system rules"),new UserMessage("previous input"),
    AssistantMessage.builder().content("previous reply").reasoningContent("private-history").build(),
    new UserMessage("What's my balance?"))));
  WorkflowModelIo.write(span,"ai.io.prompt",input);
  span.end();
  String text=values.get(0).getAttributes().get(io.opentelemetry.api.common.AttributeKey.stringKey("ai.io.prompt"));
  assertThat(text).contains("[SYSTEM] system rules","[USER] previous input","[ASSISTANT] previous reply","[USER] What's my balance?")
    .doesNotContain("private-history","sha256:");
  provider.close();
 }
 @Test void unsupportedPayloadDoesNotInterruptTheBusiness() {
  assertThat(WorkflowModelIo.ordinaryPayload(null)).isNull();
  WorkflowModelIo.write(io.opentelemetry.api.trace.Span.getInvalid(),"ai.io.prompt",Map.of("unexpected","value"));
 }
}
