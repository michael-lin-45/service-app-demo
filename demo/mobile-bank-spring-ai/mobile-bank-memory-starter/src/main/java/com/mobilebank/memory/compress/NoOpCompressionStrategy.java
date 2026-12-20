package com.mobilebank.memory.compress;

import com.mobilebank.memory.message.MemoryRecord;

import java.util.List;

/**
 * 默认压缩策略 - 不进行任何压缩，返回所有消息
 */
public class NoOpCompressionStrategy implements MessageCompressionStrategy {

    @Override
    public List<MemoryRecord> compress(List<MemoryRecord> messages, CompressionContext context) {
        return messages;
    }

    @Override
    public void rebuildFromMessages(List<MemoryRecord> messages, CompressionContext context) {
    }
}
