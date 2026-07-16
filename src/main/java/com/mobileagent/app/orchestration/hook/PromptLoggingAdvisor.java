package com.mobileagent.app.orchestration.hook;

import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.Message;

/**
 * 拦截 ChatClient 调用，打印发给 LLM 的完整系统提示（含 skill 列表）。
 */
@Slf4j
public class PromptLoggingAdvisor implements CallAdvisor {

    @Override
    public String getName() {
        return "PROMPT_LOGGING";
    }

    @Override
    public int getOrder() {
        return 0;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        for (Message msg : request.prompt().getInstructions()) {
            if (msg.getMessageType() == org.springframework.ai.chat.messages.MessageType.SYSTEM) {
                String text = msg.getText();
                if (text.length() > 3000) {
                    text = text.substring(0, 3000) + "...(truncated, total=" + msg.getText().length() + ")";
                }
                log.info("[PromptLogging] ===== 系统提示 =====\n{}\n===== END =====", text);
            }
        }
        return chain.nextCall(request);
    }
}
