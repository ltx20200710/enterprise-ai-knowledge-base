package com.ltx.rag.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ltx.rag.common.BizException;
import com.ltx.rag.common.QueryPreprocessor;
import com.ltx.rag.core.AnswerEngine;
import com.ltx.rag.core.HybridRetriever;
import com.ltx.rag.domain.Models.Citation;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 问答服务：限流 → 月度 token 配额拦截 → 会话记忆改写 → 权限过滤混合检索（长问题拆子问题合并）
 * → 生成（引用溯源/拒答）→ 相同问题缓存（key 含权限维度：部门+角色+知识库）
 * → 消息与 token 用量同事务落库（成本治理）。
 */
@Service
public class ChatService {
    private static final Logger log = LoggerFactory.getLogger(ChatService.class);

    public record AskResult(long sessionId, String answer, List<Citation> citations, boolean refused,
                            long latencyMs, int promptTokens, int completionTokens, boolean cached) {}

    private final RagRepository repo;
    private final HybridRetriever retriever;
    private final AnswerEngine engine;
    private final RateLimiter rateLimiter;
    private final AnswerCache cache;
    private final TransactionTemplate tx;
    private static final ObjectMapper mapper = new ObjectMapper();
    private final int chatPerMinute;
    private final int topK;
    private final long monthlyQuota;

    public ChatService(RagRepository repo, HybridRetriever retriever, AnswerEngine engine,
                       RateLimiter rateLimiter, AnswerCache cache, TransactionTemplate tx,
                       @Value("${rag.rate.chat-per-minute:30}") int chatPerMinute,
                       @Value("${rag.retrieval.top-k:5}") int topK,
                       @Value("${rag.quota.monthly-tokens:200000}") long monthlyQuota) {
        this.repo = repo;
        this.retriever = retriever;
        this.engine = engine;
        this.rateLimiter = rateLimiter;
        this.cache = cache;
        this.tx = tx;
        this.chatPerMinute = chatPerMinute;
        this.topK = topK;
        this.monthlyQuota = monthlyQuota;
    }

    /** 对外问答入口：带限流、月度配额拦截与缓存，落库会话消息。 */
    public AskResult ask(User user, String question, Long sessionId, Long kbId) {
        if (question == null || question.isBlank()) throw BizException.badRequest("问题不能为空");
        if (question.length() > 1000) throw BizException.badRequest("问题过长（上限 1000 字）");
        if (!rateLimiter.tryAcquire("chat:" + user.id(), chatPerMinute)) {
            throw BizException.tooMany("提问过于频繁，请稍后再试（上限 " + chatPerMinute + " 次/分钟）");
        }
        checkMonthlyQuota(user);
        return doAsk(user, question.strip(), sessionId, kbId, true, null, true);
    }

    /**
     * 内部入口（种子历史数据、评估运行）：不走限流与配额；
     * persist=false 时不落会话消息；评估运行 useCache=false，评估不走问答缓存。
     */
    public AskResult askInternal(User user, String question, Long kbId, boolean persist,
                                 LocalDateTime createdAt, boolean useCache) {
        return doAsk(user, question, null, kbId, persist, createdAt, useCache);
    }

    /** 月度 token 配额 enforcement：当月用量达到配额直接拒绝并给出明确文案。 */
    void checkMonthlyQuota(User user) {
        LocalDate first = LocalDate.now().withDayOfMonth(1);
        long used = repo.tokensOfUserBetween(user.id(), first.atStartOfDay(), first.plusMonths(1).atStartOfDay());
        if (used >= monthlyQuota) {
            throw BizException.tooMany("本月 token 配额已用完（已用 " + used + " / 配额 " + monthlyQuota
                    + "），请联系管理员提升配额或下月再试");
        }
    }

    private AskResult doAsk(User user, String question, Long sessionId, Long kbId,
                            boolean persist, LocalDateTime createdAt, boolean useCache) {
        long start = System.currentTimeMillis();
        // kbId 归属只认有权限的知识库：无权 kbId 按未指定处理（检索与用量统计都不记它）
        Long effectiveKbId = kbId != null && retriever.canAccessKb(user, kbId) ? kbId : null;
        if (kbId != null && effectiveKbId == null) {
            log.warn("用户请求了无权访问的 kbId={}，按未指定知识库处理 userId={}", kbId, user.id());
        }
        long sid = -1;
        String retrievalQuery = question;
        if (persist && sessionId != null) {
            var session = repo.findSession(sessionId);
            if (session == null || session.userId() != user.id()) throw BizException.notFound("会话不存在");
            sid = sessionId;
            List<String> prev = repo.recentUserQuestions(sid, 1);
            if (!prev.isEmpty()) retrievalQuery = rewriteFollowUp(prev.get(0), question);
        }

        String cacheKey = cacheKey(user, effectiveKbId, retrievalQuery);
        AnswerEngine.Generated generated = useCache ? cache.get(cacheKey) : null;
        boolean cached = generated != null;
        if (!cached) {
            List<HybridRetriever.Hit> hits = searchWithSubQuestions(user, retrievalQuery, effectiveKbId);
            generated = engine.generate(user, question, hits);
            if (useCache) cache.put(cacheKey, generated);
        }
        long latency = Math.max(1, System.currentTimeMillis() - start);

        if (persist) {
            final long existingSid = sid;
            final AnswerEngine.Generated gen = generated;
            final boolean wasCached = cached;
            sid = tx.execute(status -> {
                long sessionIdFinal = existingSid;
                if (sessionIdFinal < 0) {
                    String title = question.length() > 40 ? question.substring(0, 40) + "…" : question;
                    sessionIdFinal = repo.insertSession(user.id(), title, createdAt);
                }
                repo.insertMessage(sessionIdFinal, user.id(), "user", question, null, false,
                        effectiveKbId, 0, 0, 0, false, createdAt);
                repo.insertMessage(sessionIdFinal, user.id(), "assistant", gen.answer(),
                        toJson(gen.citations()), gen.refused(), effectiveKbId,
                        gen.promptTokens(), gen.completionTokens(), latency, wasCached, createdAt);
                // 用量归属：未指定知识库时按首条引用所属知识库统计（引用必然在有权范围内）
                Long usageKbId = effectiveKbId;
                if (usageKbId == null && !gen.citations().isEmpty()) {
                    var topChunk = repo.findChunk(gen.citations().get(0).chunkId());
                    if (topChunk != null && retriever.canAccessKb(user, topChunk.kbId())) {
                        usageKbId = topChunk.kbId();
                    }
                }
                // 缓存命中不产生新的模型成本，用量按 0 记录；响应中仍返回原用量并标注 cached
                repo.insertUsage(user.id(), usageKbId,
                        wasCached ? 0 : gen.promptTokens(),
                        wasCached ? 0 : gen.completionTokens(), createdAt);
                return sessionIdFinal;
            });
        }
        return new AskResult(sid, generated.answer(), generated.citations(), generated.refused(),
                latency, generated.promptTokens(), generated.completionTokens(), cached);
    }

