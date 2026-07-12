package com.mobilebank.memory.compress;

import com.mobilebank.memory.message.MemoryRecord;

import java.time.LocalDateTime;

public class CompensationRecord {

    private String id;
    private MemoryRecord memoryRecord;
    private String operationType;
    private int retryCount;
    private LocalDateTime createTime;
    private LocalDateTime lastRetryTime;
    private String errorMessage;

    public CompensationRecord(String id, MemoryRecord memoryRecord, String operationType) {
        this.id = id;
        this.memoryRecord = memoryRecord;
        this.operationType = operationType;
        this.retryCount = 0;
        this.createTime = LocalDateTime.now();
    }

    public String getId() { return id; }
    public MemoryRecord getMemoryRecord() { return memoryRecord; }
    public String getOperationType() { return operationType; }
    public int getRetryCount() { return retryCount; }
    public void incrementRetryCount() { this.retryCount++; }
    public LocalDateTime getCreateTime() { return createTime; }
    public LocalDateTime getLastRetryTime() { return lastRetryTime; }
    public void setLastRetryTime(LocalDateTime lastRetryTime) { this.lastRetryTime = lastRetryTime; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
}
