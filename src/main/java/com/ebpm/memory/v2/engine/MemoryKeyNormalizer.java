package com.ebpm.memory.v2.engine;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Unicode NFKC、空白折叠与中英文数字提取工具（不做固定句式正则路由，仅用于键规范化与摘录原话验证）。
 */
public final class MemoryKeyNormalizer {

    private static final Pattern SPACE_COLLAPSE = Pattern.compile("\\s+");
    private static final Pattern NON_DIGIT_SPACE = Pattern.compile("(?<![0-9]) | (?![0-9])");

    private MemoryKeyNormalizer() {}

    public static String normalizeKey(String raw) {
        if (raw == null) {
            return "";
        }
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim();
        return SPACE_COLLAPSE.matcher(nfkc).replaceAll(" ").toLowerCase(Locale.ROOT);
    }

    public static String displayKey(String raw) {
        if (raw == null) {
            return "";
        }
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim();
        return SPACE_COLLAPSE.matcher(nfkc).replaceAll(" ");
    }

    /**
     * 规范化文本用于原话摘录比对：保留两位数字之间的空白，防止将 "1 2" 拼成 "12"。
     */
    public static String normalizeForExcerpt(String raw) {
        if (raw == null) {
            return "";
        }
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim().toLowerCase(Locale.ROOT);
        String collapsed = SPACE_COLLAPSE.matcher(nfkc).replaceAll(" ");
        return NON_DIGIT_SPACE.matcher(collapsed).replaceAll("");
    }

    public static boolean containsExcerpt(String userMessage, String excerpt) {
        if (userMessage == null || excerpt == null || excerpt.isBlank()) {
            return false;
        }
        String normMsg = normalizeForExcerpt(userMessage);
        String normExcerpt = normalizeForExcerpt(excerpt);
        return !normExcerpt.isEmpty() && normMsg.contains(normExcerpt);
    }

    public static boolean excerptMatchesNumber(String excerpt, int expected) {
        if (excerpt == null || excerpt.isBlank()) {
            return false;
        }
        String norm = normalizeForExcerpt(excerpt);
        // 1. 阿拉伯数字精确边界匹配
        Matcher m = Pattern.compile("(?<![0-9])([0-9]+)(?![0-9])").matcher(norm);
        while (m.find()) {
            try {
                if (Integer.parseInt(m.group(1)) == expected) {
                    return true;
                }
            } catch (NumberFormatException ignored) {}
        }
        // 2. 完整中文数字片段精确边界匹配（避免“十二”命中“二”、“二十”命中“二”）
        Matcher zhMatcher = Pattern.compile("[一二两三四五六七八九十]+").matcher(norm);
        while (zhMatcher.find()) {
            Integer val = parseChineseNumeral(zhMatcher.group());
            if (val != null && val == expected) {
                return true;
            }
        }
        return false;
    }

    private static Integer parseChineseNumeral(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        int len = token.length();
        if (len == 1) {
            return chineseDigit(token.charAt(0));
        }
        int tenIdx = token.indexOf('十');
        if (tenIdx < 0 || token.indexOf('十', tenIdx + 1) >= 0) {
            return null;
        }
        int tens = tenIdx == 0 ? 1 : (tenIdx == 1 ? chineseDigitVal(token.charAt(0)) : -1);
        if (tens < 1 || tens > 9) {
            return null;
        }
        int ones = 0;
        if (tenIdx < len - 1) {
            if (tenIdx != len - 2) {
                return null;
            }
            ones = chineseDigitVal(token.charAt(len - 1));
            if (ones < 1 || ones > 9) {
                return null;
            }
        }
        int total = tens * 10 + ones;
        return (total >= 1 && total <= 50) ? total : null;
    }

    private static Integer chineseDigit(char c) {
        if (c == '十') return 10;
        int d = chineseDigitVal(c);
        return d > 0 ? d : null;
    }

    private static int chineseDigitVal(char c) {
        return switch (c) {
            case '一' -> 1;
            case '二', '两' -> 2;
            case '三' -> 3;
            case '四' -> 4;
            case '五' -> 5;
            case '六' -> 6;
            case '七' -> 7;
            case '八' -> 8;
            case '九' -> 9;
            default -> -1;
        };
    }
}
