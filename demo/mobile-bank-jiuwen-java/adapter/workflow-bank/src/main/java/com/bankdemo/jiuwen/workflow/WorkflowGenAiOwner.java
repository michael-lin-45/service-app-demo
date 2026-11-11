package com.bankdemo.jiuwen.workflow;

import com.bankdemo.jiuwen.result.meter.GenAiModelMeter;
import com.bankdemo.jiuwen.result.meter.NativeModelMeterObservation;
import com.openjiuwen.core.foundation.llm.Model;
import io.opentelemetry.sdk.common.CompletableResultCode;
import jakarta.annotation.PreDestroy;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/** Opt-in Workflow owner of the unchanged canonical provider meter; never a Root-task or HTTP-turn counter. */
@Component
@ConditionalOnProperty(prefix = "workflow.bank.genai-metrics", name = "enabled", havingValue = "true")
final class WorkflowGenAiOwner implements AutoCloseable {
    private final GenAiModelMeter owner;
    private final AtomicBoolean closed = new AtomicBoolean();

    WorkflowGenAiOwner(Environment environment) {
        if (!"agent".equals(environment.getProperty("workflow.bank.execution-mode", "deterministic"))) {
            throw new IllegalArgumentException("WORKFLOW_GENAI_AGENT_MODE_REQUIRED");
        }
        if (!WorkflowBankApplication.SYSTEM_KEY.equals(environment.getProperty("bank.genai-metrics.system-key"))
                || !WorkflowBankApplication.PRODUCER.equals(environment.getProperty("bank.genai-metrics.service-name"))) {
            throw new IllegalArgumentException("WORKFLOW_GENAI_RESOURCE_IDENTITY_REQUIRED");
        }
        if (environment.getProperty("bank.genai-metrics.enabled", Boolean.class, false)
                || environment.getProperty("bank.native-model-observation.enabled", Boolean.class, false)) {
            throw new IllegalArgumentException("WORKFLOW_GENAI_DUPLICATE_OWNER");
        }
        owner = GenAiModelMeter.configured(environment);
    }

    Model observe(Model original) {
        Objects.requireNonNull(original, "original");
        return closed.get() ? original : NativeModelMeterObservation.actualProvider(original, owner.recorder());
    }

    CompletableResultCode forceFlush() {
        return owner.forceFlush();
    }

    boolean exporting() {
        return owner.recorder().exporting();
    }

    @Override
    @PreDestroy
    public void close() {
        if (closed.compareAndSet(false, true)) {
            owner.close();
        }
    }
}
