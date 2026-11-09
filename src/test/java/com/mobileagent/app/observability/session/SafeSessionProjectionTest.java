package com.mobileagent.app.observability.session;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * SafeSessionProjection 投影字段契约测试。
 *
 * <p>0914 回归：观测后端 {@code SessionEventIngestService.validateCurrentContract} 对
 * safe_projection 中长度 &gt; 8192 的字符串返回 {@code SAFE_PROJECTION_VALUE_TOO_LONG}，
 * 事件被判永久失败（HTTP 400 → outbox DEAD、不重试），整轮会话在观测平台消失。
 * 上限已由 512 提升到 8192；截断实现仍须保证总长度不超过该上限（含省略号）。
 */
class SafeSessionProjectionTest {

    @Test
    @DisplayName("超长文本被截断后总长度必须 <= 8192（含省略号）")
    void truncatesWithinBackendLimit() {
        String long1k = "回".repeat(9000);
        String result = SafeSessionProjection.sanitize(long1k);

        assertThat(result.length())
                .as("投影字段长度不得超过观测后端 8192 上限")
                .isLessThanOrEqualTo(SafeSessionProjection.MAX_LENGTH);
        assertThat(result.length()).isEqualTo(SafeSessionProjection.MAX_LENGTH);
        assertThat(result).endsWith("…");
    }

    @Test
    @DisplayName("刚好 8193 字符的输入必须被收敛到 8192")
    void truncatesExactOffByOneCase() {
        String input = "a".repeat(8193);
        String result = SafeSessionProjection.sanitize(input);

        assertThat(result.length()).isEqualTo(8192);
        assertThat(result).isEqualTo("a".repeat(8191) + "…");
    }

    @Test
    @DisplayName("恰好 8192 字符不截断、不加省略号")
    void keepsExactlyAtLimit() {
        String input = "b".repeat(8192);
        String result = SafeSessionProjection.sanitize(input);

        assertThat(result).isEqualTo(input);
        assertThat(result).doesNotEndWith("…");
    }

    @Test
    @DisplayName("512 字符的长回复不再被截断，保留业务事实")
    void keepsReplyAboveOldLimit() {
        String input = "c".repeat(600);

        assertThat(SafeSessionProjection.sanitize(input)).isEqualTo(input);
    }

    @Test
    @DisplayName("短文本原样返回")
    void keepsShortText() {
        assertThat(SafeSessionProjection.sanitize("查一下余额")).isEqualTo("查一下余额");
    }

    @Test
    @DisplayName("null / 空白返回空串")
    void blankBecomesEmpty() {
        assertThat(SafeSessionProjection.sanitize(null)).isEmpty();
        assertThat(SafeSessionProjection.sanitize("   ")).isEmpty();
    }

    @Test
    @DisplayName("手机号脱敏，且不改变长度上限")
    void masksPhone() {
        assertThat(SafeSessionProjection.sanitize("我的手机号是13812345678")).isEqualTo("我的手机号是138****5678");
    }

    @Test
    @DisplayName("卡号类长数字脱敏")
    void masksLongNumbers() {
        assertThat(SafeSessionProjection.sanitize("卡号6222021234567890123"))
                .isEqualTo("卡号***************0123");
    }
}
