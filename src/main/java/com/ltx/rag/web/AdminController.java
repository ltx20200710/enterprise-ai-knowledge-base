package com.ltx.rag.web;

import com.ltx.rag.common.BizException;
import com.ltx.rag.config.AuthInterceptor;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import com.ltx.rag.service.AuthService;
import com.ltx.rag.service.EvalService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.*;

/**
 * 管理与统计接口：数据看板/用户管理/评估集与评估运行/审计日志统一限系统管理员，
 * 个人用量与配额（按自然月）、健康检查。全部数字来自真实落库数据（消息/用量/审计表聚合）。
 */
@RestController
@RequestMapping("/api")
public class AdminController {
    private final RagRepository repo;
    private final EvalService eval;
    private final long quota;
    private final com.ltx.rag.service.AnswerCache answerCache;
    private final com.ltx.rag.service.RateLimiter rateLimiter;
    private final com.ltx.rag.core.EmbeddingClient embeddingClient;
    private final com.ltx.rag.core.AnswerEngine answerEngine;

    public AdminController(RagRepository repo, EvalService eval,
                           com.ltx.rag.service.AnswerCache answerCache,
                           com.ltx.rag.service.RateLimiter rateLimiter,
                           com.ltx.rag.core.EmbeddingClient embeddingClient,
                           com.ltx.rag.core.AnswerEngine answerEngine,
                           @Value("${rag.quota.monthly-tokens:200000}") long quota) {
        this.repo = repo;
        this.eval = eval;
        this.answerCache = answerCache;
        this.rateLimiter = rateLimiter;
        this.embeddingClient = embeddingClient;
        this.answerEngine = answerEngine;
        this.quota = quota;
    }

    /** clearDepartment=true 表示把用户移出部门（departmentId 置空，仅公开库可见）。 */
    public record UpdateUserReq(String role, Long departmentId, Boolean enabled, Boolean clearDepartment) {}

    @GetMapping("/health")
    public Api.Response<Map<String, Object>> health() {
        return Api.ok(Map.of("status", "UP"));
    }

    /** 运行时组件模式（仅系统管理员可见）：供运维与全栈验证确认 pgvector / Redis 缓存 / 限流零降级。 */
    @GetMapping("/admin/system")
    public Api.Response<Map<String, Object>> system(HttpServletRequest req) {
        requireSysAdmin(req);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", "UP");
        m.put("pgvector", repo.pgvectorEnabled());
        m.put("answerCacheMode", answerCache.mode());
        m.put("rateLimiterMode", rateLimiter.mode());
        m.put("embeddingMode", embeddingClient.mode());
        m.put("llmConfigured", answerEngine.llmConfigured());
        return Api.ok(m);
    }

