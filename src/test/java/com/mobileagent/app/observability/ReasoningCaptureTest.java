package com.mobileagent.app.observability;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * R 轨推理元数据旁路嗅探的单元测试。
 *
 * <p>只验证「读到了什么元数据」，不涉及真实供应商调用；真实正控见
 * tmp/test/a-track-local-stack/evidence/ 下脱敏存档的原始 SSE。</p>
 */
class ReasoningCaptureTest {

    @Test
    void countsReasoningContentFragmentsAcrossChunkBoundary() {
        ReasoningCapture.Snapshot snapshot = ReasoningCapture.sniffText(
                ReasoningCapture.Provider.OPENAI_COMPAT_REASONING_CONTENT, false,
                "data: {\"choices\":[{\"delta\":{\"reasoning_cont",
                "ent\":\"先看\",\"role\":\"assistant\"}}]}\n\n",
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"再看\"}}]}\n\n");

        assertTrue(snapshot.sawField());
        assertEquals(2, snapshot.fragments());
        assertEquals(0, snapshot.emptyFragments());
        assertTrue(snapshot.firstOffsetMs() >= 0);
        assertTrue(snapshot.lastOffsetMs() >= snapshot.firstOffsetMs());
    }

    @Test
    void countsVendorObservedReasoningKey() {
        ReasoningCapture.Snapshot snapshot = ReasoningCapture.sniffText(
                "data: {\"choices\":[{\"delta\":{\"reasoning\":\"我们\"}}]}\n\n",
                "data: {\"choices\":[{\"delta\":{\"reasoning\":\"要求只输出\"}}]}\n\n");

        assertTrue(snapshot.sawField());
        assertEquals(2, snapshot.fragments());
    }

    @Test
    void ignoresReasoningTokenUsageField() {
        ReasoningCapture.Snapshot snapshot = ReasoningCapture.sniffText(
                "data: {\"usage\":{\"completion_tokens_details\":{\"reasoning_tokens\":12}}}");

        assertFalse(snapshot.sawField());
        assertEquals(0, snapshot.fragments());
    }

    @Test
    void marksEmptyReasoningValueWithoutCountingFragment() {
        ReasoningCapture.Snapshot snapshot = ReasoningCapture.sniffText(
                "data: {\"choices\":[{\"delta\":{\"reasoning\":\"\"}}]}");

        assertTrue(snapshot.sawField());
        assertEquals(0, snapshot.fragments());
        assertEquals(1, snapshot.emptyFragments());
    }

    @Test
    void reportsNoFieldWhenProviderReturnsOnlyContent() {
        ReasoningCapture.Snapshot snapshot = ReasoningCapture.sniffText(
                "data: {\"choices\":[{\"delta\":{\"content\":\"稳健型产品应关注回撤与久期\"}}]}");

        assertFalse(snapshot.sawField());
        assertEquals(0, snapshot.fragments());
    }
    @Test
    void rejectsWrongAliasAndNestedMirrorsAndProducesOnlyControlledTopics() {
        var result = ReasoningCapture.sniffText(ReasoningCapture.Provider.SENSENOVA, true,
                "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"收益率\"}}]}\n\n",
                "data: {\"choices\":[{\"delta\":{\"tool\":{\"reasoning\":\"赎回\"}}}]}\n\n",
                "data: {\"choices\":[{\"delta\":{\"reasoning\":\"PRIVATE 风险\"}}]}\n\n",
                "data: {\"choices\":[{\"delta\":{\"reasoning\":\"等级和回撤\"}}]}\n\n");
        assertEquals(2, result.fragments());
        assertEquals("推理片段提及：风险承受能力、波动风险。", result.summary());
    }

    @Test
    void readsSplitUtf8AndMultilineSseAfterDiscardingOversizedFrame() {
        var sink = new ReasoningCapture.Sink(ReasoningCapture.Provider.SENSENOVA, true, true);
        sink.feed(("data:" + " ".repeat(65536) + "\ndata: {\"choices\":[{\"delta\":{\"reasoning\":\"赎回\"}}]}\n\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        byte[] good = ("data: {\"choices\":[\n" + "data: {\"delta\":{\"reasoning\":\"回撤\"}}]}\r\n\r\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        for (byte b : good) sink.feed(new byte[]{b});
        assertEquals(1, sink.snapshot().fragments());
        assertEquals("推理片段提及：波动风险。", sink.snapshot().summary());
    }
}
