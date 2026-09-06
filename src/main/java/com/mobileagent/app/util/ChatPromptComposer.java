package com.mobileagent.app.util;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

/**
 * 显式组装 Chat Prompt：SystemMessage + history + UserMessage。
 * 不要用 ChatClient {@code .system()} 后再 {@code .messages(history)}——
 * Spring AI 会丢掉 system，到达 {@code ObsChatModel.call(Prompt)} 的 instructions 无 SYSTEM。
 */
public final class ChatPromptComposer {

    private ChatPromptComposer() {
    }

    public static List<Message> compose(String systemPrompt, List<Message> history, String userInput) {
        List<Message> all = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            all.add(new SystemMessage(systemPrompt));
        }
        if (history != null) {
            for (Message message : history) {
                if (message != null) {
                    all.add(message);
                }
            }
        }
        all.add(new UserMessage(userInput == null ? "" : userInput));
        return all;
    }
}
