package com.mobileagent.app.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 银行客户配置 — 从 application.yml banking.customer 读取。
 *
 * <p>当前从 yml 配置读取（demo 阶段），后续重构为 sessionId 关联用户身份。
 *
 * <p>配置示例（application.yml）：
 * <pre>
 * banking:
 *   customer:
 *     name: 沈砚
 *     customer-id: 沈砚
 *     customer-type: NATURAL_RETAIL
 *     channel: MOBILE_BANKING
 * </pre>
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "banking.customer")
public class BankingCustomerProperties {

    /** 客户姓名 */
    private String name = "沈砚";

    /** 客户ID（用于 Python 脚本 --customer-id 参数） */
    private String customerId = "沈砚";

    /** 客户类型 */
    private String customerType = "NATURAL_RETAIL";

    /** 渠道 */
    private String channel = "MOBILE_BANKING";
}
