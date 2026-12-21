package com.mobileagent.app.rag.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.rag.RagDocument;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class XfyunReRankerTest {
    private final ObjectMapper json = new ObjectMapper();
    private final XfyunReRanker ranker = new XfyunReRanker(
            "https://maas-api.cn-huabei-1.xf-yun.com/v2/rerank", "xop3qwen8breranker", "test");
    private final List<RagDocument> docs = List.of(
            new RagDocument("a", "A", Map.of("product_code", "a"), 0.88),
            new RagDocument("b", "B", Map.of("product_code", "b"), 0.61));

    @Test
    void sortsByModelScoreWithoutChangingVectorScoreOrCitation() {
        var response = json.valueToTree(Map.of("model", ranker.model(), "results", List.of(
                Map.of("index", 0, "relevance_score", .1), Map.of("index", 1, "relevance_score", .9))));
        var chosen = ranker.ranked(response, docs, 1);
        assertThat(chosen).hasSize(1);
        assertThat(chosen.get(0)).isSameAs(docs.get(1));
        assertThat(chosen.get(0).getScore()).isEqualTo(.61);
        assertThat(ranker.rerank("test", List.of(), 3)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[{}]", "[{\"index\":1,\"relevance_score\":0.5},{\"index\":1,\"relevance_score\":0.6}]",
            "[{\"index\":-1,\"relevance_score\":0.5},{}]", "[{\"index\":0,\"relevance_score\":\"NaN\"},{}]"})
    void rejectsIncompleteOrMalformedScores(String results) throws Exception {
        var node = json.readTree("{\"model\":\"xop3qwen8breranker\",\"results\":" + results + "}");
        assertThatThrownBy(() -> ranker.ranked(node, docs, 1)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsWrongProviderBeforeSendingCredential() {
        assertThatThrownBy(() -> new XfyunReRanker("https://example.org/rerank", ranker.model(), "test"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
