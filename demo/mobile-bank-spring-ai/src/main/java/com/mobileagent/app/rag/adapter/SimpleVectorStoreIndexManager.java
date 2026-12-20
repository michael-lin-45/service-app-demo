package com.mobileagent.app.rag.adapter;

import com.mobileagent.app.rag.RagDocument;
import com.mobileagent.app.rag.RagDocumentSource;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 内存向量索引的生命周期管理器（设计 v1.1 §4.2）。
 *
 * <p>负责三件事，且只负责这三件事：
 * <ol>
 *   <li><b>分批嵌入</b>：按 {@code batchSize} 把文档源切批写入；</li>
 *   <li><b>维度锁定</b>：从首批成功响应取维度并锁定，后续批次维度不一致则整次建索引失败，
 *       绝不形成混合维度索引；</li>
 *   <li><b>原子发布</b>：构建过程写在<b>全新</b>的临时 store 上，全部批次成功后才一次性
 *       通过引用赋值发布。任何失败都不会让查询看到半成品。</li>
 * </ol>
 *
 * <p><b>状态机</b>：{@code INITIALIZING → READY | DEGRADED}。
 * <ul>
 *   <li>尚无已发布索引时才开始构建 → 状态置 {@code INITIALIZING}（查询侧 {@link #isReady()} 为 false，不会去碰半成品）；</li>
 *   <li>已有已发布索引时重建 → <b>不</b>回退状态，旧索引持续服务，成功后再原子替换，因此没有空窗（IDX-004）；</li>
 *   <li>构建失败 → {@code DEGRADED}；旧索引（若有）继续保留，不因一次失败而丢弃可用索引（IDX-004b）。</li>
 * </ul>
 *
 * <p><b>为什么本类不依赖 {@code RagMetrics}</b>：建索引耗时属于"启动期一次性开销"，
 * 与"每次用户提问都发生的检索耗时"是两个口径。若把索引构建的耗时记进
 * RUN-006（知识库向量检索平均耗时），用户看到的检索耗时会被启动期开销污染。
 * 该性质由 IDX-005 以结构反射 + 行为双重方式钉住，勿为"顺手记点耗时"破坏它。
 *
 * <p><b>为什么维度探测要额外调一次 {@code EmbeddingModel}</b>：
 * Spring AI 的 {@code Document} 不暴露 embedding 访问器，{@code SimpleVectorStore} 也不回吐向量，
 * 因此无法从写入结果反读维度。只能在写入前用同一模型对同一批文本探一次维度。
 * 代价是启动期多几次嵌入调用（进程级一次性），换来的是"混合维度索引"这一静默故障不可能发生。
 */
@Slf4j
public class SimpleVectorStoreIndexManager {

    /** 索引生命周期状态。 */
    public enum State {
        /** 尚未产出可用索引（首次构建中，或构建失败且无历史索引）。 */
        INITIALIZING,
        /** 索引已发布且可用。 */
        READY,
        /** 构建失败；业务应走受控回退。 */
        DEGRADED
    }

    private final RagDocumentSource source;
    private final EmbeddingModel embeddingModel;
    private final Supplier<VectorStore> storeFactory;
    private final int batchSize;
    private final Duration initializationTimeout;

    /** 构建互斥：避免异步首建与手动重建并发写同一索引。 */
    private final Object buildLock = new Object();

    private final AtomicReference<State> state = new AtomicReference<>(State.INITIALIZING);

    /** 已发布索引；仅在构建成功后写入。 */
    private volatile VectorStore published;

    /** 锁定的向量维度；未就绪为 -1。 */
    private volatile int lockedDimension = -1;

    /** 本轮已成功写入的批次数，用于断言"恰好 3 批"（IDX-002）。 */
    private volatile int batchCount;

    /** 最近一次构建失败原因；供诊断端点与日志使用。 */
    private volatile Throwable lastFailure;

    /** 异步构建执行器，懒创建，仅启动期用一次。 */
    private volatile ExecutorService executor;

    public SimpleVectorStoreIndexManager(RagDocumentSource source,
                                         EmbeddingModel embeddingModel,
                                         Supplier<VectorStore> storeFactory,
                                         int batchSize,
                                         Duration initializationTimeout) {
        if (source == null || embeddingModel == null || storeFactory == null) {
            throw new IllegalArgumentException("source / embeddingModel / storeFactory must not be null");
        }
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize must be >= 1, actual=" + batchSize);
        }
        if (initializationTimeout == null || initializationTimeout.isZero() || initializationTimeout.isNegative()) {
            throw new IllegalArgumentException("initializationTimeout must be positive");
        }
        this.source = source;
        this.embeddingModel = embeddingModel;
        this.storeFactory = storeFactory;
        this.batchSize = batchSize;
        this.initializationTimeout = initializationTimeout;
    }

    // ==================== 查询侧只读视图 ====================

    public State state() {
        return state.get();
    }

    /** 是否可以向查询侧提供索引。 */
    public boolean isReady() {
        return state.get() == State.READY && published != null;
    }

    /** 已发布索引；未就绪为 {@code null}。查询侧必须以此判空而不是猜状态。 */
    public VectorStore publishedStore() {
        return published;
    }

    /** 锁定的向量维度；未就绪为 -1。 */
    public int lockedDimension() {
        return lockedDimension;
    }

    /** 最近一轮构建成功写入的批次数。 */
    public int batchCount() {
        return batchCount;
    }

    /** 最近一次构建失败原因；成功或无失败为 {@code null}。 */
    public Throwable lastFailure() {
        return lastFailure;
    }

    // ==================== 构建 ====================

    /**
     * 同步执行一轮完整构建。
     *
     * <p>生产由 {@link #onApplicationReady()} 在 {@code ApplicationReadyEvent} 后异步触发；
     * 测试直接调用以获得确定性时序。
     *
     * <p><b>刻意不抛异常</b>：构建失败是"业务走受控回退"的正常分支，不是调用方的编程错误。
     * 失败原因记录在 {@link #lastFailure()}，状态记录在 {@link #state()}，二者才是权威视图。
     * 若此处抛异常，异步触发路径会把它丢进 Future 而无人接收，反而更难排查。
     *
     * @return 索引是否成功发布
     */
    public boolean build() {
        synchronized (buildLock) {
            boolean hadPublished = published != null;
            if (!hadPublished) {
                state.set(State.INITIALIZING);
            }

            long startedAt = System.nanoTime();
            VectorStore fresh = storeFactory.get();
            int dim = -1;
            int written = 0;

            try {
                List<RagDocument> docs = source.loadAll();
                if (docs == null || docs.isEmpty()) {
                    // 空目录是部署/装配错误，不是"幸运的空命中"。宁可显式降级，
                    // 也不要让所有提问都静默走到 FALLBACK_HIT。
                    throw new IllegalStateException(
                            "RAG document source returned no documents, source=" + source.sourceType());
                }

                List<List<RagDocument>> batches = partition(docs, batchSize);
                for (int i = 0; i < batches.size(); i++) {
                    List<RagDocument> batch = batches.get(i);

                    List<String> texts = new ArrayList<>(batch.size());
                    for (RagDocument d : batch) {
                        texts.add(d.getContent());
                    }

                    int observed = probeDimension(texts, i + 1);
                    if (dim < 0) {
                        dim = observed;
                    } else if (observed != dim) {
                        throw new IllegalStateException("Embedding dimension mismatch: locked=" + dim
                                + ", observed=" + observed + " at batch=" + (i + 1)
                                + ", model may have been switched mid-build");
                    }

                    fresh.add(toSpringAiDocuments(batch));
                    written++;
                }

                lockedDimension = dim;
                batchCount = written;
                published = fresh;
                state.set(State.READY);
                lastFailure = null;

                log.info("[SimpleVectorStoreIndexManager] index published: docs={}, batches={}, dimension={}, costMs={}",
                        docs.size(), written, dim, (System.nanoTime() - startedAt) / 1_000_000);
                return true;
            } catch (Throwable t) {
                batchCount = written;
                lastFailure = t;
                state.set(State.DEGRADED);
                if (!hadPublished) {
                    // 半成品永不发布。
                    published = null;
                    lockedDimension = -1;
                }
                log.error("[SimpleVectorStoreIndexManager] index build failed: batchesWritten={}, source={}, reason={}",
                        written, source.sourceType(), t.toString());
                return false;
            }
        }
    }

    /**
     * 在 {@code ApplicationReadyEvent} 之后异步构建索引。
     *
     * <p>异步的原因：48 篇文档的嵌入是网络往返，放在启动主线程会拖长就绪时间；
     * 而这段时间内业务照常可用——查询侧看到 {@code INITIALIZING} 就走受控回退，不会阻塞用户。
     *
     * @return 是否成功提交（重复调用只提交一次）
     */
    public boolean onApplicationReady() {
        ExecutorService ex = executor;
        if (ex == null) {
            synchronized (buildLock) {
                ex = executor;
                if (ex == null) {
                    ex = Executors.newSingleThreadExecutor(r -> {
                        Thread t = new Thread(r, "rag-index-builder");
                        t.setDaemon(true);
                        return t;
                    });
                    executor = ex;
                }
            }
        }
        final ExecutorService target = ex;
        try {
            // build() 自身不抛异常，失败靠 state/lastFailure 表达；这里仍兜一层，
            // 防止 Error 类问题让 Future 静默失败而无人知晓。
            target.submit(() -> {
                boolean ok = build();
                if (!ok) {
                    log.warn("[SimpleVectorStoreIndexManager] async index build ended: state={}, reason={}",
                            state.get(), lastFailure == null ? "unknown" : lastFailure.toString());
                }
            });
            return true;
        } catch (RuntimeException rejected) {
            log.warn("[SimpleVectorStoreIndexManager] async index build not submitted: {}", rejected.toString());
            return false;
        }
    }

    /**
     * 阻塞等待索引就绪。
     *
     * @param timeout 等待上限
     * @return 就绪返回 {@code true}；超时或已进入 DEGRADED 返回 {@code false}
     */
    public boolean awaitReady(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (isReady()) {
                return true;
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
        return isReady();
    }

    /** 装配期配置的就绪等待上限，供上层决定超时后的行为。 */
    public Duration initializationTimeout() {
        return initializationTimeout;
    }

    @PreDestroy
    public void close() {
        ExecutorService ex = executor;
        if (ex != null) {
            ex.shutdownNow();
        }
    }

    // ==================== 内部工具 ====================

    /** 用同一模型对一批文本探维度，并校验批内一致。 */
    private int probeDimension(List<String> texts, int batchIndex) {
        List<float[]> vectors = embeddingModel.embed(texts);
        if (vectors == null || vectors.isEmpty()) {
            throw new IllegalStateException("Embedding provider returned no vectors at batch=" + batchIndex);
        }
        int dim = vectors.get(0).length;
        if (dim <= 0) {
            throw new IllegalStateException("Embedding provider returned zero-length vector at batch=" + batchIndex);
        }
        for (int i = 1; i < vectors.size(); i++) {
            int d = vectors.get(i).length;
            if (d != dim) {
                throw new IllegalStateException("Embedding dimension mismatch inside one batch: dim[0]=" + dim
                        + ", dim[" + i + "]=" + d + " at batch=" + batchIndex);
            }
        }
        return dim;
    }

    private static <T> List<List<T>> partition(List<T> items, int size) {
        List<List<T>> out = new ArrayList<>();
        for (int i = 0; i < items.size(); i += size) {
            out.add(new ArrayList<>(items.subList(i, Math.min(items.size(), i + size))));
        }
        return out;
    }

    private static List<Document> toSpringAiDocuments(List<RagDocument> batch) {
        List<Document> out = new ArrayList<>(batch.size());
        for (RagDocument d : batch) {
            Map<String, Object> meta = new HashMap<>();
            if (d.getMetadata() != null) {
                d.getMetadata().forEach((k, v) -> {
                    // Spring AI 的 Document builder 不接受 null 值元数据，这里显式跳过。
                    if (k != null && v != null) {
                        meta.put(k, v);
                    }
                });
            }
            out.add(Document.builder()
                    .id(d.getId())
                    .text(d.getContent())
                    .metadata(meta)
                    .build());
        }
        return out;
    }

    /** 供装配层拼日志用的人类可读描述。 */
    @Override
    public String toString() {
        return "SimpleVectorStoreIndexManager{state=" + state.get()
                + ", batches=" + batchCount
                + ", dimension=" + lockedDimension
                + ", batchSize=" + batchSize + '}';
    }
}
