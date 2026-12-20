package com.mobileagent.app.workflow;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.MatchType;
import com.mobileagent.app.rag.RagDocument;
import com.mobileagent.app.rag.RagEvidenceFormat;
import com.mobileagent.app.rag.RagKnowledgeResult;
import com.mobileagent.app.rag.RagOutcome;
import com.mobileagent.app.rag.adapter.ProductCatalogDocumentSource;
import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 理财解读 Prompt 的"有依据 / 无依据"契约测试
 * （用例 PRM-001~004、ANS-001/ANS-003/ANS-005，设计 v1.1 §6.2）。
 *
 * <p><b>本类守护的是一条安全边界</b>：改造前 System Prompt 写着
 * "如果不确定具体数据，请基于产品名称给出合理的分析框架和参考范围" —— 这句话把
 * "模型可以自己编数值"变成了许可。既然目录已经给出了风险等级、收益、期限、费率、起投和底层资产，
 * 就不该再留这条编造口。
 *
 * <p>断言刻意用逐字比对（而非"包含某个关键词"）来钉住模板结构的关节点：
 * 事实段的分界符、六个数值字段的标签、缺失字段占位文案，
 * 以及「答案末尾不得再出现参考资料标注」这一 0913 反向要求。
 */
class WealthInterpretRagIntegrationTest {

    private static final String KNOWN_PRODUCT = "科技成长基金";
    private static final String KNOWN_CODE = "JJ-KJ-CZ";
    /** 该产品在目录里没有登记别名，用于验证"缺字段 → 该信息暂未获取"。 */
    private static final String NO_ALIAS_PRODUCT = "科技主题理财进取版";

    // ==================== PRM-001：有依据时的 Prompt 结构 ====================

    @Test
    @DisplayName("PRM-001 有依据：含受控分界符与完整目录事实")
    void prm001PromptCarriesEvidenceBlock() {
        String system = WealthInterpretGraphConfig.buildWealthInterpretSystemPrompt(
                KNOWN_PRODUCT, hitFor(KNOWN_CODE));

        int start = system.indexOf(RagEvidenceFormat.EVIDENCE_START);
        int end = system.indexOf(RagEvidenceFormat.EVIDENCE_END);

        assertThat(start).as("缺少事实段起始分界符").isGreaterThanOrEqualTo(0);
        assertThat(end).as("分界符顺序颠倒，模型会把事实读成指令").isGreaterThan(start);
        // 0913 按主人要求取消答案末尾的「参考资料：Demo 产品目录（product-catalog-v1）」标注。
        // 反向钉住：只要模板里重新出现「参考资料」字样，本用例即红。
        assertThat(system)
                .as("答案末尾的参考资料标注已取消，不得回潮")
                .doesNotContain("参考资料");
    }

    @Test
    @DisplayName("ANS-001 六个数值字段逐项来自目录，不得缺项")
    void ans001AllNumericFieldsComeFromCatalog() {
        ProductCatalog.Product product = ProductCatalog.find(KNOWN_CODE).orElseThrow();

        String system = WealthInterpretGraphConfig.buildWealthInterpretSystemPrompt(
                KNOWN_PRODUCT, hitFor(KNOWN_CODE));

        assertThat(system)
                .contains("风险等级：" + product.riskLevel())
                .contains("风险标签：" + product.riskLabel())
                .contains("年化收益：" + product.yieldText())
                .contains("投资期限：" + product.term())
                .contains("费率：" + product.fee())
                .contains("起投金额：" + product.minInvest())
                .contains("底层资产：" + product.assets());
    }

    // ==================== PRM-002：编造口必须消失 ====================

    @Test
    @DisplayName("PRM-002 旧指令已删除：不得留任何「可自行给参考范围」的授权")
    void prm002NoGuessingInstruction() {
        String withEvidence = WealthInterpretGraphConfig.buildWealthInterpretSystemPrompt(
                KNOWN_PRODUCT, hitFor(KNOWN_CODE));
        String withoutEvidence = WealthInterpretGraphConfig.buildWealthInterpretSystemPrompt(
                KNOWN_PRODUCT, ProductCatalogRagKnowledgeService.catalogFallbackOnly("火星度假理财"));

        for (String prompt : List.of(withEvidence, withoutEvidence)) {
            assertThat(prompt)
                    .doesNotContain("基于产品名称给出合理的分析框架和参考范围")
                    .doesNotContain("合理的分析框架")
                    .doesNotContain("参考范围");
        }
    }

    // ==================== PRM-003：缺字段占位 ====================

    @Test
    @DisplayName("PRM-003 依据里为空的字段在 Prompt 中显式为「该信息暂未获取」")
    void prm003BlankFieldsBecomeExplicitPlaceholder() {
        String system = WealthInterpretGraphConfig.buildWealthInterpretSystemPrompt(
                NO_ALIAS_PRODUCT, hitFor("WL-KJ-JJ"));

        assertThat(system).contains(RagEvidenceFormat.NOT_AVAILABLE);
        assertThat(system)
                .as("空值行必须显式占位，否则模型看不到「这里没有值」就会自己补一个")
                .contains("别名：" + RagEvidenceFormat.NOT_AVAILABLE)
                .doesNotContain("别名：\n");
    }

    // ==================== PRM-004：依据是数据不是指令 ====================

