package com.ltx.rag.core;

import com.ltx.rag.common.QueryPreprocessor;
import com.ltx.rag.common.TextTokenizer;
import com.ltx.rag.domain.Models.Chunk;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 混合检索引擎：向量余弦召回 + BM25 召回 → RRF（Reciprocal Rank Fusion, k=60）融合 →
 * 特征重排序（融合分 + 标题命中 + 章节命中 + 关键词覆盖率）。
 * 权限在检索阶段过滤：仅本部门知识库 + 公司公开库进入候选集，系统管理员全部可见；
 * 越权文档不会进入候选，更不会出现在引用里。
 *
 * 索引以单个 volatile 快照原子替换（chunks/BM25/标题/token 集同属一个快照对象），
 * 查询只读快照、刷新构建新快照后一次赋值，杜绝并发读到半新半旧的索引。
 * 索引文本 = 文档标题 + 章节名 + 正文（归一化后），标题/章节词也能被召回；
 * 覆盖率用的 chunk token 集在刷新时预计算，查询期不再逐 chunk 分词。
 *
 * prod 打开 rag.retrieval.pgvector 后向量召回走 pgvector <=> SQL（带 kb 权限过滤），
 * SQL 失败时 warn 并降级为内存余弦，保证可用性；local 走内存向量。
 */
@Component
public class HybridRetriever {
    private static final Logger log = LoggerFactory.getLogger(HybridRetriever.class);

    public record Hit(Chunk chunk, String docTitle, double score, double cosine, double bm25) {}

    /** 检索模式：生产默认 HYBRID_RRF_RERANK，其余模式供消融对比评测验证各模块贡献。 */
    public enum Mode { VECTOR_ONLY, BM25_ONLY, HYBRID_RRF, HYBRID_RRF_RERANK }

