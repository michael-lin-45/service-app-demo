package com.mobileagent.app.workflow;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WealthInterpretCodeInTextTest {
    private final WealthInterpretGraphConfig graph = new WealthInterpretGraphConfig(
            null, null, null, null, null, null, null, null, false);

    @Test void sixDigitFundCodeSelectsThatCatalogProduct() {
        assertThat(graph.productCodedIn("Show me fund 519066").code()).isEqualTo("519066");
        assertThat(graph.productCodedIn("Show me fund 519066").name()).isEqualTo("汇添富蓝筹稳健混合");
    }

    @Test void ordinaryTextAndEmbeddedFragmentsDoNotSelectAProduct() {
        assertThat(graph.productCodedIn("Show me a fund")).isNull();
        assertThat(graph.productCodedIn("reference 5190660 later")).isNull();
    }
}
