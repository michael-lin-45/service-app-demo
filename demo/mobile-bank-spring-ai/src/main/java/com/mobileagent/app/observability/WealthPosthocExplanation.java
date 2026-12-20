package com.mobileagent.app.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Publishes a bounded public explanation without passing business messages or reasoning to the model. */
@Slf4j
@Component
public class WealthPosthocExplanation {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RISK_PREFIX = "根据您的风险偏好（";
    private static final List<String> RISK_LEVELS = List.of("保守", "稳健", "激进");

    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), task -> {
                Thread thread = new Thread(task, "wealth-posthoc-explanation");
                thread.setDaemon(true);
                return thread;
            }, new ThreadPoolExecutor.DiscardPolicy());

    void submit(ChatModel model, Prompt prompt, Tracer tracer, Span causeSpan, String causeRecordId,
                String sourceInstance) {
        if (tracer == null || !causeSpan.isRecording()) {
            return;
        }
        try {
            String risk = observedRisk(prompt);
            if (risk == null) {
                return;
            }
            Context parent = Context.root().with(causeSpan);
            executor.execute(() -> publish(model, risk, tracer, parent, causeRecordId, sourceInstance));
        } catch (RuntimeException error) {
            log.debug("[WealthPosthocExplanation] Submission skipped: {}", error.getClass().getSimpleName());
        }
    }

    private static String observedRisk(Prompt prompt) {
        // Only the application's successful query_products response supplies these closed-set facts.
        String observed = null;
        for (var message : prompt.getInstructions()) {
            if (!(message instanceof ToolResponseMessage tools)) {
                continue;
            }
            for (var result : tools.getResponses()) {
                if (!"query_products".equals(result.name()) || result.responseData() == null) {
                    continue;
                }
                String data = result.responseData();
                if (!data.startsWith(RISK_PREFIX) || !data.contains("，为您推荐以下产品：\n- ")) {
                    continue;
                }
                int end = data.indexOf('）', RISK_PREFIX.length());
                if (end < 0) {
                    continue;
                }
                String risk = data.substring(RISK_PREFIX.length(), end);
                if (!RISK_LEVELS.contains(risk) || (observed != null && !observed.equals(risk))) {
                    return null;
                }
                observed = risk;
            }
        }
        return observed;
    }

    private static void publish(ChatModel model, String risk, Tracer tracer, Context parent,
                                String causeRecordId, String sourceInstance) {
        Span span = tracer.spanBuilder("wealth-recommend-posthoc-explanation").setParent(parent).startSpan();
        try (var ignored = span.makeCurrent()) {
            List<String> approved = List.of(
                    "本次推荐参考了「" + risk + "」风险筛选结果，具体选择还需核对产品风险与投资期限。",
                    "产品查询采用「" + risk + "」风险筛选。选择前请核对产品风险、期限和申赎条件。");
            Prompt publicPrompt = new Prompt("已知事实：本次理财产品查询使用「" + risk + "」风险筛选。"
                    + "请从下面两句公开说明中选择一句并原样输出。\n" + String.join("\n", approved));
            var response = model.call(publicPrompt);
            Generation result = response == null ? null : response.getResult();
            if (result == null || result.getOutput() == null || result.getOutput().hasToolCalls()
                    || !"STOP".equalsIgnoreCase(result.getMetadata().getFinishReason())
                    || !approved.contains(result.getOutput().getText())) {
                return;
            }
            String invocation = span.getSpanContext().getTraceId() + span.getSpanContext().getSpanId();
            var payload = JSON.createObjectNode()
                    .put("schema_version", "1")
                    .put("record_id", ObsChatModel.reasoningRecordId(sourceInstance, invocation))
                    .put("source_instance_id", sourceInstance)
                    .put("source_channel", "SPRING_MODEL")
                    .put("source_kind", "MODEL_EXPLANATION")
                    .put("record_kind", "EXPLANATION_PUBLISHED")
                    .put("summary_code", "PUBLIC_EXPLANATION")
                    .put("invocation_id", invocation)
                    .put("source_sequence", "1")
                    .put("cause_record_id", causeRecordId);
            payload.putObject("data").putObject("public_explanation")
                    .put("type", "TEXT").put("value", result.getOutput().getText());
            span.addEvent("obs.process.record.v1", Attributes.builder()
                    .put("obs.process.payload", payload.toString()).build());
        } catch (RuntimeException error) {
            log.debug("[WealthPosthocExplanation] Publication skipped: {}", error.getClass().getSimpleName());
        } finally {
            span.end();
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