    /**
     * 长多主题问题拆子问题分别召回再合并去重（同 chunk 取最高分），
     * 避免单个检索式被某个主题主导、其它主题片段进不了 topK。
     */
    List<HybridRetriever.Hit> searchWithSubQuestions(User user, String query, Long kbId) {
        List<String> subQueries = splitSubQuestions(query);
        if (subQueries.size() <= 1) {
            return retriever.search(user, query, kbId, Math.max(topK, 8));
        }
        Map<Long, HybridRetriever.Hit> merged = new LinkedHashMap<>();
        for (String sub : subQueries) {
            for (HybridRetriever.Hit hit : retriever.search(user, sub, kbId, Math.max(topK, 8))) {
                merged.merge(hit.chunk().id(), hit,
                        (a, b) -> a.score() >= b.score() ? a : b);
            }
        }
        List<HybridRetriever.Hit> hits = new ArrayList<>(merged.values());
        hits.sort(Comparator.comparingDouble(HybridRetriever.Hit::score).reversed());
        return hits.subList(0, Math.min(Math.max(topK, 8), hits.size()));
    }

    /**
     * 子问题拆分：按 ？?；; 拆；无标点分隔但含 、 且较长时按 、 拆。
     * 仅长问题（>=24 字）且每段 >=6 字才拆：短问题拆开后每段覆盖率虚高，
     * 会让近域拒答问题（如「家属费用能报销吗」单独成段）误答。
     */
    public static List<String> splitSubQuestions(String query) {
        if (query == null || query.length() < 24) return List.of(query == null ? "" : query);
        List<String> parts = new ArrayList<>();
        for (String p : query.split("[？?；;]")) {
            String t = p.strip();
            // 去掉「我想了解一下：」类前置语，只留冒号后的子问题本体
            int colon = Math.max(t.lastIndexOf('：'), t.lastIndexOf(':'));
            if (colon >= 0 && t.length() - colon - 1 >= 6) t = t.substring(colon + 1).strip();
            if (t.length() >= 6) parts.add(t);
        }
        if (parts.size() >= 2) return parts;
        if (query.length() > 30 && query.contains("、")) {
            parts.clear();
            for (String p : query.split("、")) {
                String t = p.strip();
                if (t.length() >= 6) parts.add(t);
            }
            if (parts.size() >= 2) return parts;
        }
        return List.of(query);
    }

    /**
     * 多轮追问改写：短追问拼接上一问的关键词（非整句）；话题切换时不拼接。
     * 话题切换判定：本问自带 >=4 个内容词且与上一问零重叠，或含「另外/换个」等切换标记。
     */
    public static String rewriteFollowUp(String prevQuestion, String question) {
        if (question.length() >= 30) return question;
        if (question.contains("另外") || question.contains("换个") || question.contains("顺便问")) {
            return question;
        }
        Set<String> prevTokens = QueryPreprocessor.contentTokens(prevQuestion);
        Set<String> curTokens = QueryPreprocessor.contentTokens(question);
        boolean overlaps = curTokens.stream().anyMatch(prevTokens::contains);
        if (curTokens.size() >= 4 && !overlaps) return question; // 新话题，不串扰
        if (prevTokens.isEmpty()) return question;
        List<String> keywords = prevTokens.stream().limit(6).toList();
        return String.join(" ", keywords) + " " + question;
    }

    /** 缓存 key 含权限维度（部门+角色），避免越权用户命中他人权限下的答案。 */
    private String cacheKey(User user, Long kbId, String query) {
        return user.role() + ":" + user.departmentId() + ":" + kbId + ":" + query.strip().toLowerCase();
    }

    public void clearCache() { cache.clear(); }

    public String toJson(Object o) {
        try { return mapper.writeValueAsString(o); }
        catch (Exception e) {
            log.warn("引用 JSON 序列化失败，降级为空数组: {}", e.getMessage());
            return "[]";
        }
    }

    public List<Citation> citationsFromJson(String json) {
        if (json == null || json.isBlank()) return List.of();
        try { return mapper.readValue(json, new TypeReference<>() {}); }
        catch (Exception e) {
            log.warn("引用 JSON 解析失败，降级为空引用: {}", e.getMessage());
            return List.of();
        }
    }
}
