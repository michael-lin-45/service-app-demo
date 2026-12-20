package com.mobileagent.app.orchestration.model;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 OrchestrationStep + ConditionalAnswer 的 Jackson 序列化/反序列化类型安全。
 *
 * <p>背景：D1 持久化架构下，OrchestrationStep 会被序列化到 Redis。
 * 若缺少 @JsonTypeInfo 注解，Jackson 反序列化时会退化为 LinkedHashMap，
 * 导致 {@code instanceof OrchestrationStep} 检查静默失败。
 * 添加 @JsonTypeInfo + @JsonTypeName 后，类型信息随 JSON 一起持久化，反序列化可还原为具体类型。
 */
class OrchestrationStepJacksonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void orchestrationStep_roundTrip_preservesTypeAndAllFields() throws Exception {
        OrchestrationStep step = buildFullyPopulatedStep();

        String json = mapper.writeValueAsString(step);
        OrchestrationStep deserialized = mapper.readValue(json, OrchestrationStep.class);

        // 类型安全 — 这是本次改动的核心目标
        assertThat(deserialized).isInstanceOf(OrchestrationStep.class);
        assertThat(deserialized.getConditionalAnswer()).isInstanceOf(ConditionalAnswer.class);

        // 全字段一致性
        assertThat(deserialized.getStepId()).isEqualTo("s-0");
        assertThat(deserialized.getIndex()).isEqualTo(0);
        assertThat(deserialized.getDomain()).isEqualTo("TRANSFER");
        assertThat(deserialized.getIntent()).isEqualTo("TRANSFER_QUERY");
        assertThat(deserialized.getDescription()).isEqualTo("查询收款人");
        assertThat(deserialized.getRewrittenInput()).isEqualTo("转5000");
        assertThat(deserialized.getCondition()).isEqualTo("余额>50000");
        assertThat(deserialized.getStatus()).isEqualTo(StepStatus.PENDING);
        assertThat(deserialized.getDependsOnStepIds()).isEqualTo("s-1");
        assertThat(deserialized.getCancelReason()).isNull();
        assertThat(deserialized.getStepType()).isEqualTo(StepType.L2);
        assertThat(deserialized.getWaitingQuestion()).isEqualTo("收款人是谁?");
        assertThat(deserialized.getL2ThreadId()).isEqualTo("thread-123");
        assertThat(deserialized.isCancelSignal()).isFalse();

        // 嵌套 ConditionalAnswer 全字段
        ConditionalAnswer ca = deserialized.getConditionalAnswer();
        assertThat(ca.getDependsOnStepId()).isEqualTo("s-1");
        assertThat(ca.getCondition()).isEqualTo("收入>10000");
        assertThat(ca.getAnswerIfMet()).isEqualTo("5000");
        assertThat(ca.isCancelIfNotMet()).isTrue();
    }

    @Test
    void conditionalAnswer_roundTrip_preservesTypeAndAllFields() throws Exception {
        ConditionalAnswer ca = new ConditionalAnswer();
        ca.setDependsOnStepId("s-2");
        ca.setCondition("余额>1000");
        ca.setAnswerIfMet("全部");
        ca.setCancelIfNotMet(false);

        String json = mapper.writeValueAsString(ca);
        ConditionalAnswer deserialized = mapper.readValue(json, ConditionalAnswer.class);

        assertThat(deserialized).isInstanceOf(ConditionalAnswer.class);
        assertThat(deserialized.getDependsOnStepId()).isEqualTo("s-2");
        assertThat(deserialized.getCondition()).isEqualTo("余额>1000");
        assertThat(deserialized.getAnswerIfMet()).isEqualTo("全部");
        assertThat(deserialized.isCancelIfNotMet()).isFalse();
    }

    @Test
    void stepList_roundTrip_preservesElementType() throws Exception {
        // 模拟 OverAllState.STEPS 的 Redis 序列化场景
        OrchestrationStep step1 = buildFullyPopulatedStep();

        OrchestrationStep step2 = new OrchestrationStep();
        step2.setStepId("s-1");
        step2.setIndex(1);
        step2.setDomain("BILL");
        step2.setIntent("BILL_QUERY");
        step2.setDescription("查询收入");
        step2.setRewrittenInput("查收入");
        step2.setStatus(StepStatus.PENDING);
        step2.setStepType(StepType.L2);

        List<OrchestrationStep> steps = List.of(step1, step2);

        String json = mapper.writeValueAsString(steps);
        List<OrchestrationStep> deserialized = mapper.readValue(
                json, new TypeReference<List<OrchestrationStep>>() {});

        assertThat(deserialized).hasSize(2);
        assertThat(deserialized.get(0)).isInstanceOf(OrchestrationStep.class);
        assertThat(deserialized.get(1)).isInstanceOf(OrchestrationStep.class);
        assertThat(deserialized.get(0).getStepId()).isEqualTo("s-0");
        assertThat(deserialized.get(1).getStepId()).isEqualTo("s-1");
        // 嵌套类型在 List 场景下也必须保留
        assertThat(deserialized.get(0).getConditionalAnswer()).isInstanceOf(ConditionalAnswer.class);
    }

    private OrchestrationStep buildFullyPopulatedStep() {
        OrchestrationStep step = new OrchestrationStep();
        step.setStepId("s-0");
        step.setIndex(0);
        step.setDomain("TRANSFER");
        step.setIntent("TRANSFER_QUERY");
        step.setDescription("查询收款人");
        step.setRewrittenInput("转5000");
        step.setCondition("余额>50000");
        step.setStatus(StepStatus.PENDING);
        step.setDependsOnStepIds("s-1");
        step.setCancelReason(null);
        step.setStepType(StepType.L2);
        step.setWaitingQuestion("收款人是谁?");
        step.setL2ThreadId("thread-123");
        ConditionalAnswer ca = new ConditionalAnswer();
        ca.setDependsOnStepId("s-1");
        ca.setCondition("收入>10000");
        ca.setAnswerIfMet("5000");
        ca.setCancelIfNotMet(true);
        step.setConditionalAnswer(ca);
        step.setCancelSignal(false);
        return step;
    }
}