    @GetMapping("/admin/dashboard")
    public Api.Response<Map<String, Object>> dashboard(HttpServletRequest req) {
        requireSysAdmin(req);
        int answered = repo.countAnswered();
        int refused = repo.countRefused();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("questionCount", repo.countQuestions());
        m.put("todayQuestions", repo.countTodayQuestions());
        m.put("hitRate", answered == 0 ? 0 : round((double) (answered - refused) / answered));
        m.put("refusedCount", refused);
        m.put("totalTokens", repo.totalTokens());
        m.put("docCount", repo.countDocuments());
        m.put("chunkCount", repo.countChunks());
        m.put("kbCount", repo.countKbs());
        m.put("userCount", repo.countUsers());
        m.put("mcpCallCount", repo.countAudit());
        m.put("tokenByKb", repo.tokensByKb().stream().map(row -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("kbName", row.get("kb_name"));
            x.put("tokens", ((Number) row.get("tokens")).longValue());
            return x;
        }).toList());
        m.put("questionsByDay", questionsByDay());
        m.put("topQuestions", repo.topQuestions(8).stream().map(row -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("question", row.get("question"));
            x.put("count", ((Number) row.get("c")).intValue());
            return x;
        }).toList());
        return Api.ok(m);
    }

    /** 近 14 天每日提问量，缺失日期补 0。 */
    private List<Map<String, Object>> questionsByDay() {
        Map<String, Integer> byDate = new HashMap<>();
        for (Map<String, Object> row : repo.questionsByDay()) {
            byDate.put(row.get("d").toString(), ((Number) row.get("c")).intValue());
        }
        List<Map<String, Object>> out = new ArrayList<>();
        LocalDate today = LocalDate.now();
        for (int i = 13; i >= 0; i--) {
            LocalDate d = today.minusDays(i);
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("date", d.toString());
            x.put("count", byDate.getOrDefault(d.toString(), 0));
            out.add(x);
        }
        return out;
    }

    @GetMapping("/admin/users")
    public Api.Response<List<Map<String, Object>>> users(HttpServletRequest req) {
        requireSysAdmin(req);
        return Api.ok(repo.listUsers().stream().map(u -> {
            Map<String, Object> m = AuthService.userView(u);
            m.put("enabled", u.enabled());
            return m;
        }).toList());
    }

    @PutMapping("/admin/users/{id}")
    public Api.Response<Map<String, Object>> updateUser(HttpServletRequest req, @PathVariable long id,
                                                        @RequestBody UpdateUserReq body) {
        User me = requireSysAdmin(req);
        User target = repo.findUserById(id);
        if (target == null) throw BizException.notFound("用户不存在");
        String role = body.role() == null ? target.role() : body.role().toUpperCase();
        if (!Set.of("SYS_ADMIN", "DEPT_ADMIN", "EMPLOYEE").contains(role)) {
            throw BizException.badRequest("role 只能为 SYS_ADMIN/DEPT_ADMIN/EMPLOYEE");
        }
        Long deptId = Boolean.TRUE.equals(body.clearDepartment()) ? null
                : body.departmentId() != null ? body.departmentId() : target.departmentId();
        if (deptId != null && repo.findDepartment(deptId) == null) throw BizException.badRequest("部门不存在");
        boolean enabled = body.enabled() != null ? body.enabled() : target.enabled();
        if (id == me.id() && (!enabled || !"SYS_ADMIN".equals(role))) {
            throw BizException.badRequest("不能禁用或降级当前登录的系统管理员账号");
        }
        repo.updateUserAdmin(id, role, deptId, enabled);
        Map<String, Object> m = AuthService.userView(repo.findUserById(id));
        m.put("enabled", enabled);
        return Api.ok(m);
    }

    /** 管理端审计日志：MCP 工具调用审计（成功/拒绝/错误）统一视图。 */
    @GetMapping("/admin/audit-logs")
    public Api.Response<List<Map<String, Object>>> auditLogs(HttpServletRequest req,
                                                              @RequestParam(defaultValue = "100") int limit) {
        requireSysAdmin(req);
        int capped = Math.max(1, Math.min(limit, 500));
        return Api.ok(repo.listAudit(capped).stream().map(row -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) row.get("id")).longValue());
            m.put("username", row.get("username"));
            m.put("action", "MCP:" + row.get("tool_name") + " " + row.get("status"));
            m.put("detail", row.get("detail"));
            m.put("createdAt", String.valueOf(row.get("created_at")));
            return m;
        }).toList());
    }

    @GetMapping("/eval/cases")
    public Api.Response<List<Map<String, Object>>> evalCases(HttpServletRequest req) {
        requireSysAdmin(req);
        return Api.ok(repo.listEvalCases().stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.id());
            m.put("question", c.question());
            m.put("expectedDocTitle", c.expectedDocTitle());
            m.put("expectedKeywords", c.expectedKeywords());
            m.put("shouldRefuse", c.shouldRefuse());
            m.put("departmentCode", c.departmentCode());
            return m;
        }).toList());
    }

    @PostMapping("/eval/run")
    public Api.Response<Map<String, Object>> evalRun(HttpServletRequest req) {
        requireSysAdmin(req);
        return Api.ok(eval.run());
    }

    @GetMapping("/eval/runs")
    public Api.Response<List<Map<String, Object>>> evalRuns(HttpServletRequest req) {
        requireSysAdmin(req);
        return Api.ok(repo.listEvalRuns().stream().map(eval::runView).toList());
    }

    /** 检索模式消融对比评测（纯向量 / 纯 BM25 / 混合 RRF / 混合 RRF+特征重排，主集+独立留出集）。 */
    @GetMapping("/eval/ablation")
    public Api.Response<Map<String, Object>> evalAblation(HttpServletRequest req) {
        requireSysAdmin(req);
        return Api.ok(eval.runAblation());
    }

    @GetMapping("/usage/me")
    public Api.Response<Map<String, Object>> usageMe(HttpServletRequest req) {
        User user = AuthInterceptor.currentUser(req);
        // 用量口径与配额一致：按自然月统计（不再是全时累计）
        LocalDate first = LocalDate.now().withDayOfMonth(1);
        Map<String, Object> usage = repo.usageOfUserBetween(user.id(),
                first.atStartOfDay(), first.plusMonths(1).atStartOfDay());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalTokens", ((Number) usage.get("tokens")).longValue());
        m.put("questionCount", ((Number) usage.get("questions")).intValue());
        m.put("quota", quota);
        m.put("byKb", repo.tokensByKbOfUser(user.id()).stream().map(row -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("kbName", row.get("kb_name"));
            x.put("tokens", ((Number) row.get("tokens")).longValue());
            return x;
        }).toList());
        return Api.ok(m);
    }

    private User requireSysAdmin(HttpServletRequest req) {
        User user = AuthInterceptor.currentUser(req);
        if (!user.isSysAdmin()) throw BizException.forbidden("需要系统管理员权限");
        return user;
    }

    private double round(double v) { return Math.round(v * 10000.0) / 10000.0; }
}
