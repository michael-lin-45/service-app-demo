package com.mobileagent.app.banking;

/**
 * 账户数据源不可达（库路径未配置、文件不存在、连接/查询失败、缺表缺列）。
 *
 * <p>与「库可达但客户确实没有 ACTIVE 账户」严格区分：后者返回空列表（HTTP 200），
 * 前者必须如实报错（HTTP 503），不得用空列表冒充「无账户」。</p>
 */
public class AccountSourceUnavailableException extends RuntimeException {

    public AccountSourceUnavailableException(String message) {
        super(message);
    }
}
