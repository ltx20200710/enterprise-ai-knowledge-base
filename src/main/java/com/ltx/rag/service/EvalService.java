package com.ltx.rag.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ltx.rag.common.BizException;
import com.ltx.rag.domain.Models.Department;
import com.ltx.rag.domain.Models.EvalCase;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 检索质量评估：以标注集逐条以对应部门员工身份运行真实问答链路（越权用例据此验证隔离），
 * 指标：命中率（应答用例引用命中期望文档）、Top1 章节/文档准确率、MRR、
 * 引用准确率（期望关键词只查回答正文，不再把引用 snippet 算进去）、
 * 拒答 Precision/Recall 分开统计（refusalAccuracy 兼容旧口径 = Recall）。
 * 评估不走问答缓存；运行加并发锁与冷却，防止反复触发打满检索/模型。
 */
@Service
public class EvalService {
    private static final Logger log = LoggerFactory.getLogger(EvalService.class);
    private static final ObjectMapper mapper = new ObjectMapper();
    private final RagRepository repo;
    private final ChatService chat;
    private final long cooldownMs;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile long lastRunFinishedAt = 0;

    public EvalService(RagRepository repo, ChatService chat,
                       @Value("${rag.eval.cooldown-seconds:60}") long cooldownSeconds) {
        this.repo = repo;
        this.chat = chat;
        this.cooldownMs = cooldownSeconds * 1000;
    }

    public Map<String, Object> run() {
        if (!running.compareAndSet(false, true)) {
            throw BizException.conflict("评估正在运行，请等待本次完成");
        }
        try {
            long sinceLast = System.currentTimeMillis() - lastRunFinishedAt;
            if (lastRunFinishedAt > 0 && sinceLast < cooldownMs) {
                throw BizException.tooMany("评估冷却中，请 " + ((cooldownMs - sinceLast) / 1000 + 1) + " 秒后再试");
            }
            Map<String, Object> result = doRun();
            lastRunFinishedAt = System.currentTimeMillis();
            return result;
        } finally {
            running.set(false);
        }
    }

