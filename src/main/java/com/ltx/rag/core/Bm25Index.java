package com.ltx.rag.core;

import com.ltx.rag.common.TextTokenizer;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * BM25 全文检索（真实实现）：中文 bigram 分词，k1=1.5、b=0.75，
 * IDF 采用 Robertson 形式 ln(1+(N-n+0.5)/(n+0.5))。索引随分块增删全量重建（企业内库规模可接受，
 * prod 量级上来后可迁移到 PostgreSQL 全文检索或 OpenSearch）。
 *
 * 索引实例不可变地整体替换（见 HybridRetriever 快照）：rebuild 只在构建新快照时调用，
 * 查询侧 searchWeighted 无锁只读，避免刷新与查询并发时读到半成品索引。
 */
public class Bm25Index {
    private static final double K1 = 1.5, B = 0.75;
    private final Map<Long, Map<String, Integer>> docTf = new HashMap<>();
    private final Map<Long, Integer> docLen = new HashMap<>();
    private final Map<String, Integer> docFreq = new HashMap<>();
    private double avgLen = 0;

    public void rebuild(Map<Long, String> chunkTexts) {
        Map<Long, List<String>> tokens = new HashMap<>();
        chunkTexts.forEach((id, text) -> tokens.put(id, TextTokenizer.tokenize(text)));
        rebuildFromTokens(tokens);
    }

    /** 以预分词结果建索引（调用方同时拿 token 集做覆盖率预计算，避免重复分词）。 */
    public void rebuildFromTokens(Map<Long, List<String>> chunkTokens) {
        docTf.clear(); docLen.clear(); docFreq.clear();
        long total = 0;
        for (var e : chunkTokens.entrySet()) {
            Map<String, Integer> tf = new HashMap<>();
            for (String t : e.getValue()) tf.merge(t, 1, Integer::sum);
            docTf.put(e.getKey(), tf);
            docLen.put(e.getKey(), e.getValue().size());
            total += e.getValue().size();
            for (String t : tf.keySet()) docFreq.merge(t, 1, Integer::sum);
        }
        avgLen = chunkTokens.isEmpty() ? 0 : (double) total / chunkTokens.size();
    }

    /** 返回 chunkId -> BM25 分数（仅含命中词的分块）。查询 term 先去重，重复词不重复计分。 */
    public Map<Long, Double> search(String query) {
        Map<String, Double> weights = new HashMap<>();
        for (String t : TextTokenizer.tokenize(query)) weights.put(t, 1.0);
        return searchWeighted(weights);
    }

    /** 带权查询：原词权重 1.0、同义词扩展词降权（如 0.5），分数按权重缩放。 */
    public Map<Long, Double> searchWeighted(Map<String, Double> termWeights) {
        Map<Long, Double> scores = new HashMap<>();
        int n = docTf.size();
        if (n == 0) return scores;
        for (var termEntry : termWeights.entrySet()) {
            String term = termEntry.getKey();
            Integer df = docFreq.get(term);
            if (df == null) continue;
            double idf = Math.log(1.0 + (n - df + 0.5) / (df + 0.5));
            double w = termEntry.getValue();
            for (var e : docTf.entrySet()) {
                Integer tf = e.getValue().get(term);
                if (tf == null) continue;
                double len = docLen.getOrDefault(e.getKey(), 0);
                double denom = tf + K1 * (1 - B + B * (avgLen == 0 ? 1 : len / avgLen));
                scores.merge(e.getKey(), w * idf * tf * (K1 + 1) / denom, Double::sum);
            }
        }
        return scores;
    }

    public int size() { return docTf.size(); }
}
