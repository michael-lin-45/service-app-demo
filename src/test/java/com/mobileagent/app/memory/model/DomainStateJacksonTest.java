package com.mobileagent.app.memory.model;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 验证 DomainState 及其 4 个嵌套 POJO 的 Jackson 序列化/反序列化类型安全。
 *
 * <p>背景：D1 持久化架构下，DomainState 会被序列化到 Redis。
 * 若缺少 @JsonTypeInfo 注解，Jackson 反序列化嵌套对象时会退化为 LinkedHashMap，
 * 导致 {@code instanceof DomainState} / {@code instanceof ActiveAgentInfo} 等检查静默失败。
 * 添加 @JsonTypeInfo + @JsonTypeName 后，类型信息随 JSON 一起持久化，反序列化可还原为具体类型。
 */
class DomainStateJacksonTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void domainState_roundTrip_preservesTypeAndAllFields() throws Exception {
        DomainState ds = buildFullyPopulatedDomainState();

        String json = mapper.writeValueAsString(ds);
        DomainState deserialized = mapper.readValue(json, DomainState.class);

        // 类型安全 — 这是本次改动的核心目标
        assertThat(deserialized).isInstanceOf(DomainState.class);
        assertThat(deserialized.getActiveAgent()).isInstanceOf(ActiveAgentInfo.class);
        assertThat(deserialized.getDisambiguation()).isInstanceOf(DisambiguationState.class);

        // suspendedAgents Map 的 value 必须保留具体类型
        assertThat(deserialized.getSuspendedAgents().get("WEALTH_FILTER")).isInstanceOf(SuspendedInfo.class);
        // subAgents Map 的 value 必须保留具体类型
        assertThat(deserialized.getSubAgents().get("TRANSFER")).isInstanceOf(SubAgentState.class);

        // 全字段一致性 — DomainState 顶层
        assertThat(deserialized.getDomain()).isEqualTo("TRANSFER");

        // 嵌套 ActiveAgentInfo 全字段
        ActiveAgentInfo aa = deserialized.getActiveAgent();
        assertThat(aa.getIntent()).isEqualTo("TRANSFER");
        assertThat(aa.getThreadId()).isEqualTo("thread-123");
        assertThat(aa.getCreatedAt()).isEqualTo(1000L);
        assertThat(aa.getExpiresAt()).isEqualTo(2000L);
        assertThat(aa.getLastQuestion()).isEqualTo("收款人是谁?");
        assertThat(aa.getUserMessages()).containsExactly("转5000给我妈");

        // 嵌套 SuspendedInfo 全字段
        SuspendedInfo si = deserialized.getSuspendedAgents().get("WEALTH_FILTER");
        assertThat(si.getIntent()).isEqualTo("WEALTH_FILTER");
        assertThat(si.getThreadId()).isEqualTo("thread-456");
        assertThat(si.getSuspendedAt()).isEqualTo(3000L);
        assertThat(si.getExpiresAt()).isEqualTo(4000L);

        // 嵌套 DisambiguationState 全字段
        DisambiguationState dg = deserialized.getDisambiguation();
        assertThat(dg.getGroupId()).isEqualTo("group-1");

        // 嵌套 SubAgentState 全字段
        SubAgentState sa = deserialized.getSubAgents().get("TRANSFER");
        assertThat(sa.getName()).isEqualTo("TRANSFER");
        assertThat(sa.isInterrupted()).isTrue();
        assertThat(sa.getNextNode()).isEqualTo("confirmNode");
        assertThat(sa.getData()).containsEntry("amount", 5000);
    }

    @Test
    void domainStateMap_roundTrip_preservesValueType() throws Exception {
        // 模拟 SessionState.domainStates 的 Redis 序列化场景
        DomainState ds = buildFullyPopulatedDomainState();

        Map<String, DomainState> domainStates = Map.of("TRANSFER", ds);

        String json = mapper.writeValueAsString(domainStates);
        Map<String, DomainState> deserialized = mapper.readValue(
                json, new TypeReference<Map<String, DomainState>>() {});

        assertThat(deserialized).hasSize(1);
        assertThat(deserialized.get("TRANSFER")).isInstanceOf(DomainState.class);
        // 嵌套类型在 Map 场景下也必须保留
        assertThat(deserialized.get("TRANSFER").getActiveAgent()).isInstanceOf(ActiveAgentInfo.class);
        assertThat(deserialized.get("TRANSFER").getDisambiguation()).isInstanceOf(DisambiguationState.class);
        assertThat(deserialized.get("TRANSFER").getSuspendedAgents().get("WEALTH_FILTER"))
                .isInstanceOf(SuspendedInfo.class);
        assertThat(deserialized.get("TRANSFER").getSubAgents().get("TRANSFER"))
                .isInstanceOf(SubAgentState.class);
    }

    private DomainState buildFullyPopulatedDomainState() {
        DomainState ds = new DomainState("TRANSFER");
        ds.setActiveAgent(new ActiveAgentInfo("TRANSFER", "thread-123", 1000L, 2000L));
        ds.getActiveAgent().setLastQuestion("收款人是谁?");
        ds.getActiveAgent().getUserMessages().add("转5000给我妈");
        ds.getSuspendedAgents().put("WEALTH_FILTER", new SuspendedInfo("WEALTH_FILTER", "thread-456", 3000L, 4000L));
        ds.setDisambiguation(new DisambiguationState("group-1"));
        ds.getSubAgents().put("TRANSFER", new SubAgentState("TRANSFER", true, "confirmNode", Map.of("amount", 5000)));
        return ds;
    }
}
