package com.mobileagent.app.memory;

import com.mobileagent.app.memory.model.DomainState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * InMemorySessionStateStore 单元测试 — 验证 SessionStateStore 接口语义
 *
 * <p>覆盖：graphThreadId CRUD、DomainState CRUD、lastDomain 过期逻辑、会话过期/清除、domainKeyFromStateKey 转换
 */
class InMemorySessionStateStoreTest {

    private InMemorySessionStateStore store;

    @BeforeEach
    void setUp() {
        store = new InMemorySessionStateStore();
    }

    // ==================== graphThreadId ====================

    @Test
    void graphThreadId_saveAndGet() {
        store.saveGraphThreadId("sess-1", "thread-abc");
        assertThat(store.getGraphThreadId("sess-1")).isEqualTo("thread-abc");
    }

    @Test
    void graphThreadId_notExist_returnsNull() {
        assertThat(store.getGraphThreadId("non-existent")).isNull();
    }

    @Test
    void graphThreadId_remove() {
        store.saveGraphThreadId("sess-1", "thread-abc");
        store.removeGraphThreadId("sess-1");
        assertThat(store.getGraphThreadId("sess-1")).isNull();
    }

    @Test
    void graphThreadId_removeNonExistent_noError() {
        store.removeGraphThreadId("non-existent"); // should not throw
    }

    // ==================== DomainState ====================

    @Test
    void domainState_updateAndGet() {
        AtomicReference<String> capturedDomain = new AtomicReference<>();
        store.updateDomainState("sess-1", "_transferState", ds -> {
            capturedDomain.set(ds.getDomain());
        });
        assertThat(capturedDomain.get()).isEqualTo("TRANSFER");

        DomainState retrieved = store.getDomainState("sess-1", "_transferState");
        assertThat(retrieved).isNotNull();
        assertThat(retrieved.getDomain()).isEqualTo("TRANSFER");
    }

    @Test
    void domainState_notExist_returnsNull() {
        assertThat(store.getDomainState("non-existent", "_transferState")).isNull();
    }

    @Test
    void domainState_updateAccumulates() {
        store.updateDomainState("sess-1", "_transferState", ds -> {
            ds.getActiveAgent(); // triggers lazy init
        });
        store.updateDomainState("sess-1", "_transferState", ds -> {
            ds.setActiveAgent(new com.mobileagent.app.memory.model.ActiveAgentInfo("TRANSFER", "t-1", 100L, 200L));
        });

        DomainState ds = store.getDomainState("sess-1", "_transferState");
        assertThat(ds).isNotNull();
        assertThat(ds.getActiveAgent()).isNotNull();
        assertThat(ds.getActiveAgent().getIntent()).isEqualTo("TRANSFER");
    }

    @Test
    void domainState_differentDomains_isolated() {
        store.updateDomainState("sess-1", "_transferState", ds -> {});
        store.updateDomainState("sess-1", "_wealthState", ds -> {});

        DomainState transfer = store.getDomainState("sess-1", "_transferState");
        DomainState wealth = store.getDomainState("sess-1", "_wealthState");

        assertThat(transfer.getDomain()).isEqualTo("TRANSFER");
        assertThat(wealth.getDomain()).isEqualTo("WEALTH");
    }

    // ==================== lastDomain ====================

    @Test
    void lastDomain_setAndGet() {
        long futureExpiry = System.currentTimeMillis() + 60_000;
        store.setLastDomain("sess-1", "TRANSFER", futureExpiry);
        assertThat(store.getLastDomain("sess-1")).isEqualTo("TRANSFER");
    }

    @Test
    void lastDomain_expired_returnsNull() {
        long pastExpiry = System.currentTimeMillis() - 1;
        store.setLastDomain("sess-1", "TRANSFER", pastExpiry);
        assertThat(store.getLastDomain("sess-1")).isNull();
    }

    @Test
    void lastDomain_clear() {
        long futureExpiry = System.currentTimeMillis() + 60_000;
        store.setLastDomain("sess-1", "TRANSFER", futureExpiry);
        store.clearLastDomain("sess-1");
        assertThat(store.getLastDomain("sess-1")).isNull();
    }

    @Test
    void lastDomain_notExist_returnsNull() {
        assertThat(store.getLastDomain("non-existent")).isNull();
    }

    // ==================== 会话级操作 ====================

    @Test
    void touchSession_refreshesActivity() {
        store.saveGraphThreadId("sess-1", "thread-1");
        // touch should not throw and should keep session alive
        store.touchSession("sess-1");
        assertThat(store.getGraphThreadId("sess-1")).isEqualTo("thread-1");
    }

    @Test
    void clearSession_removesAllData() {
        store.saveGraphThreadId("sess-1", "thread-1");
        store.updateDomainState("sess-1", "_transferState", ds -> {});
        store.setLastDomain("sess-1", "TRANSFER", System.currentTimeMillis() + 60_000);

        store.clearSession("sess-1");

        assertThat(store.getGraphThreadId("sess-1")).isNull();
        assertThat(store.getDomainState("sess-1", "_transferState")).isNull();
        assertThat(store.getLastDomain("sess-1")).isNull();
    }

    // ==================== domainKeyFromStateKey ====================

    @Test
    void domainKeyFromStateKey_standardFormat() {
        assertThat(InMemorySessionStateStore.domainKeyFromStateKey("_transferState")).isEqualTo("TRANSFER");
        assertThat(InMemorySessionStateStore.domainKeyFromStateKey("_wealthState")).isEqualTo("WEALTH");
        assertThat(InMemorySessionStateStore.domainKeyFromStateKey("_billState")).isEqualTo("BILL");
    }

    @Test
    void domainKeyFromStateKey_nonStandardFormat_returnsAsIs() {
        assertThat(InMemorySessionStateStore.domainKeyFromStateKey("TRANSFER")).isEqualTo("TRANSFER");
        assertThat(InMemorySessionStateStore.domainKeyFromStateKey("custom")).isEqualTo("custom");
    }
}
