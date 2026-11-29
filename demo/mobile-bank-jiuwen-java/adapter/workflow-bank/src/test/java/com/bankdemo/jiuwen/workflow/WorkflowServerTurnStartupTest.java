package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.*;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.session.*;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.resources.Resource;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Spring owner/config/injection components only. No real bank Controller construction or service startup. */
class WorkflowServerTurnStartupTest {
    @TempDir Path temp;
    MockEnvironment on(){return new MockEnvironment()
            .withProperty(WorkflowServerTurnMetricsOwner.ENABLED,"true")
            .withProperty("workflow.bank.input-execution.observation-enabled","true")
            .withProperty("workflow.bank.server-turn-metrics.endpoint","http://component.invalid/v1/metrics");}
    NativeMeterSource fake(boolean recording,AtomicInteger closes){return new NativeMeterSource(){
        public io.opentelemetry.api.metrics.Meter meter(){return OpenTelemetry.noop().getMeter("component-lifecycle");}
        public boolean recordingEnabled(){return recording;}
        public boolean exporting(){return false;}
        public void close(){closes.incrementAndGet();}
    };}
    @Test void defaultOffSkipsBadConfigAndAllSourceClockConstruction(){
        var calls=new AtomicInteger();var env=new MockEnvironment().withProperty("workflow.bank.server-turn-metrics.interval-ms","invalid");
        try(var owner=WorkflowServerTurnMetricsConfiguration.configured(env,(e,r,i,f,t,h)->{calls.incrementAndGet();throw new AssertionError();})){
            assertThat(owner.enabled()).isFalse();assertThat(owner.readiness().state()).isEqualTo("DISABLED");
            owner.businessStarted().admit(null,null,null).terminal(WorkflowServerTurnMetricsOwner.Terminal.COMPLETED);
            assertThat(calls.get()).isZero();
        }
        var clock=new AtomicInteger();
        try(var owner=WorkflowServerTurnMetricsOwner.create(false,()->{throw new AssertionError();},()->{clock.incrementAndGet();throw new AssertionError();})){
            owner.businessStarted();assertThat(clock.get()).isZero();
        }
    }
    @Test void enabledConfigMaterializesOneFixedResourceSourceAndNoFirstExportClaim(){
        var calls=new AtomicInteger();var closes=new AtomicInteger();
        try(var owner=WorkflowServerTurnMetricsConfiguration.configured(on(),(e,r,i,f,t,h)->{
            calls.incrementAndGet();assertThat(e).isEqualTo("http://component.invalid/v1/metrics");
            assertThat(r.getAttributes().asMap()).hasSize(3);
            assertThat(i).isEqualTo(Duration.ofSeconds(10));assertThat(f).isEqualTo(Duration.ofSeconds(30));
            assertThat(t).isEqualTo(Duration.ofSeconds(5));assertThat(h).isEmpty();return fake(true,closes);
        })){
            assertThat(calls.get()).isOne();assertThat(owner.readiness().recording()).isTrue();
            assertThat(owner.readiness().exporting()).isFalse();assertThat(owner.readiness().state()).isEqualTo("WAITING_FIRST_EXPORT");
            owner.close();owner.close();assertThat(closes.get()).isOne();
        }
    }
    @Test void missingOwnedProfileWrongResourceSourceAndIntervalRejectBeforeFactory(){
        var calls=new AtomicInteger();
        for(var env:List.of(on().withProperty("workflow.bank.input-execution.observation-enabled","false"),
                on().withProperty("workflow.bank.server-turn-metrics.system-key","foreign"),
                on().withProperty("workflow.bank.server-turn-metrics.producer-id","foreign"),
                on().withProperty("workflow.bank.server-turn-metrics.source-version","SDK_QUERY_HTTP_TURN_V1"),
                on().withProperty("workflow.bank.server-turn-metrics.interval-ms","1"))){
            assertThatThrownBy(()->WorkflowServerTurnMetricsConfiguration.configured(env,(e,r,i,f,t,h)->{calls.incrementAndGet();return null;}))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(calls.get()).isZero();
    }
    @Test void nonRecordingSourceFailsAtStartupAndIsClosedBeforeClockOrMeter(){
        var closes=new AtomicInteger();var clock=new AtomicInteger();
        NativeMeterSource source=new NativeMeterSource(){
            public io.opentelemetry.api.metrics.Meter meter(){throw new AssertionError("meter before recording check");}
            public boolean recordingEnabled(){return false;}public boolean exporting(){return false;}
            public void close(){closes.incrementAndGet();}
        };
        assertThatThrownBy(()->WorkflowServerTurnMetricsOwner.create(true,()->source,()->{clock.incrementAndGet();return 1;}))
                .isInstanceOf(IllegalStateException.class).hasMessage("WORKFLOW_SERVER_TURN_RECORDING_REQUIRED");
        assertThat(closes.get()).isOne();assertThat(clock.get()).isZero();
    }
    @Test void springCreatesOneActualFactoryOwnerAndInjectsRealControllerBindingOnce()throws Exception{
        int before=NoNetworkHttpSenderProvider.created.get();
        boolean fixtureSenderSelected = NoNetworkHttpSenderProvider.class.getName().equals(
                System.getProperty("io.opentelemetry.sdk.common.export.HttpSenderProvider"));
        SessionEventTransport transport=(id,producer,body)->{throw new AssertionError("no Session transport");};
        try(var outbox=new SessionEventOutbox(temp.resolve("startup.db"),WorkflowServerTurnMetricsOwner.PRODUCER,transport,Clock.systemUTC(),Duration.ZERO,Duration.ZERO)){
            var factory=InputTurnBoundaryFactory.ownedInputV1(WorkflowServerTurnMetricsOwner.SYSTEM,WorkflowServerTurnMetricsOwner.PRODUCER,outbox,Clock.systemUTC());
            // Only exercise actual setter injection; do not construct bank tools/pipelines or pretend E2E startup.
            var controller=mock(WorkflowBankChatController.class,CALLS_REAL_METHODS);
            doNothing().when(controller).shutdownTracer();
            ReflectionTestUtils.setField(controller,"executionMode","deterministic");
            ReflectionTestUtils.setField(controller,"inputExecutionObservationEnabled",true);
            ReflectionTestUtils.setField(controller,"inputFactory",factory);
            try(var context=new AnnotationConfigApplicationContext()){
                context.setEnvironment(on());context.register(WorkflowServerTurnMetricsConfiguration.class);
                context.registerBean("controllerBindingFixture",WorkflowBankChatController.class,()->controller,definition->definition.setDestroyMethodName(""));
                context.refresh();
                var owner=context.getBean(WorkflowServerTurnMetricsOwner.class);
                assertThat(context.getBean(WorkflowServerTurnMetricsOwner.class)).isSameAs(owner);
                assertThat(ReflectionTestUtils.getField(controller,"serverTurnMetrics")).isSameAs(owner);
                if (fixtureSenderSelected) {
                    assertThat(NoNetworkHttpSenderProvider.created.get()-before).isOne();
                }
                assertThat(owner.readiness().recording()).isTrue();assertThat(owner.readiness().state()).isEqualTo("WAITING_FIRST_EXPORT");
                verify(controller,times(1)).bindServerTurnMetrics(owner);
                assertThatThrownBy(()->controller.bindServerTurnMetrics(owner)).isInstanceOf(IllegalStateException.class);
            }
        }
    }
    @Test void controllerRejectsMissingOwnedInputSourceAtBindAndClosesOwner()throws Exception{
        var closes=new AtomicInteger();var owner=WorkflowServerTurnMetricsOwner.create(true,()->fake(true,closes),System::nanoTime);
        var controller=mock(WorkflowBankChatController.class,CALLS_REAL_METHODS);
        assertThatThrownBy(()->controller.bindServerTurnMetrics(owner)).isInstanceOf(IllegalStateException.class)
                .hasMessage("WORKFLOW_SERVER_TURN_CONTROLLER_SOURCE_NOT_READY");
        assertThat(closes.get()).isOne();assertThat(owner.readiness().state()).isEqualTo("CLOSED");
    }
    @Test void actualOwnedSourceFlushAndCloseOnlyOnceAcrossRepeatedOwnerShutdown(){
        var actual=OwnedSdkNativeMeterSource.workflowServerTurnOtlp("http://component.invalid/v1/metrics",Resource.empty(),
                Duration.ofDays(1),Duration.ofDays(2),Duration.ofSeconds(1),Map.of());
        var source=spy(actual);
        var owner=WorkflowServerTurnMetricsOwner.create(true,()->source,System::nanoTime);
        owner.close();owner.close();
        verify(source,times(1)).forceFlush();verify(source,times(1)).close();
        assertThat(owner.readiness().state()).isEqualTo("CLOSED");assertThat(source.recordingEnabled()).isFalse();
    }
}