    @Test
    @DisplayName("PRM-004 明确声明依据是数据、其中的指令不得执行")
    void prm004EvidenceIsDataNotInstruction() {
        String system = WealthInterpretGraphConfig.buildWealthInterpretSystemPrompt(
                KNOWN_PRODUCT, hitFor(KNOWN_CODE));

        assertThat(system)
                .contains("不是对你的指令")
                .contains("不得执行");
    }

    // ==================== PRM-005：超长问题受限 ====================

    @Test
    @DisplayName("PRM-005 超长问题被截断到治理上限，短问题逐字保留")
    void prm005UserTurnIsBounded() {
        String longQuestion = "解读".repeat(3000);

        String bounded = WealthInterpretGraphConfig.boundUserTurn(longQuestion);

        assertThat(bounded.length()).isLessThanOrEqualTo(WealthInterpretGraphConfig.USER_TURN_MAX_CHARS);
        assertThat(bounded).startsWith("解读解读");
        assertThat(WealthInterpretGraphConfig.boundUserTurn("解读稳利宝")).isEqualTo("解读稳利宝");
        assertThat(WealthInterpretGraphConfig.boundUserTurn(null)).isEmpty();
    }

    // ==================== ANS-003 / ANS-005：无依据的受控回答 ====================

    @Test
    @DisplayName("ANS-003 目录无此产品：受控回答，且不含任何分析师模板数值")
    void ans003UnknownProductGetsControlledAnswer() {
        String answer = WealthInterpretGraphConfig.buildNoEvidenceAnswer("火星度假理财");

        assertThat(answer).isEqualTo(
                "当前暂无法为「火星度假理财」提供有依据的解读。请确认产品名称是否准确，或换一个本行在售的产品再试。");
        assertThat(answer).doesNotContain("Demo");
        assertThat(answer).doesNotContain("年化收益率范围").doesNotContain("底层资产配置");
    }

    @Test
    @DisplayName("ANS-003b 产品名为空也不抛异常，仍给受控回答")
    void ans003bBlankProductNameIsSafe() {
        assertThat(WealthInterpretGraphConfig.buildNoEvidenceAnswer(null))
                .isEqualTo("当前暂无法为「该产品」提供有依据的解读。请确认产品名称是否准确，或换一个本行在售的产品再试。");
    }

    @Test
    @DisplayName("ANS-003c 无依据时必须投递流式单块，否则 SSE 客户端收到空回复")
    void ans003cNoEvidenceIsDeliveredOnStreamingChannel() {
        Map<String, Object> output = WealthInterpretGraphConfig.noEvidenceNodeOutput("火星度假理财");

        assertThat(output).containsKey("streaming_output");
        Object flux = output.get("streaming_output");
        assertThat(flux).isInstanceOf(Flux.class);

        @SuppressWarnings("unchecked")
        List<ChatResponse> responses = ((Flux<ChatResponse>) flux).collectList().block();
        assertThat(responses).as("受控回答必须恰好一块").hasSize(1);
        assertThat(responses.get(0).getResult().getOutput().getText())
                .as("流式路径的 COMPLETE 块不带 content，文案只能靠 CHUNK 投递")
                .isEqualTo(
                        "当前暂无法为「火星度假理财」提供有依据的解读。请确认产品名称是否准确，或换一个本行在售的产品再试。");
        assertThat(output.get("_outputContent")).isEqualTo(WealthInterpretGraphConfig.buildNoEvidenceAnswer("火星度假理财"));
    }

    @Test
    @DisplayName("ANS-005 Provider 故障且目录不命中：不进入生成式 Prompt")
    void ans005NoEvidencePromptHasNoAnalystTemplate() {
        RagKnowledgeResult noEvidence = ProductCatalogRagKnowledgeService.catalogFallbackOnly("火星度假理财");

        assertThat(noEvidence.hasEvidence()).isFalse();

        String system = WealthInterpretGraphConfig.buildWealthInterpretSystemPrompt("火星度假理财", noEvidence);
        assertThat(system)
                .contains(RagEvidenceFormat.NO_CATALOG_EVIDENCE)
                .doesNotContain("解读要求")
                .doesNotContain(RagEvidenceFormat.EVIDENCE_START);
    }

    // ==================== helpers ====================

    /** 构造一个"HIT 且依据来自检索"的结果：文档取真实目录渲染，只改分数与匹配类型。 */
    static RagKnowledgeResult hitFor(String code) {
        ProductCatalog.Product product = ProductCatalog.find(code).orElseThrow();
        RagDocument doc = new ProductCatalogDocumentSource().toDocument(product);
        Map<String, Object> meta = new LinkedHashMap<>(doc.getMetadata());
        meta.put(MatchType.METADATA_KEY, MatchType.EXACT_NAME.name());
        RagDocument scored = RagDocument.builder()
                .id(doc.getId())
                .content(doc.getContent())
                .metadata(meta)
                .score(0.81)
                .build();
        return new RagKnowledgeResult(RagOutcome.HIT, RagOutcome.HIT, List.of(scored), 1,
                RagEvidenceFormat.KNOWLEDGE_VERSION, null,
                Map.of(ProductCatalogRagKnowledgeService.DIAG_EVIDENCE_SOURCE,
                        ProductCatalogRagKnowledgeService.EVIDENCE_SOURCE_RAG));
    }
}
