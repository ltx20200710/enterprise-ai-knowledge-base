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

    /**
     * 25 条独立留出集（Hold-out Set）：严禁参与词典或阈值调优，用于客观验证泛化能力与消融对比。
     * 包含：口语/同义/跨条款应答(15)、多部门越权(3)、近域/域外拒答(7)。
     */
    public static final List<SeedData.SeedEval> HOLDOUT_CASES = List.of(
            // 15 条独立应答题（覆盖 HR / IT / PM / FIN / 公开库）
            new SeedData.SeedEval("休年假要提前几天提申请？连休一周找谁批？", "考勤与年假制度", "3 个工作日", false, "HR"),
            new SeedData.SeedEval("请事假一次最多请几天？社保谁交？", "考勤与年假制度", "5 天", false, "HR"),
            new SeedData.SeedEval("加班调休有效期多久？过期作废吗？", "考勤与年假制度", "3 个月", false, "HR"),
            new SeedData.SeedEval("试用期导师带多久？入职访谈分别在什么时候？", "新员工入职指南", "3 个月", false, "HR"),
            new SeedData.SeedEval("办公电脑坏了能借备用机吗？最多借多少天？", "账号与设备管理规范", "15 天", false, "IT"),
            new SeedData.SeedEval("发现勒索软件应该拨打哪个热线？多久内提交工单？", "信息安全规范", "8002", false, "IT"),
            new SeedData.SeedEval("智能协作平台私有化部署最低服务器配置是什么？", "智能协作平台产品手册", "32GB", false, "PM"),
            new SeedData.SeedEval("正式发布窗口在周几几点？出错率超过多少需要回滚？", "产品发布流程", "周四", false, "PM"),
            new SeedData.SeedEval("超过五万元采购需要几家报价？预付款上限比例是多少？", "预算与采购制度", "三家", false, "FIN"),
            new SeedData.SeedEval("每周最多可以在家远程办公几天？需要提前多久申请？", "VPN与远程办公故障处理", "2 天", false, "IT"),
            new SeedData.SeedEval("员工离职后企业邮箱里的历史邮件会保留多久？", "账号与设备管理规范", "90 天", false, "IT"),
            new SeedData.SeedEval("公司绩效打C档会怎么处理？改进期有多长？", "员工培训与晋升制度", "2 个月", false, "HR"),
            new SeedData.SeedEval("招待客户吃饭人均限额多少？酒水费用能占多大比例？", "报销制度", "300 元", false, "FIN"),
            new SeedData.SeedEval("需求评审单次最多能评几个？每个讲多久？", "需求评审规范", "10 个", false, "PM"),
            new SeedData.SeedEval("线上紧急故障走热修复后几天内要补复盘报告？", "产品发布流程", "2 个工作日", false, "PM"),
            // 3 条跨部门越权拒答题
            new SeedData.SeedEval("绩效S档薪级能调几档？", "薪酬保密制度", null, true, "IT"),
            new SeedData.SeedEval("公司基本工资每月几号发放？", "薪酬保密制度", null, true, "PM"),
            new SeedData.SeedEval("年度调薪窗口和绩效挂钩规则是什么？", "薪酬保密制度", null, true, "HR"),
            // 7 条近域/域外拒答题
            new SeedData.SeedEval("公司提供员工宿舍或租房补贴吗？", null, null, true, "HR"),
            new SeedData.SeedEval("差旅途中生病住院的医药费怎么报销？", null, null, true, "FIN"),
            new SeedData.SeedEval("内网 GitLab 代码库单文件大小限制是多少？", null, null, true, "IT"),
            new SeedData.SeedEval("公司今年计划赴港上市吗？", null, null, true, "PM"),
            new SeedData.SeedEval("员工体检医院名单和家属免费名额怎么预约？", null, null, true, "HR"),
            new SeedData.SeedEval("公司班车晚班发车时间表和停靠站点有哪些？", null, null, true, "PM"),
            new SeedData.SeedEval("申请企业信用卡副卡的年费和额度标准是多少？", null, null, true, "FIN")
    );

    /**
     * 检索模式消融实验：对比 VECTOR_ONLY / BM25_ONLY / HYBRID_RRF / HYBRID_RRF_RERANK
     * 在主标注集（47 条）与独立留出集（15 条）上的 HitRate / Top1 / MRR / Refusal Precision & Recall。
     */
    public Map<String, Object> runAblation() {
        List<EvalCase> mainCases = repo.listEvalCases();
        List<EvalCase> holdoutCases = new ArrayList<>();
        long seq = 1;
        for (SeedData.SeedEval e : HOLDOUT_CASES) {
            holdoutCases.add(new EvalCase(seq++, e.question(), e.expectedDocTitle(), e.keywords(),
                    e.shouldRefuse(), e.deptCode()));
        }
        List<Map<String, Object>> mainRows = new ArrayList<>();
        List<Map<String, Object>> holdoutRows = new ArrayList<>();
        for (com.ltx.rag.core.HybridRetriever.Mode mode : com.ltx.rag.core.HybridRetriever.Mode.values()) {
            mainRows.add(evalWithMode(mainCases, mode));
            holdoutRows.add(evalWithMode(holdoutCases, mode));
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("mainSetSize", mainCases.size());
        report.put("holdoutSetSize", holdoutCases.size());
        report.put("mainSet", mainRows);
        report.put("holdoutSet", holdoutRows);
        return report;
    }

    private Map<String, Object> evalWithMode(List<EvalCase> cases, com.ltx.rag.core.HybridRetriever.Mode mode) {
        int answerable = 0, hitCount = 0, top1Count = 0;
        int refuseTotal = 0, refuseOk = 0, refusedPredicted = 0;
        double rrSum = 0;
        for (EvalCase c : cases) {
            User actor = actorFor(c.departmentCode());
            if (actor == null) continue;
            ChatService.AskResult r = chat.askWithMode(actor, c.question(), mode);
            int rank = -1;
            if (!c.shouldRefuse() && c.expectedDocTitle() != null) {
                for (int i = 0; i < r.citations().size(); i++) {
                    if (c.expectedDocTitle().equals(r.citations().get(i).docTitle())) { rank = i + 1; break; }
                }
            }
            if (r.refused()) refusedPredicted++;
            if (c.shouldRefuse()) {
                refuseTotal++;
                if (r.refused()) refuseOk++;
            } else {
                answerable++;
                if (rank > 0) {
                    hitCount++;
                    rrSum += 1.0 / rank;
                }
                if (rank == 1) top1Count++;
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", mode.name());
        m.put("total", cases.size());
        m.put("answerable", answerable);
        m.put("refuseTotal", refuseTotal);
        m.put("hitRate", answerable == 0 ? 0 : round((double) hitCount / answerable));
        m.put("top1Accuracy", answerable == 0 ? 0 : round((double) top1Count / answerable));
        m.put("mrr", answerable == 0 ? 0 : round(rrSum / answerable));
        m.put("refusalPrecision", refusedPredicted == 0 ? 1 : round((double) refuseOk / refusedPredicted));
        m.put("refusalRecall", refuseTotal == 0 ? 1 : round((double) refuseOk / refuseTotal));
        return m;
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
