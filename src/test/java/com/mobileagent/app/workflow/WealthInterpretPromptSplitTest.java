package com.mobileagent.app.workflow;

import com.mobileagent.app.rag.adapter.ProductCatalogRagKnowledgeService;
import com.mobileagent.app.util.ChatPromptComposer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.MessageType;

import static org.assertj.core.api.Assertions.assertThat;

class WealthInterpretPromptSplitTest {

    @Test
    void executePromptKeepsAnalystRulesOnSystemAndUtteranceOnUser() {
        String user = "对比一下稳利宝货币基金和汇添富稳健债券";
        String system = WealthInterpretGraphConfig.buildWealthInterpretSystemPrompt(
                "稳利宝", ProductCatalogRagKnowledgeService.catalogFallbackOnly("稳利宝"));
        var messages = ChatPromptComposer.compose(system, user);

        assertThat(system).contains("银行理财产品分析师").contains("稳利宝");
        assertThat(messages.get(0).getMessageType()).isEqualTo(MessageType.SYSTEM);
        assertThat(messages.get(0).getText()).contains("解读要求");
        assertThat(messages.get(messages.size() - 1).getMessageType()).isEqualTo(MessageType.USER);
        assertThat(messages.get(messages.size() - 1).getText()).isEqualTo(user);
        assertThat(messages.get(0).getText()).doesNotContain(user);
    }
}
