package com.bankdemo.jiuwen.workflow;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ProductInterpretationPresentationTest {
    private static final String FACTS = """
            产品名称：共享源产品
            产品编码：519066
            产品类型：基金
            投资方向：全部
            风险等级：R2
            风险标签：中低风险
            年化收益：3.5%~4.5%
            投资期限：灵活申赎
            费率：0.12%
            起投金额：100元
            底层资产：蓝筹股+债券
            """;

    @Test void presentsSameNineFieldsFromTheRunDocumentWithoutSubtypeInference() {
        var facts = ProductInterpretationPresentation.fields(FACTS, "519066");
        var cards = ProductInterpretationPresentation.cards(Map.of("catalogFields", facts));
        assertEquals(2, cards.size());
        var fields = (List<Map<String, Object>>) cards.get(1).get("fields");
        assertEquals(9, fields.size());
        assertEquals("基金（全部方向）", fields.get(1).get("value"));
        assertTrue(fields.stream().anyMatch(f -> f.get("value").equals("追求稳健收益、能承受极小波动的投资者，且对资金灵活性要求较高")));
        var product = ((List<Map<String, Object>>) cards.get(0).get("products")).get(0);
        assertEquals("共享源产品", product.get("name"));
        assertEquals(false, product.get("buyEnabled"));
    }

    @Test void missingDuplicateOrWrongProductEvidenceDoesNotCreateCards() {
        assertTrue(ProductInterpretationPresentation.fields(FACTS, "OTHER").isEmpty());
        assertTrue(ProductInterpretationPresentation.fields(FACTS + "产品类型：股票\n", "519066").isEmpty());
        assertTrue(ProductInterpretationPresentation.fields(FACTS.replace("费率：0.12%", ""), "519066").isEmpty());
        assertTrue(ProductInterpretationPresentation.cards(Map.of()).isEmpty());
    }

    @Test void supplementalTextPrecedesTheUnchangedOriginalFootnote() {
        String citation = "\n\n参考资料：version · product:519066 · source";
        assertEquals(FACTS + "\n\n补充" + citation,
                ProductInterpretationPresentation.supplement(FACTS + citation, "补充"));
    }
}
