package com.mobileagent.app.config;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.domain.AbstractDomainService;
import com.mobileagent.app.domain.MultiSubAgentDomainService;
import com.mobileagent.app.execution.GraphExecutionEngine;
import com.mobileagent.app.memory.MemorySessionStateStoreAdapter;
import com.mobileagent.app.router.registry.DomainServiceRegistry;
import com.mobileagent.app.router.registry.SubGraphRegistry;
import com.mobileagent.app.router.subgraph.ContextRouter;
import com.mobileagent.app.router.subgraph.SubGraphResolver;
import com.mobileagent.app.workflow.PortfolioCompareGraphConfig;
import com.mobileagent.app.workflow.RiskAssessmentGraphConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.FileSystemResource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 理财领域装配一致性：动态能力说明、领域归属、实际执行入口三处必须覆盖同一组意图。
 *
 * 回归背景：handledIntents 缺 WEALTH_RISK_ASSESSMENT / WEALTH_PORTFOLIO_COMPARE 时，
 * L1 能把这两个意图解析出来，但随后被 "not in handledIntents" 重路由到 CHAT。
 */
class WealthDomainAssemblyTest {

    private SubGraphRegistry subGraphRegistry;
    private DomainServiceRegistry domainServiceRegistry;
    private MultiSubAgentDomainService wealth;

    @BeforeEach
    void setUp() throws Exception {
        SubGraphProperties props = loadRoutingProperties();
        subGraphRegistry = new SubGraphRegistry(props);
        subGraphRegistry.init();
        subGraphRegistry.bindGraph("WEALTH_RISK_ASSESSMENT", mock(CompiledGraph.class));
        subGraphRegistry.bindGraph("WEALTH_PORTFOLIO_COMPARE", mock(CompiledGraph.class));
        domainServiceRegistry = new DomainServiceRegistry();
        wealth = new DomainServiceConfig().wealthDomainService(
                mock(ContextRouter.class),
                mock(SubGraphResolver.class),
                mock(GraphExecutionEngine.class),
                subGraphRegistry,
                mock(MemorySessionStateStoreAdapter.class),
                domainServiceRegistry,
                6);
    }

    @Test
    void handledIntentsCoverEveryRoutableWealthIntent() {
        assertThat(wealth.getHandledIntents())
                .extracting(AbstractDomainService.IntentInfo::getIntentName)
                .contains("WEALTH_FILTER", "WEALTH_INTERPRET", "WEALTH_PURCHASE",
                        "WEALTH_RECOMMEND", "WEALTH_RISK_ASSESSMENT", "WEALTH_PORTFOLIO_COMPARE");
    }

    @Test
    void domainOwnershipResolvesRiskAndCompareToWealth() {
        assertThat(domainServiceRegistry.findDomainForIntent("WEALTH_RISK_ASSESSMENT")).isEqualTo("WEALTH");
        assertThat(domainServiceRegistry.findDomainForIntent("WEALTH_PORTFOLIO_COMPARE")).isEqualTo("WEALTH");
    }

    @Test
    void dynamicScopeDescriptionListsRiskAndCompareWithTheirScopes() {
        List<String> names = wealth.getHandledIntents().stream()
                .map(AbstractDomainService.IntentInfo::getIntentName).toList();
        String description = subGraphRegistry.getDomainIntentScopeDescription(names);

        assertThat(description).contains("WEALTH_RISK_ASSESSMENT", "WEALTH_PORTFOLIO_COMPARE");
        assertThat(description).contains("合规要求的标准化问卷");
        assertThat(description).contains("多维度对比产品或组合");
    }

    @Test
    void executionEntryHasBoundGraphForRiskAndCompare() {
        assertThat(subGraphRegistry.getGraph("WEALTH_RISK_ASSESSMENT")).isNotNull();
        assertThat(subGraphRegistry.getGraph("WEALTH_PORTFOLIO_COMPARE")).isNotNull();
    }

    @Test
    void compareGraphAsksForMissingProductInsteadOfFailing() throws Exception {
        PortfolioCompareGraphConfig graph =
                new PortfolioCompareGraphConfig(null, null, null, new ObjectMapper(), subGraphRegistry, null);
        var method = PortfolioCompareGraphConfig.class.getDeclaredMethod("paramRouterNode", OverAllState.class);
        method.setAccessible(true);

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) method.invoke(graph, new OverAllState(Map.of()));

        assertThat(result.get("_paramName")).isEqualTo("ASK_PRODUCT1");
        assertThat((String) result.get("_question")).contains("第一个产品");
    }

    @Test
    void riskGraphAsksForMissingAgeInsteadOfFailing() throws Exception {
        RiskAssessmentGraphConfig graph =
                new RiskAssessmentGraphConfig(null, null, null, new ObjectMapper(), subGraphRegistry, null);
        var method = RiskAssessmentGraphConfig.class.getDeclaredMethod("paramRouterNode", OverAllState.class);
        method.setAccessible(true);

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) method.invoke(graph, new OverAllState(Map.of()));

        assertThat(result.get("_paramName")).isEqualTo("ASK_AGE");
        assertThat((String) result.get("_question")).contains("年龄段");
    }

    @SuppressWarnings("unchecked")
    private static SubGraphProperties loadRoutingProperties() throws Exception {
        MutablePropertySources sources = new MutablePropertySources();
        for (PropertySource<?> source : new YamlPropertySourceLoader()
                .load("application", new FileSystemResource("config/bank-routing-registry.yml"))) {
            sources.addLast(source);
        }
        StandardEnvironment environment = new StandardEnvironment();
        sources.forEach(environment.getPropertySources()::addLast);
        return Binder.get(environment).bind("routing", SubGraphProperties.class)
                .orElseGet(SubGraphProperties::new);
    }
}
