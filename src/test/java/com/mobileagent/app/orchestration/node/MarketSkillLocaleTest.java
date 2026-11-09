package com.mobileagent.app.orchestration.node;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.skills.SkillMetadata;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.mobileagent.app.data.SubGraphProperties;
import com.mobileagent.app.orchestration.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MarketSkillLocaleTest {
    private StepInputEnricher enricher() {
        var config=mock(SubGraphProperties.SubGraphConfigProps.class);
        when(config.getName()).thenReturn("WEALTH_MARKET_INSIGHT");when(config.getSkillName()).thenReturn("wealth-market-insight");
        var routing=mock(SubGraphProperties.class);when(routing.getIntents()).thenReturn(List.of(config));
        var registry=mock(SkillRegistry.class);var metadata=mock(SkillMetadata.class);
        when(metadata.getFullContent()).thenReturn("中文原版市场方法论");when(registry.get("wealth-market-insight")).thenReturn(Optional.of(metadata));
        return new StepInputEnricher(null,null,new OrchestrationProperties(),routing,Map.of("WEALTH",registry));
    }
    private OrchestrationStep step() {
        var step=new OrchestrationStep();step.setDomain("WEALTH");step.setIntent("WEALTH_MARKET_INSIGHT");step.setStepType(StepType.SKILL);return step;
    }
    @Test void englishMarketUsesControlledEnglishMethodAndCanonicalScript() {
        String prompt=enricher().buildSkillInstruction(new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE,"en-US")),step());
        assertThat(prompt).contains("Market insight","python scripts/seed/market_insight.py","Reply in English").doesNotContain("中文原版","SKILL执行指令");
    }
    @Test void chineseMarketKeepsOriginalRegistryMethodology() {
        String prompt=enricher().buildSkillInstruction(new OverAllState(Map.of(OrchestrationStateKeys.TURN_LOCALE,"zh-CN")),step());
        assertThat(prompt).contains("中文原版市场方法论","SKILL执行指令");
    }
}
