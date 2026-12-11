package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Real-model extraction for L2 wealth filtering; no product data is synthesized. */
final class WealthModelUnderstanding {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Supplier<Model> models;
    private final ObservedGraphTracer tracer;
    private final WorkflowRequestContext request;
    record Result(String risk, String productType, String focusArea, String question) {
        boolean hasFilter() { return risk != null || productType != null || focusArea != null; }
    }
    WealthModelUnderstanding(Supplier<Model> models, ObservedGraphTracer tracer, WorkflowRequestContext request) { this.models = models; this.tracer = tracer; this.request = request; }
    Result understand(String message) throws Exception {
        String prompt = "提取银行理财筛选参数，只输出 JSON: risk, productType, focusArea, question。"
                + "risk 只能为激进、稳健、保守或 null；productType 只能为理财、基金、股票、保险、黄金或 null；"
                + "focusArea 只能为新能源、科技、石油、餐饮、医疗、消费、全部或 null。只提取明确倾向，不猜。"
                + "‘看看有什么理财产品’是泛称，不指定类型。若三个参数都缺失，question 询问风险、类型或投资方向，"
                + "例如‘您想了解哪方面的产品？可以说说风险偏好、产品类型或投资方向。’；否则 question 为 null。用户输入：" + message;
        var span = tracer == null ? null : tracer.startUnderstandingModel("wealth-filter", request);
        com.openjiuwen.core.foundation.llm.schema.AssistantMessage reply;
        com.openjiuwen.core.foundation.llm.Model model = null;
        try (var scope = span == null ? null : span.makeCurrent()) {
            model = models.get();
            List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages = List.of(new UserMessage(prompt));
            if (span != null) WorkflowModelObservation.request(span, model, messages);
            try(var call = WorkflowFirstOutput.bind(span,model,WorkflowFirstOutput.understandingDeadline(model,"WEALTH_FILTER"))) {
            reply = model.invoke(messages, null, null, null, null, null, null, null, null, Map.of());
            }
            if (span != null) WorkflowModelObservation.response(span, reply);
            if (span != null) span.setStatus(io.opentelemetry.api.trace.StatusCode.OK);
        } catch (Exception | Error failure) {
            WorkflowModelObservation.error(model, failure);
            if (span != null) span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR);
            throw failure;
        } finally { if (span != null) span.end(); }
        String raw = reply.getContentAsString();
        if (raw == null) throw new IllegalStateException("WEALTH_MODEL_EMPTY");
        JsonNode node = JSON.readTree(raw.trim().replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", ""));
        if (!node.isObject()) throw new IllegalStateException("WEALTH_MODEL_INVALID");
        String risk = field(node,"risk",Set.of("激进","稳健","保守"));
        String type = field(node,"productType",Set.copyOf(com.mobilebank.contract.WealthFilterProductTypes.VALUES));
        String focus = field(node,"focusArea",Set.of("新能源","科技","石油","餐饮","医疗","消费","全部"));
        JsonNode q = node.get("question");
        String question = q == null || q.isNull() ? null : q.isTextual() ? q.asText().trim() : null;
        if (question != null && (question.isBlank() || question.length() > 200)) throw new IllegalStateException("WEALTH_MODEL_INVALID_QUESTION");
        return new Result(risk,type,focus,question);
    }
    private static String field(JsonNode node, String key, Set<String> allowed) {
        JsonNode value = node.get(key);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual() || !allowed.contains(value.asText())) throw new IllegalStateException("WEALTH_MODEL_INVALID_FILTER");
        return value.asText();
    }
}
