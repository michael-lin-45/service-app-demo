package com.mobileagent.app.router.subgraph;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class L1IntentionPromptPurchaseContractTest {

    @Test
    void bothIntentionTemplatesPinPurchasePositiveExample() throws IOException {
        for (String relative : new String[]{
                "src/main/resources/prompts/l1-intention-rules.st",
                "src/main/resources/prompts/l1-intention.st"}) {
            String body = Files.readString(Path.of(relative));
            assertThat(body)
                    .as(relative)
                    .contains("我要购买稳利宝稳健版，金额10000元")
                    .contains("WEALTH_PURCHASE")
                    .contains("禁止 UNKNOWN")
                    .contains("无活跃意图");
        }
    }
}
