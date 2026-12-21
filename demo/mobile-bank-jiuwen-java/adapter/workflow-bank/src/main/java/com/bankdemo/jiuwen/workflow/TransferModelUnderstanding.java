package com.bankdemo.jiuwen.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** Real-model understanding only. This component has no access to the transfer tool. */
final class TransferModelUnderstanding {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Supplier<Model> models;
    private final ObservedGraphTracer tracer;
    private final WorkflowRequestContext request;

    record Result(String intent, String recipient, String amount, boolean amountPresent, String question) { }

    TransferModelUnderstanding(Supplier<Model> models, ObservedGraphTracer tracer, WorkflowRequestContext request) { this.models = models; this.tracer = tracer; this.request = request; }

    Result understand(String message, String stage) throws Exception {
        String prompt = "你是银行演示请求理解节点。只输出 JSON，字段 intent、recipient、amount、amountPresent。"
                + "intent 只能是 TRANSFER 或 OTHER；当前正在转账补充资料时，收款人或金额回答属于 TRANSFER。"
                + "recipient 为本轮明确提供的收款人，否则为 null；amount 为本轮明确提供的人民币金额数字字符串，否则为 null；"
                + "amountPresent 表示本轮是否明确提供金额，包括无效金额。question 为下一步追问；"
                + "每次仅问一个问题。没有收款人时只问转给谁，禁止提金额，例如‘请问您要转给谁？’；"
                + "已有收款人而缺金额时只问金额，例如‘转账金额是多少？’；均齐全时为 null。"
                + "阶段 ASK_AMOUNT 表示已取得收款人；ASK_RECIPIENT 表示尚未取得收款人。不要推断缺失信息。"
                + "阶段：" + (stage == null ? "NONE" : stage) + "。用户输入：" + message;
        if ("ASK_AMOUNT".equals(stage) && TransferL2Service.isAmountForm(message)) {
            // The card has both fields. Ask only for independent extraction, never a follow-up or a decision.
            prompt = "仅提取本轮转账表单中的收款人和人民币金额。不要推理或解释。只输出一个 JSON 对象，"
                    + "字段 intent（TRANSFER 或 OTHER）、recipient（姓名原文）、amount（数字字符串）、"
                    + "amountPresent（布尔值）、question（null）。表单：" + message;
        }
        var span = tracer == null ? null : tracer.startUnderstandingModel("transfer", request);
        com.openjiuwen.core.foundation.llm.schema.AssistantMessage reply;
        com.openjiuwen.core.foundation.llm.Model model = null;
        try (var scope = span == null ? null : span.makeCurrent()) {
            model = models.get();
            List<com.openjiuwen.core.foundation.llm.schema.BaseMessage> messages = List.of(new UserMessage(prompt));
            if (span != null) WorkflowModelObservation.request(span, model, messages);
            try(var call = WorkflowFirstOutput.bind(span,model,WorkflowFirstOutput.understandingDeadline(model,"TRANSFER"))) {
            reply = model.invoke(messages, null, null, null, null,
                    null, null, null, null, Map.of());
            }
            if (span != null) WorkflowModelObservation.response(span, reply);
            if (span != null) span.setStatus(io.opentelemetry.api.trace.StatusCode.OK);
        } catch (Exception | Error failure) {
            WorkflowModelObservation.error(model, failure);
            if (span != null) {
                if (isTimeout(failure)) span.setAttribute("error.type", "TRANSFER_UNDERSTANDING_TIMEOUT");
                span.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR);
            }
            throw failure;
        } finally { if (span != null) span.end(); }
        String raw = reply.getContentAsString();
        if (raw == null) throw new IllegalStateException("TRANSFER_MODEL_EMPTY");
        String cleaned = raw.trim().replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
        JsonNode node = JSON.readTree(cleaned);
        if (!node.isObject() || !node.path("intent").isTextual() || !node.path("amountPresent").isBoolean())
            throw new IllegalStateException("TRANSFER_MODEL_INVALID");
        String intent = node.path("intent").asText();
        if (!"TRANSFER".equals(intent) && !"OTHER".equals(intent)) throw new IllegalStateException("TRANSFER_MODEL_INVALID_INTENT");
        String recipient = text(node.get("recipient"));
        String amount = text(node.get("amount"));
        if (recipient != null && (recipient.length() > 80 || recipient.isBlank())) throw new IllegalStateException("TRANSFER_MODEL_INVALID_RECIPIENT");
        if (amount != null) {
            try { amount = new BigDecimal(amount).stripTrailingZeros().toPlainString(); }
            catch (NumberFormatException invalid) { amount = null; }
        }
        String question = text(node.get("question"));
        if (question != null && (question.isBlank() || question.length() > 200)) throw new IllegalStateException("TRANSFER_MODEL_INVALID_QUESTION");
        return new Result(intent, recipient, amount, node.path("amountPresent").asBoolean(), question);
    }

    static boolean isTimeout(Throwable failure) {
        for (int i = 0; failure != null && i < 12; i++, failure = failure.getCause()) {
            if (failure instanceof java.util.concurrent.TimeoutException
                    || failure instanceof java.net.SocketTimeoutException
                    || failure instanceof java.net.http.HttpTimeoutException
                    || (failure instanceof IllegalStateException
                        && "MODEL_ROLE_BUDGET_EXPIRED".equals(failure.getMessage()))) return true;
        }
        return false;
    }

    private static String text(JsonNode node) {
        if (node == null || node.isNull()) return null;
        if (!node.isTextual() && !node.isNumber()) throw new IllegalStateException("TRANSFER_MODEL_INVALID_FIELD");
        return node.asText().trim();
    }
}
