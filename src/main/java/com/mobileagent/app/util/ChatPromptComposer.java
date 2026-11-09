package com.mobileagent.app.util;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.List;

/**
 * 显式组装 Chat Prompt：SystemMessage + history + UserMessage。
 * 不要用 ChatClient {@code .system()} 后再 {@code .messages(history)}——
 * Spring AI 会丢掉 system，到达 {@code ObsChatModel.call(Prompt)} 的 instructions 无 SYSTEM。
 * L2 执行节点也不要把分析师提示整段塞进 {@code .user()}，否则观测台 USER 区会显示 SYSTEM 正文。
 */
public final class ChatPromptComposer {

    private ChatPromptComposer() {
    }

    public static List<Message> compose(String systemPrompt, String userInput) {
        return compose(systemPrompt, null, userInput);
    }

    public static List<Message> compose(String systemPrompt, List<Message> history, String userInput) {
        List<Message> all = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            all.add(new SystemMessage(systemPrompt));
        }
        String current = userInput == null ? "" : userInput;
        if (history != null) {
            for (Message message : history) {
                if (message != null) {
                    all.add(message);
                }
            }
            // BankController 在路由前已 addUserMessage；历史末尾若已是本轮 USER，不再重复追加。
            while (!all.isEmpty()) {
                Message last = all.get(all.size() - 1);
                if (last.getMessageType() != MessageType.USER) {
                    break;
                }
                String text = last.getText() == null ? "" : last.getText();
                if (!current.equals(text)) {
                    break;
                }
                all.remove(all.size() - 1);
            }
        }
        all.add(new UserMessage(current));
        return all;
    }

    public static Prompt toPrompt(String systemPrompt, String userInput) {
        return new Prompt(compose(systemPrompt, userInput));
    }

    /**
     * 模板里嵌了「用户输入: …」时：剥出 SYSTEM，USER 单独一条。
     * extract / 取消检测 / 编排拆解共用。
     */
    public static Prompt fromTemplateWithUser(String fullTemplate, String userInput) {
        String system = stripEmbeddedUserInput(fullTemplate, userInput);
        if (system == null || system.isBlank()) {
            system = fullTemplate == null ? "" : fullTemplate;
        }
        return toPrompt(system, userInput == null ? "" : userInput);
    }

    public static String stripEmbeddedUserInput(String full, String userInput) {
        if (full == null) {
            return "";
        }
        if (userInput == null || userInput.isBlank()) {
            return full;
        }
        String[] markers = {"用户输入: " + userInput, "用户输入:" + userInput, "User input: " + userInput, "User input:" + userInput};
        for (String marker : markers) {
            int idx = full.indexOf(marker);
            if (idx >= 0) {
                String before = full.substring(0, idx).trim();
                String after = full.substring(idx + marker.length()).trim();
                if (before.isEmpty()) {
                    return after;
                }
                if (after.isEmpty()) {
                    return before;
                }
                return before + "\n\n" + after;
            }
        }
        return full;
    }
}
