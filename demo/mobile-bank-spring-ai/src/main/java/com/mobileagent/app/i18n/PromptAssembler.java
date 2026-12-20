package com.mobileagent.app.i18n;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.List;

/**
 * 在真实模型调用前按角色追加语言要求。不改模板文件，不改模型或 temperature。
 * zh-CN 不追加英文回答块。
 */
public final class PromptAssembler {

    public static final String RESPONSE_LANGUAGE = """
            ## Response Language
            Reply in English (en-US). All user-facing prose must be English.
            Keep unchanged in structured outputs and tool arguments: field keys, JSON keys, internal
            enum values, intent identifiers, product codes, and span/attribute keys.
            Use English display labels for enum values in user-facing prose (for example, Balanced).
            Do not repeat Chinese enum codes in explanations; preserving internal values applies to machine fields.
            Use English product names supplied by the tool and carry the product code.
            Do not translate raw quotes or historical messages.""";

    public static final String INPUT_NORMALIZATION = """
            ## Input Normalization
            The user may write in English. Map those words onto the existing internal
            enum values, JSON keys, and intent identifiers. Do not change those values
            to English and do not answer with user-facing prose.""";

    private PromptAssembler() {
    }

    public static String apply(String systemText, PromptRole role, String locale) {
        if (!AppLocale.isEnglish(locale) || role == null || role == PromptRole.OPERATION) {
            return systemText;
        }
        String block = role == PromptRole.USER_VISIBLE ? RESPONSE_LANGUAGE : INPUT_NORMALIZATION;
        String base = systemText == null ? "" : systemText;
        if (base.contains(block)) {
            return base;
        }
        if (base.isBlank()) {
            return block;
        }
        return base + "\n\n" + block;
    }

    public static Prompt decorate(Prompt prompt, PromptRole role, String locale) {
        if (prompt == null || !AppLocale.isEnglish(locale) || role == null || role == PromptRole.OPERATION) {
            return prompt;
        }
        List<Message> messages = new ArrayList<>(prompt.getInstructions());
        int systemIndex = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i) instanceof SystemMessage) {
                systemIndex = i;
            }
        }
        if (systemIndex >= 0) {
            Message current = messages.get(systemIndex);
            messages.set(systemIndex, new SystemMessage(apply(current.getText(), role, locale)));
        } else {
            messages.add(0, new SystemMessage(apply("", role, locale)));
        }
        return new Prompt(messages, prompt.getOptions());
    }
}
