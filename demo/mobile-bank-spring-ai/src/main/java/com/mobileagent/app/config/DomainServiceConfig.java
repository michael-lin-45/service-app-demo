package com.mobileagent.app.config;

import com.mobileagent.app.domain.AbstractDomainService;
import com.mobileagent.app.domain.ChatService;
import com.mobileagent.app.domain.DomainHandler;
import com.mobileagent.app.domain.MultiSubAgentDomainService;
import com.mobileagent.app.domain.SingleSubAgentDomainService;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.orchestration.OrchestrationAgent;
import com.mobileagent.app.router.subgraph.ContextRouter;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import com.mobileagent.app.router.subgraph.SubGraphResolver;
import com.mobileagent.app.router.subgraph.SubGraphRouter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * L1领域服务配置 - 用Builder构建SingleSubAgentDomainService/MultiSubAgentDomainService实例
 *
 * 替代旧的@Service注解式TransferService/BillService/WealthService。
 * 所有调用逻辑由基类提供，这里只做配置（意图、领域名、模板路径等）。
 *
 * 每个Bean构建后注册到DomainServiceRegistry，供BankController统一分发。
 *
 * D8: DomainStateAware beans 已删除 — DomainState 不再存储在 OverAllState,
 * 改由 MemorySessionStateStoreAdapter 委托到 MemorySessionState.params 管理。
 */
@Configuration
public class DomainServiceConfig {

    // ==================== 转账 (1-1: TRANSFER) ====================

    @Bean("transferDomainService")
    public SingleSubAgentDomainService transferDomainService(
            ContextRouter contextRouter,
            SubGraphRouter subGraphRouter,
            GraphExecutionEngine graphExecutionEngine,
            SubGraphRegistry subGraphRegistry,
            MemorySessionStateStoreAdapter globalSessionStore,
            DomainServiceRegistry domainServiceRegistry,
            @Value("${routing.history.l1-max-pairs:6}") int l1MaxPairs) {
        SingleSubAgentDomainService service = SingleSubAgentDomainService.builder()
                .domainName("转账")
                .logTag("TransferService")
                .domainKey("TRANSFER")
                .intent("TRANSFER")
                .intentDescription("转账操作")
                .contextRouter(contextRouter)
                .subGraphRouter(subGraphRouter)
                .graphExecutionEngine(graphExecutionEngine)
                .subGraphRegistry(subGraphRegistry)
                .globalSessionStore(globalSessionStore)
                .l1DomainPairs(l1MaxPairs)
                .build();
        domainServiceRegistry.register("TRANSFER", service);
        return service;
    }

    // ==================== 账单 (1-N: BILL_QUERY + BILL_ACCOUNT_QUERY) ====================

    @Bean("billDomainService")
    public MultiSubAgentDomainService billDomainService(
            ContextRouter contextRouter,
            SubGraphResolver intentResolver,
            GraphExecutionEngine graphExecutionEngine,
            SubGraphRegistry subGraphRegistry,
            MemorySessionStateStoreAdapter globalSessionStore,
            DomainServiceRegistry domainServiceRegistry,
            @Value("${routing.history.l1-max-pairs:6}") int l1MaxPairs) {
        MultiSubAgentDomainService service = MultiSubAgentDomainService.builder()
                .domainName("账单")
                .logTag("BillService")
                .domainKey("BILL")
                .contextRouter(contextRouter)
                .intentResolver(intentResolver)
                .graphExecutionEngine(graphExecutionEngine)
                .subGraphRegistry(subGraphRegistry)
                .globalSessionStore(globalSessionStore)
                .contextRoutingTemplatePath("prompts/l1-context-rules.st")
                .intentRoutingTemplatePath("prompts/l1-intention-rules.st")
                .rejectedMessage("该功能暂不支持，目前仅支持账单查询和账户余额查询")
                .handledIntents(List.of(
                        new AbstractDomainService.IntentInfo("BILL_QUERY", "账单明细查询"),
                        new AbstractDomainService.IntentInfo("BILL_ACCOUNT_QUERY", "账户余额查询")
                ))
                .maxSuspendedDepth(2)
                .suspendedExpireMinutes(20)
                .l1DomainPairs(l1MaxPairs)
                .build();
        domainServiceRegistry.register("BILL", service);
        return service;
    }

    // ==================== 理财 (1-N: WEALTH_FILTER + WEALTH_INTERPRET) ====================

    @Bean("wealthDomainService")
    public MultiSubAgentDomainService wealthDomainService(
            ContextRouter contextRouter,
            SubGraphResolver intentResolver,
            GraphExecutionEngine graphExecutionEngine,
            SubGraphRegistry subGraphRegistry,
            MemorySessionStateStoreAdapter globalSessionStore,
            DomainServiceRegistry domainServiceRegistry,
            @Value("${routing.history.l1-max-pairs:6}") int l1MaxPairs) {
        MultiSubAgentDomainService service = MultiSubAgentDomainService.builder()
                .domainName("理财")
                .logTag("WealthService")
                .domainKey("WEALTH")
                .contextRouter(contextRouter)
                .intentResolver(intentResolver)
                .graphExecutionEngine(graphExecutionEngine)
                .subGraphRegistry(subGraphRegistry)
                .globalSessionStore(globalSessionStore)
                .contextRoutingTemplatePath("prompts/l1-context-rules.st")
                .intentRoutingTemplatePath("prompts/l1-intention-rules.st")
                .rejectedMessage("该理财功能暂不支持，目前仅支持理财筛选、理财产品解读、购买理财产品、个性化投资推荐、风险评估和产品对比")
                .handledIntents(List.of(
                        new AbstractDomainService.IntentInfo("WEALTH_FILTER", "理财筛选"),
                        new AbstractDomainService.IntentInfo("WEALTH_INTERPRET", "理财产品解读"),
                        new AbstractDomainService.IntentInfo("WEALTH_PURCHASE", "购买理财产品"),
                        new AbstractDomainService.IntentInfo("WEALTH_RECOMMEND", "个性化投资推荐"),
                        new AbstractDomainService.IntentInfo("WEALTH_RISK_ASSESSMENT", "风险评估问卷"),
                        new AbstractDomainService.IntentInfo("WEALTH_PORTFOLIO_COMPARE", "产品/组合结构化对比")
                ))
                .maxSuspendedDepth(3)
                .suspendedExpireMinutes(20)
                .l1DomainPairs(l1MaxPairs)
                .build();
        domainServiceRegistry.register("WEALTH", service);
        return service;
    }

    // ==================== CHAT ====================

    @Bean
    public Object chatServiceRegistration(ChatService chatService, DomainServiceRegistry domainServiceRegistry) {
        domainServiceRegistry.register("CHAT", chatService);
        return Boolean.TRUE;
    }

    // ==================== ORCHESTRATION (多意图编排) ====================

    @Bean
    public Object orchestrationRegistration(OrchestrationAgent orchestrationAgent, DomainServiceRegistry domainServiceRegistry) {
        domainServiceRegistry.register("ORCHESTRATION", orchestrationAgent);
        return Boolean.TRUE;
    }
}
