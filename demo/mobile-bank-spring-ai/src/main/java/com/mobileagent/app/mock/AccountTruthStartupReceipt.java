package com.mobileagent.app.mock;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

/**
 * 启动回执：输出账户真源实际解析到的**绝对路径**与该文件 sha256，供窗口侧对账
 * （确认两栈是否真的指向同一份 {@code customer_risk.db}）。
 *
 * <p>固定格式：{@code [AccountTruth] receipt db=<绝对路径> sha256=<64 hex> source=<CONFIGURED|AUTO_DISCOVERED|NONE>
 * origin=<COMMAND_LINE|ENVIRONMENT_VARIABLE|SYSTEM_PROPERTY|AUTO_DISCOVERY|NONE>}；
 * 不可用时输出 {@code db=UNAVAILABLE sha256=- source=NONE}。不抛异常、不阻断启动。</p>
 */
@Component
@Slf4j
public class AccountTruthStartupReceipt implements ApplicationListener<ApplicationReadyEvent> {

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        AccountTruthProvider.ResolvedLocation location = AccountTruthProvider.resolveLocation();
        if (!location.available()) {
            log.warn("[AccountTruth] receipt db=UNAVAILABLE sha256=- source=NONE origin={}", location.origin());
            return;
        }
        log.info("[AccountTruth] receipt db={} sha256={} source={} origin={}",
                location.path(), location.sha256(), location.source(), location.origin());
    }
}
