package com.mobileagent.app.i18n;

import static org.assertj.core.api.Assertions.assertThat;

import com.mobileagent.app.mock.ProductCatalog;
import com.mobileagent.app.rag.adapter.SharedProductCatalogReader;
import java.util.List;
import org.junit.jupiter.api.Test;

class RecommendationSharedCatalogProjectionTest {

    @Test
    void chineseProjectionUsesSharedSnapshotFactsAndCodeIdentity() {
        ProductCatalog.Product shared = new ProductCatalog.Product(
                "WLB-WJ", "稳利宝稳健版", "固定收益", "理财", "全部", "R2", "共享风险标签",
                "9.9%", "共享期限", "共享费率", "共享起投", "共享资产", "1.0000", List.of("共享别名"));
        var snapshot = new SharedProductCatalogReader.CatalogSnapshot(
                "shared-catalog-v2", "source", "source-sha", "seed-sha", List.of(shared), true);

        String projected = RecommendationProjector.projectFromSharedCatalog(
                "根据风险偏好：\n- 稳利宝稳健版: 年化收益3.2%, 旧风险标签, 旧期限\n提醒", "稳健", "理财", "全部",
                snapshot, "zh-CN");

        assertThat(projected)
                .contains("年化收益9.9%")
                .contains("共享风险标签")
                .contains("共享期限")
                .doesNotContain("年化收益3.2%")
                .doesNotContain("旧风险标签");
        assertThat(RecommendationProjector.findProductFromLine(
                "- 旧展示名: Code WLB-WJ, Annualized Return 3.2%", snapshot.products()))
                .isSameAs(shared);
    }
}