    private Map<String, Object> doRun() {
        List<EvalCase> cases = repo.listEvalCases();
        List<Map<String, Object>> results = new ArrayList<>();
        int answerable = 0, hitCount = 0, top1Count = 0, citationOkCount = 0;
        int refuseTotal = 0, refuseOk = 0, refusedPredicted = 0, skipped = 0;
        double reciprocalRankSum = 0;
        for (EvalCase c : cases) {
            User actor = actorFor(c.departmentCode());
            if (actor == null) {
                skipped++;
                log.warn("评估用例无可用运行身份，跳过 caseId={} dept={}", c.id(), c.departmentCode());
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("caseId", c.id());
                m.put("question", c.question());
                m.put("hit", false);
                m.put("refused", false);
                m.put("citationOk", false);
                m.put("topDocTitle", null);
                m.put("expectedDocTitle", c.expectedDocTitle());
                m.put("shouldRefuse", c.shouldRefuse());
                m.put("top1", false);
                m.put("reciprocalRank", 0.0);
                m.put("skipped", true);
                m.put("latencyMs", 0);
                results.add(m);
                continue;
            }
            long start = System.currentTimeMillis();
            ChatService.AskResult r = chat.askInternal(actor, c.question(), null, false, null, false);
            long latency = Math.max(1, System.currentTimeMillis() - start);
            String topDocTitle = r.citations().isEmpty() ? null : r.citations().get(0).docTitle();
            int rank = -1;
            if (!c.shouldRefuse() && c.expectedDocTitle() != null) {
                for (int i = 0; i < r.citations().size(); i++) {
                    if (c.expectedDocTitle().equals(r.citations().get(i).docTitle())) { rank = i + 1; break; }
                }
            }
            boolean hit = rank > 0;
            boolean top1 = rank == 1;
            double rr = rank > 0 ? 1.0 / rank : 0;
            if (r.refused()) refusedPredicted++;
            boolean citationOk;
            if (c.shouldRefuse()) {
                refuseTotal++;
                citationOk = r.refused() && r.citations().isEmpty();
                if (r.refused()) refuseOk++;
            } else {
                answerable++;
                if (hit) hitCount++;
                if (top1) top1Count++;
                reciprocalRankSum += rr;
                citationOk = keywordsPresent(c, r);
                if (citationOk) citationOkCount++;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("caseId", c.id());
            m.put("question", c.question());
            m.put("hit", hit);
            m.put("refused", r.refused());
            m.put("citationOk", citationOk);
            m.put("topDocTitle", topDocTitle);
            m.put("expectedDocTitle", c.expectedDocTitle());
            m.put("shouldRefuse", c.shouldRefuse());
            m.put("top1", top1);
            m.put("reciprocalRank", round(rr));
            m.put("latencyMs", latency);
            results.add(m);
        }
        double hitRate = answerable == 0 ? 0 : round((double) hitCount / answerable);
        double top1Accuracy = answerable == 0 ? 0 : round((double) top1Count / answerable);
        double mrr = answerable == 0 ? 0 : round(reciprocalRankSum / answerable);
        double citationAccuracy = answerable == 0 ? 0 : round((double) citationOkCount / answerable);
        double refusalRecall = refuseTotal == 0 ? 1 : round((double) refuseOk / refuseTotal);
        double refusalPrecision = refusedPredicted == 0 ? 1 : round((double) refuseOk / refusedPredicted);
        long runId = repo.insertEvalRun(cases.size(), hitCount, hitRate, citationAccuracy, refusalRecall,
                top1Accuracy, mrr, refusalPrecision, refusalRecall, toJson(results));
        log.info("评估完成 total={} skipped={} hitRate={} top1={} mrr={} citationAcc={} refusalP={} refusalR={}",
                cases.size(), skipped, hitRate, top1Accuracy, mrr, citationAccuracy,
                refusalPrecision, refusalRecall);
        return runView(repo.findEvalRun(runId));
    }

    /** 期望关键词只查回答正文（收紧口径：snippet 里有但回答没讲出来不算引用准确）。 */
    private boolean keywordsPresent(EvalCase c, ChatService.AskResult r) {
        if (c.expectedKeywords() == null || c.expectedKeywords().isBlank()) {
            return !r.citations().isEmpty();
        }
        for (String kw : c.expectedKeywords().split(",")) {
            if (!r.answer().contains(kw.strip())) return false;
        }
        return true;
    }

    /**
     * 以该部门普通员工身份运行；无员工退化为部门管理员，再退化为系统管理员；
     * 都找不到返回 null 跳过该用例（不再硬编码某个种子用户名回退）。
     */
    private User actorFor(String deptCode) {
        Department dept = repo.findDepartmentByCode(deptCode);
        if (dept != null) {
            User u = repo.findFirstUserByDeptAndRole(dept.id(), "EMPLOYEE");
            if (u != null) return u;
            u = repo.findFirstUserByDeptAndRole(dept.id(), "DEPT_ADMIN");
            if (u != null) return u;
        }
        return repo.findFirstUserByRole("SYS_ADMIN");
    }

    public Map<String, Object> runView(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) row.get("id")).longValue());
        m.put("total", ((Number) row.get("total")).intValue());
        m.put("hitCount", ((Number) row.get("hit_count")).intValue());
        m.put("hitRate", ((Number) row.get("hit_rate")).doubleValue());
        m.put("citationAccuracy", ((Number) row.get("citation_accuracy")).doubleValue());
        m.put("refusalAccuracy", ((Number) row.get("refusal_accuracy")).doubleValue());
        m.put("top1Accuracy", numberOrZero(row.get("top1_accuracy")));
        m.put("mrr", numberOrZero(row.get("mrr")));
        m.put("refusalPrecision", numberOrZero(row.get("refusal_precision")));
        m.put("refusalRecall", numberOrZero(row.get("refusal_recall")));
        m.put("results", parseResults((String) row.get("results")));
        Object created = row.get("created_at");
        m.put("createdAt", created == null ? null : created.toString().replace(' ', 'T'));
        return m;
    }

    private double numberOrZero(Object v) {
        return v instanceof Number n ? n.doubleValue() : 0;
    }

    private List<Map<String, Object>> parseResults(String json) {
        if (json == null) return List.of();
        try { return mapper.readValue(json, new TypeReference<>() {}); }
        catch (Exception e) {
            log.warn("评估结果 JSON 解析失败，降级为空列表: {}", e.getMessage());
            return List.of();
        }
    }

    private String toJson(Object o) {
        try { return mapper.writeValueAsString(o); }
        catch (Exception e) {
            log.warn("评估结果 JSON 序列化失败: {}", e.getMessage());
            return "[]";
        }
    }

    private double round(double v) { return Math.round(v * 10000.0) / 10000.0; }
}
