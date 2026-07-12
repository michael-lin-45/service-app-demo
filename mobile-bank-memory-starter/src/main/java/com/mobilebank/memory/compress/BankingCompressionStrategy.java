package com.mobilebank.memory.compress;

import com.mobilebank.memory.message.MessageType;
import com.mobilebank.memory.message.MemoryRecord;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public class BankingCompressionStrategy implements MessageCompressionStrategy {

    private final Set<String> completedAgentIds = ConcurrentHashMap.newKeySet();
    private final Map<String, String> msgToAgentIdMap = new ConcurrentHashMap<>();
    private final List<MemoryRecord> pendingMessagesForAgent = new ArrayList<>();
    private final Object pendingLock = new Object();

    private final String businessAgentLevel;

    public BankingCompressionStrategy() { this(null); }

    public BankingCompressionStrategy(String businessAgentLevel) { this.businessAgentLevel = businessAgentLevel; }

    @Override
    public List<MemoryRecord> compress(List<MemoryRecord> messages, CompressionContext context) {
        if (businessAgentLevel == null || businessAgentLevel.isEmpty()) { return messages; }
        List<MemoryRecord> output = new ArrayList<>();
        for (MemoryRecord msg : messages) {
            String associatedAgentId = msgToAgentIdMap.get(msg.getUuid());
            if (associatedAgentId == null) { associatedAgentId = msg.getAgentId(); }
            if (MessageType.AGENT_SUMMARY.getValue().equals(msg.getMsgType())) { associatedAgentId = msg.getAgentId(); }
            boolean isCompletedBusiness = associatedAgentId != null && completedAgentIds.contains(associatedAgentId);
            if (isCompletedBusiness) {
                if (MessageType.AGENT_SUMMARY.getValue().equals(msg.getMsgType())) { output.add(msg); }
            } else {
                output.add(msg);
            }
        }
        return output;
    }

    @Override
    public void rebuildFromMessages(List<MemoryRecord> messages, CompressionContext context) {
        completedAgentIds.clear();
        msgToAgentIdMap.clear();
        if (businessAgentLevel == null || businessAgentLevel.isEmpty()) { return; }
        synchronized (pendingLock) {
            pendingMessagesForAgent.clear();
            for (MemoryRecord msg : messages) {
                if (MessageType.AGENT_SUMMARY.getValue().equals(msg.getMsgType()) && msg.getAgentId() != null) {
                    completedAgentIds.add(msg.getAgentId());
                }
                if (MessageType.USER.getValue().equals(msg.getMsgType()) ||
                    MessageType.ASSISTANT.getValue().equals(msg.getMsgType()) ||
                    MessageType.SYSTEM.getValue().equals(msg.getMsgType())) {
                    pendingMessagesForAgent.add(msg);
                } else if (businessAgentLevel.equals(msg.getAgentLevel()) && MessageType.AGENT.getValue().equals(msg.getMsgType())) {
                    for (MemoryRecord pendingMsg : pendingMessagesForAgent) {
                        msgToAgentIdMap.put(pendingMsg.getUuid(), msg.getAgentId());
                    }
                    pendingMessagesForAgent.clear();
                    msgToAgentIdMap.put(msg.getUuid(), msg.getAgentId());
                }
            }
        }
    }

    public void processMessage(MemoryRecord record) {
        if (MessageType.AGENT_SUMMARY.getValue().equals(record.getMsgType()) && record.getAgentId() != null) {
            completedAgentIds.add(record.getAgentId());
        }
        if (businessAgentLevel == null || businessAgentLevel.isEmpty()) { return; }
        synchronized (pendingLock) {
            if (MessageType.USER.getValue().equals(record.getMsgType()) ||
                MessageType.ASSISTANT.getValue().equals(record.getMsgType()) ||
                MessageType.SYSTEM.getValue().equals(record.getMsgType())) {
                pendingMessagesForAgent.add(record);
            } else if (businessAgentLevel.equals(record.getAgentLevel()) && MessageType.AGENT.getValue().equals(record.getMsgType())) {
                for (MemoryRecord pendingMsg : pendingMessagesForAgent) {
                    msgToAgentIdMap.put(pendingMsg.getUuid(), record.getAgentId());
                }
                pendingMessagesForAgent.clear();
                msgToAgentIdMap.put(record.getUuid(), record.getAgentId());
            }
        }
    }

    public void markBusinessCompleted(String agentId) { completedAgentIds.add(agentId); }
    public Set<String> getCompletedAgentIds() { return completedAgentIds; }
}
