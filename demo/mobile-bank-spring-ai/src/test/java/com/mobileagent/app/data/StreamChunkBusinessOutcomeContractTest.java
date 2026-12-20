package com.mobileagent.app.data;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Restores the real serialization contract referenced by the governed evidence manifest. */
class StreamChunkBusinessOutcomeContractTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void fallbackReasonIsStructuredWithoutInventingBusinessSuccess() {
        var chunk = StreamChunk.complete("CHAT", "暂不支持")
                .withOutcome("fallback", "DEPENDENCY_UNAVAILABLE");
        var json = mapper.valueToTree(chunk);
        assertThat(json.path("outcome").asText()).isEqualTo("fallback");
        assertThat(json.path("outcomeReason").asText()).isEqualTo("DEPENDENCY_UNAVAILABLE");
        assertThat(json.path("businessResultCode").asText()).isNotEqualTo("SUCCESS");
    }

    @Test
    void authoritativeBusinessResultSurvivesChunkSerialization() {
        var chunk = StreamChunk.complete("TRANSFER", "已完成")
                .withBusinessResult("TRANSFER", "SUCCESS");
        var json = mapper.valueToTree(chunk);
        assertThat(json.path("businessType").asText()).isEqualTo("TRANSFER");
        assertThat(json.path("businessResultCode").asText()).isEqualTo("SUCCESS");
    }
}
