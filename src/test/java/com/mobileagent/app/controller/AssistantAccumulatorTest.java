package com.mobileagent.app.controller;

import java.util.concurrent.atomic.AtomicReference;

import com.mobileagent.app.data.StreamChunk;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class AssistantAccumulatorTest {
    @Test
    void terminalBodyReplacesCurrentSegmentAndKeepsEarlierVisibleSegments() {
        var store = mock(MemorySessionStateStoreAdapter.class);
        var accumulator = new BankController.AssistantAccumulator(
                "session", store, new AtomicReference<>("WEALTH"), false);
        accumulator.onChunk(StreamChunk.chunk("WEALTH", "先前产品信息"));
        accumulator.onChunk(StreamChunk.streamingDone("WEALTH"));
        accumulator.onChunk(StreamChunk.chunk("WEALTH", "生成摘要"));
        accumulator.onChunk(StreamChunk.thinkingDone("WEALTH"));
        accumulator.onChunk(StreamChunk.complete("WEALTH", "已记录的实际结果：328650"));
        accumulator.onChunk(StreamChunk.streamingDone("WEALTH"));

        assertThat(accumulator.getFullReply()).isEqualTo("先前产品信息\n\n已记录的实际结果：328650");
        verify(store).addAssistantMessage("session", "先前产品信息");
        verify(store).addAssistantMessage("session", "已记录的实际结果：328650");
        verify(store, never()).addAssistantMessage("session", "生成摘要");
    }
}
