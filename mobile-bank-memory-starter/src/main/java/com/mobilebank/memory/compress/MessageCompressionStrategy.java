package com.mobilebank.memory.compress;

import com.mobilebank.memory.message.MemoryRecord;

import java.util.List;

/**
 * 消息压缩策略接口 - 用于在构建上下文时对消息进行过滤和压缩
 */
public interface MessageCompressionStrategy {

    List<MemoryRecord> compress(List<MemoryRecord> messages, CompressionContext context);

    void rebuildFromMessages(List<MemoryRecord> messages, CompressionContext context);

    class CompressionContext {
        private String businessDomain;
        private String messageLevel;

        public CompressionContext() {}

        public CompressionContext(String businessDomain, String messageLevel) {
            this.businessDomain = businessDomain;
            this.messageLevel = messageLevel;
        }

        public String getBusinessDomain() { return businessDomain; }
        public void setBusinessDomain(String businessDomain) { this.businessDomain = businessDomain; }
        public String getMessageLevel() { return messageLevel; }
        public void setMessageLevel(String messageLevel) { this.messageLevel = messageLevel; }
    }
}
