package com.ltx.rag.core;

import com.ltx.rag.common.TextTokenizer;

import java.util.List;
import java.util.Map;

/**
 * 本地确定性词袋哈希向量：中文 bigram/英文词经哈希映射到 384 维，带符号哈希降低碰撞偏差，
 * TF 加权（1+ln tf）后 L2 归一化，余弦相似度即点积。
 * 这是无外部模型时的本地 embedding 实现（真实向量检索，非随机数）；
 * prod 配置 LLM_API_KEY 后可切换为 OpenAI 兼容 embedding 模型（维度需与 pgvector 列一致）。
 */
public final class HashEmbedding {
    private HashEmbedding() {}
    public static final int DIM = 384;

    public static float[] embed(String text) {
        float[] v = new float[DIM];
        List<String> tokens = TextTokenizer.tokenize(text);
        java.util.Map<String, Integer> tf = new java.util.HashMap<>();
        for (String t : tokens) tf.merge(t, 1, Integer::sum);
        for (var e : tf.entrySet()) {
            int h = fnv1a(e.getKey());
            int idx = Math.floorMod(h, DIM);
            double sign = ((h >>> 16) & 1) == 0 ? 1.0 : -1.0;
            v[idx] += (float) (sign * (1.0 + Math.log(e.getValue())));
        }
        double norm = 0;
        for (float x : v) norm += (double) x * x;
        norm = Math.sqrt(norm);
        if (norm > 0) for (int i = 0; i < DIM; i++) v[i] /= (float) norm;
        return v;
    }

    /** 带权查询向量：原词权重 1.0、同义词扩展词降权，与文档侧同一哈希空间。 */
    public static float[] embedWeighted(Map<String, Double> tokenWeights) {
        float[] v = new float[DIM];
        for (var e : tokenWeights.entrySet()) {
            int h = fnv1a(e.getKey());
            int idx = Math.floorMod(h, DIM);
            double sign = ((h >>> 16) & 1) == 0 ? 1.0 : -1.0;
            v[idx] += (float) (sign * e.getValue());
        }
        double norm = 0;
        for (float x : v) norm += (double) x * x;
        norm = Math.sqrt(norm);
        if (norm > 0) for (int i = 0; i < DIM; i++) v[i] /= (float) norm;
        return v;
    }

    public static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || b.length == 0) return 0;
        int n = Math.min(a.length, b.length);
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < n; i++) { dot += (double) a[i] * b[i]; na += (double) a[i] * a[i]; nb += (double) b[i] * b[i]; }
        if (na == 0 || nb == 0) return 0;
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    private static int fnv1a(String s) {
        int h = 0x811c9dc5;
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x01000193;
        }
        return h;
    }
}
