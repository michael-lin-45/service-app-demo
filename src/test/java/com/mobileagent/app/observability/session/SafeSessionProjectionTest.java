package com.mobileagent.app.observability.session;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * SafeSessionProjection 投影字段契约测试。
 *
 * <p>0914 回归：观测后端 {@code SessionEventIngestService.validateCurrentContract} 对
 * safe_projection 中长度 &gt; 512 的字符串返回 {@code SAFE_PROJECTION_VALUE_TOO_LONG}，
 * 事件被判永久失败（HTTP 400 → outbox DEAD、不重试），整轮会话在观测平台消失。
 * 原实现 {@code substring(0, 512) + "…"} 产出 513 字符，正好触发该拒绝。
 */
class SafeSessionProjectionTest {

    @Test
    @DisplayName("超长文本被截断后总长度必须 <= 512（含省略号）")
    void truncatesWithinBackendLimit() {
        String long1k = "回".repeat(1000);
        String result = SafeSessionProjection.sanitize(long1k);

        assertThat(result.length())
                .as("投影字段长度不得超过观测后端 512 上限")
                .isLessThanOrEqualTo(SafeSessionProjection.MAX_LENGTH);
        assertThat(result.length()).isEqualTo(SafeSessionProjection.MAX_LENGTH);
        assertThat(result).endsWith("…");
    }

    @Test
    @DisplayName("刚好 513 字符的输入是原缺陷的触发点，必须被收敛到 512")
    void truncatesExactOffByOneCase() {
        String input = "a".repeat(513);
        String result = SafeSessionProjection.sanitize(input);

        assertThat(result.length()).isEqualTo(512);
        assertThat(result).isEqualTo("a".repeat(511) + "…");
    }

    @Test
    @DisplayName("恰好 512 字符不截断、不加省略号")
    void keepsExactlyAtLimit() {
        String input = "b".repeat(512);
        String result = SafeSessionProjection.sanitize(input);

        assertThat(result).isEqualTo(input);
        assertThat(result).doesNotEndWith("…");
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
