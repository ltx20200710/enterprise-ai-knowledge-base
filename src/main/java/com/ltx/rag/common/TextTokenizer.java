package com.ltx.rag.common;

import java.util.ArrayList;
import java.util.List;

/**
 * 中文分词（无词典方案）：连续汉字切字符 bigram（兼顾召回与区分度），
 * 英文/数字按词切分并小写。BM25、哈希向量、关键词覆盖特征共用同一分词，保证口径一致。
 */
public final class TextTokenizer {
    private TextTokenizer() {}

    public static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        StringBuilder han = new StringBuilder();
        StringBuilder word = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isHan(c)) {
                flushWord(word, out);
                han.append(c);
            } else if (Character.isLetterOrDigit(c)) {
                flushHan(han, out);
                word.append(Character.toLowerCase(c));
            } else {
                flushHan(han, out);
                flushWord(word, out);
            }
        }
        flushHan(han, out);
        flushWord(word, out);
        return out;
    }

    private static void flushHan(StringBuilder han, List<String> out) {
        if (han.length() == 0) return;
        if (han.length() == 1) {
            out.add(han.toString());
        } else {
            for (int i = 0; i + 1 < han.length(); i++) out.add(han.substring(i, i + 2));
        }
        han.setLength(0);
    }

    private static void flushWord(StringBuilder word, List<String> out) {
        if (word.length() > 0) { out.add(word.toString()); word.setLength(0); }
    }

    public static boolean isHan(char c) {
        return c >= '一' && c <= '鿿';
    }
}
