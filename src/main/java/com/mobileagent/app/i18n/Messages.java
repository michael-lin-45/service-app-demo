package com.mobileagent.app.i18n;

import java.text.MessageFormat;
import java.util.Locale;
import java.util.MissingResourceException;
import java.util.ResourceBundle;

/** 确定性展示文案。调用方传入显式 locale，不读 LocaleContextHolder。 */
public final class Messages {

    private Messages() {
    }

    public static String get(String key, String locale, Object... args) {
        Locale javaLocale = AppLocale.toLocale(locale);
        ResourceBundle bundle = ResourceBundle.getBundle("i18n.messages", javaLocale);
        String pattern;
        try {
            pattern = bundle.getString(key);
        } catch (MissingResourceException ex) {
            throw new IllegalArgumentException("Missing message key: " + key, ex);
        }
        if (args == null || args.length == 0) {
            return pattern;
        }
        return new MessageFormat(pattern, javaLocale).format(args);
    }
}
