package com.mobileagent.app.execution;

import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SuppressWarnings("deprecation")
class GraphExecutionEngineStreamingOutputTest {

    @Test
    void currentMessageOutputTakesPrecedenceOverTheLegacyChunkAccessor() {
        StreamingOutput<?> output = mock(StreamingOutput.class);
        when(output.message()).thenReturn(new AssistantMessage("current chunk"));

        assertThat(GraphExecutionEngine.streamingChunk(output)).isEqualTo("current chunk");
        verify(output, never()).chunk();
    }

    @Test
    void explicitGraphNodeChunkRemainsCompatibleWhenNoMessageExists() {
        StreamingOutput<?> output = mock(StreamingOutput.class);
        when(output.chunk()).thenReturn("legacy graph chunk");

        assertThat(GraphExecutionEngine.streamingChunk(output)).isEqualTo("legacy graph chunk");
    }
}
