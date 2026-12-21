package com.mobileagent.app.rag.adapter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.mock.ProductSelection;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BankProductsTest {
    @Test void selectionUsesCatalogAndRiskCeiling() {
        assertEquals(java.util.List.of("HTF-WJ"), ProductSelection.select("稳健", "基金", null, true).codes());
        assertEquals(java.util.List.of("WLB-WJ"), ProductSelection.select("steady", "理财", null, true).codes());
        assertFalse(ProductSelection.select("保守", null, null, true).codes().contains("HTF-WJ"));
    }

    @Test void sortsVectorsByInputIndexAndNormalizes() throws Exception {
        var input = new ObjectMapper().readTree("""
                [{"index":1,"embedding":[0,2]},{"index":0,"embedding":[3,4]}]
                """);
        var rows = XfyunVectorRetriever.vectors(input, 2);
        assertArrayEquals(new double[]{.6,.8}, rows[0], 1e-10);
        assertArrayEquals(new double[]{0,1}, rows[1], 1e-10);
    }

    @Test void rejectsDuplicateIncompleteOrInvalidEmbeddings() throws Exception {
        var json = new ObjectMapper();
        for (String value : java.util.List.of("[]","[{}]",
                "[{\"index\":0,\"embedding\":[0]}]",
                "[{\"index\":0,\"embedding\":[1]},{\"index\":0,\"embedding\":[1]}]")) {
            var rows = json.readTree(value);
            assertThrows(IllegalStateException.class, () -> XfyunVectorRetriever.vectors(rows, Math.max(1, rows.size())));
        }
    }
}
