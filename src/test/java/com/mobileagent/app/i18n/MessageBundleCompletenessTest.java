package com.mobileagent.app.i18n;

import org.junit.jupiter.api.Test;

import java.util.Enumeration;
import java.util.HashSet;
import java.util.Locale;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class MessageBundleCompletenessTest {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\d+)\\}");

    @Test
    void chineseAndEnglishBundlesHaveTheSameKeysAndPlaceholders() {
        ResourceBundle zh = ResourceBundle.getBundle("i18n.messages", Locale.SIMPLIFIED_CHINESE);
        ResourceBundle en = ResourceBundle.getBundle("i18n.messages", Locale.US);
        Set<String> zhKeys = keys(zh);
        Set<String> enKeys = keys(en);
        assertThat(enKeys).isEqualTo(zhKeys);
        for (String key : zhKeys) {
            assertThat(placeholders(en.getString(key))).isEqualTo(placeholders(zh.getString(key)));
        }
    }

    @Test
    void englishBundleDoesNotLeakIntoChineseLookup() {
        assertThat(Messages.get("error.chat.unavailable", AppLocale.ZH))
                .doesNotContain("Chat is temporarily unavailable");
        assertThat(Messages.get("account.available", AppLocale.EN, "100.00"))
                .isEqualTo("Available balance: CNY 100.00");
    }

    private static Set<String> keys(ResourceBundle bundle) {
        Set<String> keys = new HashSet<>();
        Enumeration<String> names = bundle.getKeys();
        while (names.hasMoreElements()) {
            keys.add(names.nextElement());
        }
        return keys;
    }

    private static Set<String> placeholders(String pattern) {
        Set<String> found = new HashSet<>();
        Matcher matcher = PLACEHOLDER.matcher(pattern);
        while (matcher.find()) {
            found.add(matcher.group(1));
        }
        return found;
    }
}
