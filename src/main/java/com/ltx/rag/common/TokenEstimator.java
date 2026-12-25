package com.ltx.rag.common;

/**
 * Token 用量估算（成本治理口径）：中文约 1 字 ≈ 1 token，英文约 4 字符 ≈ 1 token。
 * 配置真实大模型时优先使用模型返回的 usage，本估算用于本地引擎与切分 tokenCount。
 */
public final class TokenEstimator {
    private TokenEstimator() {}
    public static int estimate(String text) {
        if (text == null || text.isEmpty()) return 0;
        int han = 0, other = 0;
        for (int i = 0; i < text.length(); i++) {
            if (TextTokenizer.isHan(text.charAt(i))) han++; else other++;
        }
        return Math.max(1, han + (other + 3) / 4);
    }
}
