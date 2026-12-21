package com.bankdemo.jiuwen.result.meter;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletableFuture;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.sdk.resources.Resource;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class GenAiModelMeterTest {
    @Test void originalFastIntentSyntheticSyncAndStreamRemainUnmeasuredAndRealFallbackHasOneSample() throws Exception {
        try(var f=new Fixture()) {
            Model bridge=new com.openjiuwen.agents.intent.fast.FastIntentModelBridge(f.model);
            Model observed=NativeModelMeterObservation.actualProvider(bridge,f.owner.recorder());
            var reply=observed.invoke(com.openjiuwen.agents.intent.fast.OwnedFastIntentMessages.synthetic(), ModelInvokeOptions.builder().build()).toCompletableFuture().join();
            assertThat(reply.getToolCalls()).hasSize(1);assertThat(f.count()).isZero();
            var chunks=observed.stream(com.openjiuwen.agents.intent.fast.OwnedFastIntentMessages.synthetic(), ModelInvokeOptions.builder().build());
            while(chunks.hasNext())chunks.next();
            ((AutoCloseable)chunks).close();assertThat(f.count()).isZero();assertThat(f.requests).hasValue(0);
            assertThat(f.invoke(observed).getContentAsString()).isEqualTo("original body");
            assertThat(f.requests).hasValue(1);assertThat(f.count()).isEqualTo(1);
        }
    }
    @Test void originalSelectionBridgePreservesTheRealProviderBoundary() throws Exception {
        try(var f=new Fixture()) {
            Model bridge=com.openjiuwen.agents.intent.deepagent.OwnedSelectionBridge.wrap(f.model);
            assertThat(f.invoke(NativeModelMeterObservation.actualProvider(bridge,f.owner.recorder())).getContentAsString())
                    .isEqualTo("original body");
            assertThat(f.requests).hasValue(1);assertThat(f.count()).isEqualTo(1);
        }
    }
    @Test void realSyncAndStreamEofExportExactlyOnceWithCanonicalScopeSecondsAndNoGlobalMutation() throws Exception {
        var global = GlobalOpenTelemetry.get();
        try (var fixture = new Fixture()) {
            Model model = NativeModelMeterObservation.actualProvider(fixture.model, fixture.owner.recorder());
            assertThat(fixture.invoke(model).getContentAsString()).isEqualTo("original body");
            assertThat(fixture.count()).isEqualTo(1);
            var stream = model.stream(fixture.messages(), ModelInvokeOptions.builder().build());
            assertThat(fixture.requests).hasValue(2);
            assertThat(fixture.count()).as("creation alone is not terminal consumption").isEqualTo(1);
            StringBuilder body = new StringBuilder();
            while (stream.hasNext()) body.append(stream.next().getContentAsString());
            assertThat(body.toString()).isEqualTo("original stream");
            ((AutoCloseable)stream).close(); ((AutoCloseable)stream).close();
            var payload = fixture.flush();
            var resource = payload.getResourceMetrics(0);
            assertThat(resource.getScopeMetricsList().stream().filter(scope ->
                    GenAiModelMeter.SCOPE.equals(scope.getScope().getName())).toList()).singleElement().satisfies(scope -> {
                assertThat(scope.getScope().getName()).isEqualTo(GenAiModelMeter.SCOPE);
                assertThat(scope.getMetricsList()).extracting(metric -> metric.getName())
                        .containsExactlyInAnyOrder(GenAiModelMeter.DURATION, GenAiModelMeter.FIRST_OUTPUT);
                assertThat(scope.getMetricsList()).filteredOn(m -> GenAiModelMeter.FIRST_OUTPUT.equals(m.getName()))
                        .singleElement().satisfies(metric -> {
                            assertThat(metric.getUnit()).isEqualTo("s");
                            // A synchronous full response has no first stream chunk.
                            assertThat(metric.getHistogram().getDataPointsList()).singleElement()
                                    .satisfies(point -> {
                                        assertThat(point.getCount()).isOne();
                                        assertThat(point.getAttributesList()).anyMatch(a ->
                                                a.getKey().equals("streaming") && a.getValue().getBoolValue());
                                    });
                        });
                assertThat(scope.getMetricsList()).filteredOn(m -> GenAiModelMeter.DURATION.equals(m.getName()))
                        .singleElement().satisfies(metric -> {
                    assertThat(metric.getName()).isEqualTo(GenAiModelMeter.DURATION);
                    assertThat(metric.getUnit()).isEqualTo("s");
                    assertThat(metric.getHistogram().getDataPointsList()).singleElement().satisfies(point -> {
                        assertThat(point.getCount()).isEqualTo(2);
                        assertThat(point.getSum()).isGreaterThan(0);
                        assertThat(point.getExplicitBoundsList()).containsExactly(
                                .005,.01,.025,.05,.1,.2,.5,1.0,2.0,5.0,10.0,30.0,60.0);
                        assertThat(point.getAttributesList()).hasSize(2).allSatisfy(attribute ->
                                assertThat(attribute.getKey()).isIn("gen_ai.operation.name","gen_ai.request.model"));
                        assertThat(point.getAttributesList()).anySatisfy(attribute -> {
                            assertThat(attribute.getKey()).isEqualTo("gen_ai.request.model");
                            assertThat(attribute.getValue().getStringValue()).isEqualTo("owned-model");
                        });
                    });
                });
            });
            assertThat(resource.getResource().getAttributesList()).anySatisfy(attribute -> {
                assertThat(attribute.getKey()).isEqualTo("system_key");
                assertThat(attribute.getValue().getStringValue()).isEqualTo("mobile-bank-jiuwen-java");
            });
            assertThat(GlobalOpenTelemetry.get()).isSameAs(global);
        }
    }

    @Test void nestedDecoratorsCannotDoubleCountTheSameProviderDispatch() throws Exception {
        try (var f = new Fixture()) {
            Model inner=NativeModelMeterObservation.actualProvider(f.model,f.owner.recorder());
            Model outer=NativeModelMeterObservation.actualProvider(inner,f.owner.recorder());
            assertThat(f.invoke(outer).getContentAsString()).isEqualTo("original body");
            assertThat(f.requests).hasValue(1);assertThat(f.count()).isEqualTo(1);
        }
    }

    @Test void syntheticSubclassDoesNotReachTheProviderOrProduceZeroOrDuration() throws Exception {
        try (var f = new Fixture()) {
            Model synthetic=new Model(f.model.getModelClientConfig(),f.model.getModelConfig()) {
                @Override public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
                    return CompletableFuture.completedFuture(AssistantMessage.builder().content("synthetic body").build());
                }
            };
            Model observed=NativeModelMeterObservation.actualProvider(synthetic,f.owner.recorder());
            assertThat(f.invoke(observed).getContentAsString()).isEqualTo("synthetic body");
            assertThat(f.requests).hasValue(0);assertThat(f.count()).isZero();
        }
    }

    @Test void realHttpErrorPreservesFailureAndProducesOnlyOneDuration() throws Exception {
        try (var f = new Fixture()) {
            f.status.set(500);Model observed=NativeModelMeterObservation.actualProvider(f.model,f.owner.recorder());
            assertThatThrownBy(()->f.invoke(observed)).isInstanceOf(Exception.class);
            assertThat(f.requests).hasValue(1);assertThat(f.count()).isEqualTo(1);
        }
    }

    @Test void earlyStreamCloseFinishesOnlyOnceWithoutClaimingBusinessCompletion() throws Exception {
        try (var f = new Fixture()) {
            Model observed=NativeModelMeterObservation.actualProvider(f.model,f.owner.recorder());
            var iterator=observed.stream(f.messages(), ModelInvokeOptions.builder().build());
            assertThat(f.count()).isZero();
            ((AutoCloseable)iterator).close();((AutoCloseable)iterator).close();
            assertThat(f.requests).hasValue(1);assertThat(f.count()).isEqualTo(1);
        }
    }
    @Test void realMalformedSseErrorAndLaterCloseProduceOnlyOneTerminalSample() throws Exception {
        try(var f=new Fixture()) {
            f.malformedSse.set(true);
            Model observed=NativeModelMeterObservation.actualProvider(f.model,f.owner.recorder());
            var iterator=observed.stream(f.messages(), ModelInvokeOptions.builder().build());
            assertThatThrownBy(iterator::hasNext).isInstanceOf(RuntimeException.class);
            ((AutoCloseable)iterator).close();((AutoCloseable)iterator).close();
            assertThat(f.requests).hasValue(1);assertThat(f.count()).isEqualTo(1);
        }
    }

    @Test void sourceVersionAndDuplicateModelOwnershipAreRejectedBeforeSdkCreation() {
        var env = new StandardEnvironment();
        assertThatThrownBy(()->GenAiModelMeter.configured(env)).hasMessage("GENAI_SOURCE_VERSION_INVALID");
        env.getPropertySources().addFirst(new MapPropertySource("owned",Map.of(
                "bank.genai-metrics.source-version","GENAI_MODEL_V1","bank.native-execution-meter.enabled","true",
                "bank.native-model-observation.enabled","true")));
        assertThatThrownBy(()->GenAiModelMeter.configured(env)).hasMessage("GENAI_DUPLICATE_MODEL_OWNER");
    }

    static final class Fixture implements AutoCloseable {
        static final AtomicInteger fixtureIds=new AtomicInteger();
        final int fixtureId=fixtureIds.incrementAndGet();
        final AtomicInteger exports=new AtomicInteger();
        final HttpServer server;
        final AtomicInteger requests=new AtomicInteger();
        final AtomicInteger status=new AtomicInteger(200);
        final java.util.concurrent.atomic.AtomicBoolean malformedSse=new java.util.concurrent.atomic.AtomicBoolean();
        final LinkedBlockingQueue<byte[]> payloads=new LinkedBlockingQueue<>();
        final GenAiModelMeter owner;
        final Model model;
        Fixture() throws Exception {
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/v1/metrics",exchange->{
                byte[] raw=exchange.getRequestBody().readAllBytes();payloads.add(raw);
                String evidence=System.getProperty("bank.genai.evidence-dir");
                if(evidence!=null) {
                    var file=java.nio.file.Path.of(evidence).resolve(fixtureId+"-"+exports.incrementAndGet()+".pb");
                    java.nio.file.Files.write(file,raw,java.nio.file.StandardOpenOption.CREATE_NEW);
                }
                exchange.getResponseHeaders().set("Content-Type","application/x-protobuf");
                exchange.sendResponseHeaders(200,-1);exchange.close();
            });
            server.createContext("/v1/chat/completions",exchange->{
                String input=new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);
                requests.incrementAndGet();
                boolean stream=input.contains("\"stream\":true");
                String response=stream ? "data: {\"choices\":[{\"delta\":{\"content\":\"original stream\"}}]}\n\ndata: [DONE]\n\n"
                        : "{\"choices\":[{\"message\":{\"content\":\"original body\"}}]}";
                if(stream && malformedSse.get())response="data: not-json\n\ndata: [DONE]\n\n";
                byte[] bytes=response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type",stream?"text/event-stream":"application/json");
                exchange.sendResponseHeaders(status.get(),bytes.length);
                try(var output=exchange.getResponseBody()){output.write(bytes);}finally{exchange.close();}
            });
            server.start();String base="http://127.0.0.1:"+server.getAddress().getPort()+"/v1";
            owner=new GenAiModelMeter(OwnedSdkNativeMeterSource.genAiOtlp(base+"/metrics",
                    Resource.create(Attributes.builder().put("service.name","balance-agent")
                            .put("system_key","mobile-bank-jiuwen-java").put("producer.id","owned-genai").build()),
                    Duration.ofHours(1),Duration.ofSeconds(30),Duration.ofSeconds(3),Map.of()));
            model=new Model(ModelClientConfig.builder().clientProvider("OpenAI").apiKey("unused-test-key")
                    .apiBase(base).maxRetries(0).timeout(5).build(),ModelRequestConfig.builder().modelName("owned-model").build());
        }
        List<BaseMessage> messages(){return List.of(new UserMessage("owned input"));}
        AssistantMessage invoke(Model target)throws Exception {
            return target.invoke(messages(), ModelInvokeOptions.builder().build()).toCompletableFuture().join();
        }
        ExportMetricsServiceRequest flush()throws Exception {
            payloads.clear();assertThat(owner.forceFlush().join(5,TimeUnit.SECONDS).isSuccess()).isTrue();
            byte[] bytes=payloads.poll(1,TimeUnit.SECONDS);
            return bytes==null?ExportMetricsServiceRequest.getDefaultInstance():ExportMetricsServiceRequest.parseFrom(bytes);
        }
        long count()throws Exception {
            return flush().getResourceMetricsList().stream().flatMap(r->r.getScopeMetricsList().stream())
                    .filter(s->GenAiModelMeter.SCOPE.equals(s.getScope().getName()))
                    .flatMap(s->s.getMetricsList().stream()).filter(m->GenAiModelMeter.DURATION.equals(m.getName()))
                    .flatMap(m->m.getHistogram().getDataPointsList().stream())
                    .mapToLong(p->p.getCount()).sum();
        }
        @Override public void close(){try{owner.close();}finally{server.stop(0);}}
    }
}
