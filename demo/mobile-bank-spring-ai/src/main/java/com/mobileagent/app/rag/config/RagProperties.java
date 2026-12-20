package com.mobileagent.app.rag.config;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * RAG 知识检索配置（前缀 {@code rag}），对应设计 v1.1 §8。
 *
 * <p>约束（CFG-004）：{@code candidate-k >= 1}、{@code top-k >= 1}、{@code candidate-k >= top-k}、
 * {@code min-score ∈ [0,1]}、{@code embedding-batch-size >= 1}、{@code index-name} 非空、
 * {@code initialization-timeout} 为正。任一违反都会让应用启动即失败，
 * 而不是运行时静默降级。
 *
 * <p><b>为什么用手写 {@link PostConstruct} 而不是 Jakarta Bean Validation</b>：
 * 本仓此前零 validation 依赖，为这一个配置类引入 {@code spring-boot-starter-validation}
 * 会连带 6 个传递依赖（Hibernate Validator、jakarta.el、classmate、jboss-logging 等），
 * 并与仓库现有的手写校验风格并存两套。两者在「启动期失败 + 精确属性名」上的效果完全等价，
 * 故按最小依赖原则手写。依据：主人 2026-09-12 拍板「既然没帮助就退回手写」。
 * 将来若 Controller 层需要入参校验，再统一引入并回迁本类。
 *
 * <p>校验<b>一次性收集全部违规项</b>后统一抛出，避免"修一个报一个"的往返。
 *
 * <p>{@code min-score} 默认值 {@code 0.62} 由 **Task4 真实向量校准**产生
 * （2026-09-12，校准报告 `tmp/test/rag-calibration-20260912/calibration.json`）：
 * 模型 {@code qwen3.7-text-embedding-flash}/1024 维、135 正样本、2436 负样本，
 * 在「负样本误命中率 ≤ 5%」约束下取 F1 最高值，实测 precision=0.8571、recall=0.6667、
 * f1=0.75、误命中率=0.62%。**不得**改回 0.50 这个施工期占位基线（设计 §5）。
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "rag")
public class RagProperties {

    /** 总开关；true 时 RagKnowledgeService 为必需 Bean，装配错误不允许被静默跳过。 */
    private boolean enabled = true;

    /** 内存索引名，禁止与生产知识库混用。 */
    private String indexName = "demo-product-catalog-v1";

    /** 向量初检候选数。 */
    private int candidateK = 8;

    /** 精排后最终返回数。 */
    private int topK = 3;

    /** 精排后最佳向量分达到该值才判定 HIT；默认值来自 Task4 真实向量校准（见类注释）。 */
    private double minScore = 0.62;

    /** 批量嵌入的批大小。 */
    private int embeddingBatchSize = 16;

    /** 索引就绪等待上限。 */
    private Duration initializationTimeout = Duration.ofSeconds(30);

    /**
     * 启动期校验；违反任一约束即抛 {@link IllegalStateException} 让应用启动失败。
     *
     * <p>刻意不自动交换 {@code candidateK} 与 {@code topK}：静默交换会掩盖配置错误，
     * 且违反 RET-006「拒绝非法参数，不自动交换」。
     */
    @PostConstruct
    void validate() {
        List<String> violations = new ArrayList<>();

        if (indexName == null || indexName.isBlank()) {
            violations.add("rag.index-name must not be blank");
        }
        if (candidateK < 1) {
            violations.add("rag.candidate-k must be >= 1 (actual=" + candidateK + ")");
        }
        if (topK < 1) {
            violations.add("rag.top-k must be >= 1 (actual=" + topK + ")");
        }
        if (candidateK >= 1 && topK >= 1 && candidateK < topK) {
            violations.add("rag.candidate-k must be greater than or equal to rag.top-k"
                    + " (candidate-k=" + candidateK + ", top-k=" + topK + ")");
        }
        if (Double.isNaN(minScore) || minScore < 0.0 || minScore > 1.0) {
            violations.add("rag.min-score must be within [0.0, 1.0] (actual=" + minScore + ")");
        }
        if (embeddingBatchSize < 1) {
            violations.add("rag.embedding-batch-size must be >= 1 (actual=" + embeddingBatchSize + ")");
        }
        if (initializationTimeout == null) {
            violations.add("rag.initialization-timeout must be a positive duration (actual=null)");
        } else if (initializationTimeout.isZero() || initializationTimeout.isNegative()) {
            violations.add("rag.initialization-timeout must be a positive duration"
                    + " (actual=" + initializationTimeout + ")");
        }

        if (!violations.isEmpty()) {
            throw new IllegalStateException(
                    "Invalid RAG configuration: " + String.join("; ", violations));
        }
    }
}
