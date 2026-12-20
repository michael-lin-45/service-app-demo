package com.mobileagent.app.rag;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import com.mobileagent.app.rag.adapter.SimpleVectorStoreDocumentRetriever;
import com.mobileagent.app.rag.adapter.SimpleVectorStoreIndexManager;
import com.mobileagent.app.rag.config.RagBusinessConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.vectorstore.SimpleVectorStore;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 语义召回探针（真实 Provider + 真实索引，external）。
 *
 * <p><b>为什么需要本探针</b>：业务链路 {@code WealthInterpretGraph} 在进入 RAG 之前必须先解析出
 * 目标产品，构造查询时会把产品名/编码前置到 {@code [QUERY]} 里。于是「完全不含产品 code / 名称
 * 的语义查询」在聊天链路里走不到检索层（会先被 router 追问"要解读哪个产品"）。
 * 精确 code 命中又会被"目录实体补入"掩盖，不能单独证明语义召回。
 *
 * <p>本探针因此直接调用<b>同一个</b> {@link SimpleVectorStoreDocumentRetriever}：同一份
 * {@link ProductCatalogDocumentSource} 文档源、同一个真实 Embedding Provider、同一个
 * {@code SimpleVectorStoreIndexManager} 建索引路径，只是跳过 router。查询文本经
 * {@link ProductCatalog#find(String)} 断言为<b>不命中任何目录实体</b>，从而候选只能来自向量召回。
 *
 * <p>缺少凭证时以 JUnit assumption 记为 {@code BLOCKED_ENV}，不得计为 PASS。
 */
@Tag("external")
class SemanticRetrievalProbeTest {

    /** 与 application.yml 一致的默认兼容端点；仅作为无环境变量时的兜底。 */
    private static final String DEFAULT_BASE_URL = "https://maas-api.cn-huabei-1.xf-yun.com";
    private static final String DEFAULT_MODEL = "xop3qwen8bembedding";
    private static final String COLLECTION = "demo-product-catalog-v1";
    private static final int CANDIDATE_K = 8;

    /** 语义查询：只有"波动小 / 随时可取 / 不会大亏"这类描述，没有任何产品 code、名称或别名。 */
    static final String SEMANTIC_QUERY =
            "我想找那种涨跌幅度都不大、可以随时取出来、也不会大亏的产品，帮我解读一下这类产品的情况";

    @Test
    @DisplayName("RAG-SEM-001 不含 code/名称的语义查询仍能召回候选，并逐条保留向量分与匹配方式")
    void semanticQueryWithoutCodeOrName() throws Exception {
        String apiKey = liveApiKey();
        assumeTrue(apiKey != null && !apiKey.isBlank(),
                "RAG_EMBEDDING_API_KEY / WEALTH_INTERPRET_API_KEY 未提供 → BLOCKED_ENV");

        // 前置断言：查询文本绝不能命中目录实体，否则候选会被"实体补入"污染。
        assertThat(ProductCatalog.find(SEMANTIC_QUERY))
                .as("语义查询不得包含任何产品 code / 名称 / 别名")
                .isEmpty();

        EmbeddingModel model = liveModel(apiKey);
        ProductCatalogDocumentSource source = new ProductCatalogDocumentSource();
        SimpleVectorStoreIndexManager manager = new SimpleVectorStoreIndexManager(
                source, model, () -> SimpleVectorStore.builder(model).build(), 16, Duration.ofSeconds(90));
        long startedAt = System.nanoTime();
        manager.build();
        long buildMillis = (System.nanoTime() - startedAt) / 1_000_000L;

        assertThat(manager.isReady()).as("索引必须发布成功").isTrue();
        assertThat(manager.lockedDimension()).as("维度必须锁定").isGreaterThan(0);

        SimpleVectorStoreDocumentRetriever retriever = new SimpleVectorStoreDocumentRetriever(
                manager::publishedStore, COLLECTION, source);
        long queryStartedAt = System.nanoTime();
        List<RagDocument> candidates = retriever.retrieve(SEMANTIC_QUERY, CANDIDATE_K);
        long queryMillis = (System.nanoTime() - queryStartedAt) / 1_000_000L;

        assertThat(candidates).as("语义查询不得返回空候选").isNotEmpty();
        for (RagDocument candidate : candidates) {
            assertThat(candidate.getScore()).as("向量分必须为有限数").isFinite();
        }

        Map<String, Object> record = new LinkedHashMap<>();
        record.put("query", SEMANTIC_QUERY);
        record.put("queryChars", SEMANTIC_QUERY.length());
        record.put("catalogEntityMatched", false);
        record.put("baseUrl", liveBaseUrl());
        record.put("model", liveModelId());
        record.put("collection", COLLECTION);
        record.put("candidateK", CANDIDATE_K);
        record.put("indexDocs", source.loadAll().size());
        record.put("indexBatches", manager.batchCount());
        record.put("dimension", manager.lockedDimension());
        record.put("buildMillis", buildMillis);
        record.put("queryMillis", queryMillis);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            RagDocument doc = candidates.get(i);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("rank", i + 1);
            row.put("id", doc.getId());
            row.put("code", doc.getMetadata() == null ? null
                    : doc.getMetadata().get(ProductCatalogDocumentSource.METADATA_PRODUCT_CODE));
            row.put("score", doc.getScore());
            row.put("matchType", doc.getMetadata() == null ? null
                    : doc.getMetadata().get(MatchType.METADATA_KEY));
            rows.add(row);
        }
        record.put("candidates", rows);

        Path target = Path.of("tmp/test/iso-20261105b/evidence/rag-B-semantic.json");
        Files.createDirectories(target.getParent());
        Files.writeString(target, toJson(record), StandardCharsets.UTF_8);

        System.out.println("[RAG-SEM-001] dimension=" + manager.lockedDimension()
                + ", docs=" + source.loadAll().size()
                + ", buildMs=" + buildMillis + ", queryMs=" + queryMillis);
        rows.forEach(row -> System.out.println("[RAG-SEM-001] " + row));
    }

    // ==================== helpers ====================

    private static EmbeddingModel liveModel(String apiKey) {
        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(liveBaseUrl())
                .apiKey(apiKey)
                .embeddingsPath(RagBusinessConfiguration.EMBEDDINGS_PATH)
                .build();
        return new OpenAiEmbeddingModel(
                api, MetadataMode.NONE, OpenAiEmbeddingOptions.builder().model(liveModelId()).build());
    }

    private static String liveApiKey() {
        String scoped = System.getenv("RAG_EMBEDDING_API_KEY");
        if (scoped != null && !scoped.isBlank()) {
            return scoped;
        }
        return System.getenv("WEALTH_INTERPRET_API_KEY");
    }

    private static String liveBaseUrl() {
        String scoped = System.getenv("RAG_EMBEDDING_BASE_URL");
        if (scoped != null && !scoped.isBlank()) {
            return scoped;
        }
        String inherited = System.getenv("WEALTH_INTERPRET_BASE_URL");
        return (inherited != null && !inherited.isBlank()) ? inherited : DEFAULT_BASE_URL;
    }

    private static String liveModelId() {
        String scoped = System.getenv("RAG_EMBEDDING_MODEL");
        return (scoped != null && !scoped.isBlank()) ? scoped : DEFAULT_MODEL;
    }

    /** 只为证据落盘服务的最小 JSON 序列化，避免引入测试期额外依赖。 */
    private static String toJson(Object value) {
        StringBuilder sb = new StringBuilder();
        writeJson(value, sb, 0);
        return sb.append('\n').toString();
    }

    @SuppressWarnings("unchecked")
    private static void writeJson(Object value, StringBuilder sb, int depth) {
        String pad = "  ".repeat(depth);
        if (value == null) {
            sb.append("null");
        } else if (value instanceof String s) {
            sb.append('"').append(s.replace("\\", "\\\\").replace("\"", "\\\"")).append('"');
        } else if (value instanceof Number || value instanceof Boolean) {
            sb.append(value);
        } else if (value instanceof Map<?, ?> map) {
            sb.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> entry : ((Map<Object, Object>) map).entrySet()) {
                sb.append(pad).append("  ").append('"').append(entry.getKey()).append("\": ");
                writeJson(entry.getValue(), sb, depth + 1);
                sb.append(++i < map.size() ? ",\n" : "\n");
            }
            sb.append(pad).append('}');
        } else if (value instanceof List<?> list) {
            sb.append("[\n");
            for (int i = 0; i < list.size(); i++) {
                sb.append(pad).append("  ");
                writeJson(list.get(i), sb, depth + 1);
                sb.append(i + 1 < list.size() ? ",\n" : "\n");
            }
            sb.append(pad).append(']');
        } else {
            sb.append('"').append(String.valueOf(value)).append('"');
        }
    }
}
