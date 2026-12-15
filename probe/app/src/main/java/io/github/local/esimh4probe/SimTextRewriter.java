package io.github.local.esimh4probe;

import java.util.Locale;

/**
 * Replaces Xiaomi's "eSIM replaces SIM 2" texts, which describe a soldered eSIM, with texts that
 * fit a removable card. The answer uses the language of the original text. No Android imports, so
 * the JVM unit tests cover it.
 */
final class SimTextRewriter {
    private SimTextRewriter() {}

    /** Returns the replacement, or {@code original} itself when the text is not one of them. */
    static CharSequence rewrite(CharSequence original) {
        if (original == null) return null;
        String text = original.toString();
        if (!text.contains("eSIM") && !text.contains("ESIM")) return original;

        String compact = stripSpaces(text);
        if (compact.contains("SIM卡2")) {
            String replacement = chinese(compact);
            return replacement != null ? replacement : original;
        }
        String lower = compact.toLowerCase(Locale.ROOT);
        if (lower.contains("sim2") || lower.contains("simcard2")) {
            String replacement = english(lower);
            return replacement != null ? replacement : original;
        }
        return original;
    }

    private static String chinese(String compact) {
        if ("打开后eSIM将替换SIM卡2".equals(compact)) {
            return "与卡槽2中的eSIM卡同步开启或关闭";
        }
        if (compact.contains("关闭eSIM并切换至SIM卡2")) {
            return "关闭eSIM将同时停用卡槽2中的eSIM卡。是否关闭？";
        }
        if (compact.contains("开启eSIM")
                && (compact.contains("关闭") || compact.contains("不可用") || compact.contains("停用"))) {
            return "开启eSIM将同时启用卡槽2中的eSIM卡。是否开启？";
        }
        // Traditional Chinese
        if (compact.contains("後eSIM將") && (compact.contains("替換SIM卡2") || compact.contains("取代SIM卡2"))) {
            return "與卡槽2中的eSIM卡同步開啟或關閉";
        }
        if (compact.contains("關閉eSIM並切換至SIM卡2")) {
            return "關閉eSIM將同時停用卡槽2中的eSIM卡。是否關閉？";
        }
        if (compact.contains("開啟eSIM")
                && (compact.contains("關閉") || compact.contains("無法使用") || compact.contains("停用"))) {
            return "開啟eSIM將同時啟用卡槽2中的eSIM卡。是否開啟？";
        }
        return null;
    }

    /** {@code text} is lower case without spaces. */
    private static String english(String text) {
        if (text.contains("turnoffesim") && text.contains("switchtosim")) {
            return "Turning off eSIM also turns off the eSIM card in slot 2. Turn it off?";
        }
        if (text.contains("esimwillreplacesim")) {
            return "Turns on or off together with the eSIM card in slot 2";
        }
        return null;
    }

    private static String stripSpaces(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isWhitespace(c) && c != '\u00A0') sb.append(c);
        }
        return sb.toString();
    }
}
