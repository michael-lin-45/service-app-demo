package com.mobilebank.memory.message;

/**
 * 消息层级标识接口 - 定义消息层级的标准访问方式
 */
public interface MessageLevelIdentifier {
    String getLevelName();
    String getDescription();
}