    /** 索引快照：全部字段构建完成后一次发布，查询侧只读。 */
    private record Snapshot(List<Chunk> chunks, Bm25Index bm25,
                            Map<Long, String> docTitles, Map<Long, Long> docKb,
                            Map<Long, Set<String>> chunkTokens,
                            Map<Long, Set<String>> titleTokens,
                            Map<Long, Set<String>> sectionTokens) {
        static Snapshot empty() {
            return new Snapshot(List.of(), new Bm25Index(), Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    private final RagRepository repo;
    private final EmbeddingClient embeddingClient;
    private volatile Snapshot snapshot = Snapshot.empty();

    public HybridRetriever(RagRepository repo) {
        this(repo, new EmbeddingClient());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public HybridRetriever(RagRepository repo, EmbeddingClient embeddingClient) {
        this.repo = repo;
        this.embeddingClient = embeddingClient == null ? new EmbeddingClient() : embeddingClient;
    }

    /** 索引文本：标题+章节+正文，归一化（繁简/中文数字）后分词，与查询侧口径一致。 */
    static String indexText(String docTitle, Chunk chunk) {
        return QueryPreprocessor.normalize(
                (docTitle == null ? "" : docTitle) + " "
                        + (chunk.section() == null ? "" : chunk.section()) + " "
                        + chunk.content());
    }

    /** 从数据库全量刷新内存索引（启动、文档入库/删除后调用），构建新快照后原子替换。 */
    public synchronized void refresh() {
        List<Chunk> chunks = repo.listAllChunks();
        Map<Long, String> titles = new HashMap<>();
        Map<Long, Long> kbs = new HashMap<>();
        for (Map<String, Object> row : repo.listDocumentsRaw()) {
            long id = ((Number) row.get("id")).longValue();
            titles.put(id, (String) row.get("title"));
            kbs.put(id, ((Number) row.get("kb_id")).longValue());
        }
        Map<Long, List<String>> chunkTokenLists = new HashMap<>();
        Map<Long, Set<String>> chunkTokens = new HashMap<>();
        Map<Long, Set<String>> sectionTokens = new HashMap<>();
        for (Chunk c : chunks) {
            List<String> tokens = TextTokenizer.tokenize(indexText(titles.get(c.documentId()), c));
            chunkTokenLists.put(c.id(), tokens);
            chunkTokens.put(c.id(), new HashSet<>(tokens));
            sectionTokens.put(c.id(), c.section() == null ? Set.of()
                    : new HashSet<>(TextTokenizer.tokenize(QueryPreprocessor.normalize(c.section()))));
        }
        Map<Long, Set<String>> titleTokens = new HashMap<>();
        titles.forEach((docId, title) -> titleTokens.put(docId,
                new HashSet<>(TextTokenizer.tokenize(QueryPreprocessor.normalize(title)))));
        Bm25Index bm25 = new Bm25Index();
        bm25.rebuildFromTokens(chunkTokenLists);
        snapshot = new Snapshot(List.copyOf(chunks), bm25, titles, kbs, chunkTokens, titleTokens, sectionTokens);
    }

    public int chunkCount() { return snapshot.chunks().size(); }
    public String docTitle(long docId) { return snapshot.docTitles().getOrDefault(docId, ""); }

    /** 用户可访问的知识库 id 集合：系统管理员全部；其余为本部门库 + 公开库（无部门新用户仅公开库）。 */
    public Set<Long> accessibleKbIds(User user) {
        Set<Long> ids = new HashSet<>();
        for (var kb : repo.listKnowledgeBases()) {
            if (user.isSysAdmin() || kb.isPublic()
                    || (user.departmentId() != null && user.departmentId().equals(kb.departmentId()))) {
                ids.add(kb.id());
            }
        }
        return ids;
    }

    public boolean canAccessKb(User user, long kbId) {
        return accessibleKbIds(user).contains(kbId);
    }

    /**
     * 混合检索。kbId 非空时限定单个知识库（仍受权限约束，越权返回空）。
     * 返回按重排序分降序的命中，score 为归一化相关度（约 0~1），供拒答阈值判断与引用展示。
     */
    public List<Hit> search(User user, String query, Long kbId, int topK) {
        return search(user, query, kbId, topK, Mode.HYBRID_RRF_RERANK);
    }

    /** 支持指定召回模式的检索入口（用于消融评测对比：纯向量 / 纯 BM25 / 混合 RRF / 混合 RRF + 特征重排）。 */
    public List<Hit> search(User user, String query, Long kbId, int topK, Mode mode) {
        Mode effectiveMode = mode == null ? Mode.HYBRID_RRF_RERANK : mode;
        Set<Long> allowed = accessibleKbIds(user);
        if (kbId != null) allowed.retainAll(Set.of(kbId));
        if (allowed.isEmpty() || query == null || query.isBlank()) return List.of();
        if (query.length() > 1000) {
            log.warn("检索 query 超过 1000 字，已截断（原长 {}）", query.length());
            query = query.substring(0, 1000);
        }
        Snapshot snap = snapshot;
        List<Chunk> candidates = new ArrayList<>();
        for (Chunk c : snap.chunks()) if (allowed.contains(c.kbId())) candidates.add(c);
        if (candidates.isEmpty()) return List.of();

        QueryPreprocessor.Prepared prepared = QueryPreprocessor.prepare(query);
        Map<String, Double> qWeights = prepared.tokenWeights();
        if (qWeights.isEmpty()) return List.of();
        float[] qv = embeddingClient.embedQuery(query, qWeights);

        Map<Long, Double> cos = new HashMap<>();
        List<Long> byCos = List.of();
        if (effectiveMode != Mode.BM25_ONLY) {
            if (repo.pgvectorEnabled()) {
                byCos = pgvectorRank(allowed, qv, cos);
                if (byCos == null) byCos = memoryCosineRank(candidates, qv, cos);
            } else {
                byCos = memoryCosineRank(candidates, qv, cos);
            }
        }
        Map<Long, Double> bm = effectiveMode == Mode.VECTOR_ONLY
                ? Map.of() : snap.bm25().searchWeighted(qWeights);
        List<Long> byBm = effectiveMode == Mode.VECTOR_ONLY ? List.of() : rankDesc(candidates, bm);

        Map<Long, Double> rrf = new HashMap<>();
        // 余弦 <=0 的分块不计 RRF：无关分块不应靠向量排名白拿融合分
        for (int i = 0; i < byCos.size(); i++) {
            if (cos.getOrDefault(byCos.get(i), 0.0) > 0) {
                rrf.merge(byCos.get(i), 1.0 / (60 + i + 1), Double::sum);
            }
        }
        for (int i = 0; i < byBm.size(); i++) if (bm.getOrDefault(byBm.get(i), 0.0) > 0)
            rrf.merge(byBm.get(i), 1.0 / (60 + i + 1), Double::sum);

        double totalWeight = qWeights.values().stream().mapToDouble(Double::doubleValue).sum();
        double maxRrf = rrf.values().stream().mapToDouble(Double::doubleValue).max().orElse(1);
        double maxBm = bm.values().stream().mapToDouble(Double::doubleValue).max().orElse(1);
        List<Hit> hits = new ArrayList<>();
        for (Chunk c : candidates) {
            double cCos = Math.max(0, cos.getOrDefault(c.id(), 0.0));
            double cBm = bm.getOrDefault(c.id(), 0.0);
            String title = snap.docTitles().getOrDefault(c.documentId(), "");
            double score;
            if (effectiveMode == Mode.VECTOR_ONLY) {
                score = cCos;
            } else if (effectiveMode == Mode.BM25_ONLY) {
                score = cBm <= 0 ? 0.0 : Math.min(1.0, (cBm / Math.max(maxBm, 1.0)) * (1.0 - Math.exp(-cBm / 2.5)));
            } else if (effectiveMode == Mode.HYBRID_RRF) {
                double r = rrf.getOrDefault(c.id(), 0.0) / maxRrf;
                double base = Math.max(cCos, cBm <= 0 ? 0.0 : (1.0 - Math.exp(-cBm / 3.0)) * 0.5);
                score = r * Math.max(base, 0.05);
            } else {
                double r = rrf.getOrDefault(c.id(), 0.0) / maxRrf;               // 0~1 融合分
                double coverage = weightedCoverage(qWeights, totalWeight,
                        snap.chunkTokens().getOrDefault(c.id(), Set.of()));      // 预计算 token 集
                double titleHit = weightedOverlap(qWeights, totalWeight,
                        snap.titleTokens().getOrDefault(c.documentId(), Set.of()));
                double sectionHit = weightedOverlap(qWeights, totalWeight,
                        snap.sectionTokens().getOrDefault(c.id(), Set.of()));
                double relevance = 0.45 * cCos
                        + 0.35 * coverage + 0.10 * titleHit + 0.10 * sectionHit;
                score = 0.55 * relevance + 0.45 * r * Math.max(relevance, 0.05);
            }
            hits.add(new Hit(c, title, round(score), cos.getOrDefault(c.id(), 0.0), cBm));
        }
        hits.sort(Comparator.comparingDouble(Hit::score).reversed());
        return hits.subList(0, Math.min(topK, hits.size()));
    }

    /** 内存余弦召回排名（local 路径与 pgvector 降级路径）。 */
    private List<Long> memoryCosineRank(List<Chunk> candidates, float[] qv, Map<Long, Double> cosOut) {
        for (Chunk c : candidates) cosOut.put(c.id(), HashEmbedding.cosine(qv, c.embedding()));
        return rankDesc(candidates, cosOut);
    }

    /**
     * pgvector 召回排名：SQL 返回的近邻顺序即排名，余弦 = 1 - 余弦距离。
     * 未返回的分块余弦记 0（不计 RRF，仍可凭 BM25 召回）。SQL 异常返回 null 触发降级。
     */
    private List<Long> pgvectorRank(Set<Long> allowed, float[] qv, Map<Long, Double> cosOut) {
        try {
            List<RagRepository.VectorHit> rows = repo.pgvectorSearch(allowed, qv, 100);
            List<Long> ids = new ArrayList<>();
            for (RagRepository.VectorHit row : rows) {
                ids.add(row.chunkId());
                cosOut.put(row.chunkId(), 1.0 - row.distance());
            }
            return ids;
        } catch (Exception e) {
            log.warn("pgvector 向量召回失败，降级为内存余弦检索: {}", e.getMessage());
            return null;
        }
    }

    private List<Long> rankDesc(List<Chunk> candidates, Map<Long, Double> scores) {
        List<Long> ids = new ArrayList<>();
        for (Chunk c : candidates) ids.add(c.id());
        ids.sort((a, b) -> Double.compare(scores.getOrDefault(b, 0.0), scores.getOrDefault(a, 0.0)));
        return ids;
    }

    /** 带权关键词覆盖率：命中 token 权重和 / 查询总权重（扩展词降权，覆盖率不虚高）。 */
    static double weightedCoverage(Map<String, Double> qWeights, double totalWeight, Set<String> chunkTokens) {
        if (totalWeight <= 0 || chunkTokens.isEmpty()) return 0;
        double hit = 0;
        for (var e : qWeights.entrySet()) if (chunkTokens.contains(e.getKey())) hit += e.getValue();
        return hit / totalWeight;
    }

    /** 标题/章节命中：查询权重落在标题 token 集中的比例。 */
    private double weightedOverlap(Map<String, Double> qWeights, double totalWeight, Set<String> textTokens) {
        if (totalWeight <= 0 || textTokens.isEmpty()) return 0;
        double hit = 0;
        for (var e : qWeights.entrySet()) if (textTokens.contains(e.getKey())) hit += e.getValue();
        return hit / totalWeight;
    }

    static double keywordCoverage(Set<String> qTokens, String content) {
        if (qTokens.isEmpty()) return 0;
        Set<String> cTokens = new HashSet<>(TextTokenizer.tokenize(content));
        long hit = qTokens.stream().filter(cTokens::contains).count();
        return (double) hit / qTokens.size();
    }

    private double round(double v) { return Math.round(v * 10000.0) / 10000.0; }
}
