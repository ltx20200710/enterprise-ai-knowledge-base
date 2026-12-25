package com.ltx.rag.web;

import com.ltx.rag.common.BizException;
import com.ltx.rag.config.AuthInterceptor;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.FeedbackRepository;
import com.ltx.rag.repo.RagRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 回答反馈闭环接口：
 * 1) 员工对自己的助手回答点赞（UP）/点踩（DOWN）并附纠错说明；
 * 2) 系统管理员查看反馈列表与好评率；
 * 3) 管理员一键将点踩样本晋升为 eval_cases 评估集用例，形成「问答 → 反馈 → 评估回归」数据飞轮。
 */
@RestController
public class FeedbackController {
    private static final Set<String> VALID_RATINGS = Set.of("UP", "DOWN");
    private final FeedbackRepository feedbackRepo;
    private final RagRepository ragRepo;

    public FeedbackController(FeedbackRepository feedbackRepo, RagRepository ragRepo) {
        this.feedbackRepo = feedbackRepo;
        this.ragRepo = ragRepo;
    }

    public record FeedbackReq(String rating, String comment) {}
    public record PromoteReq(String expectedDocTitle, String expectedKeywords, Boolean shouldRefuse, String departmentCode) {}

    @PostMapping("/api/chat/messages/{messageId}/feedback")
    public Api.Response<Map<String, Object>> submit(HttpServletRequest req,
                                                    @PathVariable long messageId,
                                                    @RequestBody FeedbackReq body) {
        User user = AuthInterceptor.currentUser(req);
        if (body == null || body.rating() == null || !VALID_RATINGS.contains(body.rating().toUpperCase())) {
            throw BizException.badRequest("rating 必须为 UP 或 DOWN");
        }
        Map<String, Object> msg = feedbackRepo.findAssistantMessage(messageId);
        if (msg == null || ((Number) msg.get("user_id")).longValue() != user.id()) {
            throw BizException.notFound("消息不存在");
        }
        if (!"assistant".equalsIgnoreCase(String.valueOf(msg.get("role")))) {
            throw BizException.badRequest("只能对助手回答提交反馈");
        }
        long sessionId = ((Number) msg.get("session_id")).longValue();
        String rating = body.rating().toUpperCase();
        String comment = body.comment() == null ? null : body.comment().strip();
        long id = feedbackRepo.upsertFeedback(messageId, sessionId, user.id(), rating, comment);
        return Api.ok(Map.of("id", id, "messageId", messageId, "rating", rating, "status", "OPEN"));
    }

    @GetMapping("/api/admin/feedback")
    public Api.Response<Map<String, Object>> list(HttpServletRequest req,
                                                  @RequestParam(required = false) String rating,
                                                  @RequestParam(required = false) String status,
                                                  @RequestParam(defaultValue = "50") int limit) {
        requireSysAdmin(req);
        int capped = Math.max(1, Math.min(200, limit));
        List<Map<String, Object>> items = feedbackRepo.listFeedback(rating, status, capped).stream().map(row -> {
            long sid = ((Number) row.get("session_id")).longValue();
            long mid = ((Number) row.get("message_id")).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) row.get("id")).longValue());
            m.put("messageId", mid);
            m.put("username", row.get("username"));
            m.put("departmentCode", row.get("dept_code"));
            m.put("question", feedbackRepo.findPrecedingUserQuestion(sid, mid));
            m.put("answer", row.get("answer"));
            m.put("rating", row.get("rating"));
            m.put("comment", row.get("comment"));
            m.put("status", row.get("status"));
            Object created = row.get("created_at");
            m.put("createdAt", created == null ? null : created.toString().replace(' ', 'T'));
            return m;
        }).toList();
        Map<String, Long> counts = feedbackRepo.countByRating();
        long up = counts.getOrDefault("UP", 0L);
        long down = counts.getOrDefault("DOWN", 0L);
        double upRate = (up + down) == 0 ? 1.0 : Math.round(up * 10000.0 / (up + down)) / 10000.0;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("upCount", up);
        out.put("downCount", down);
        out.put("positiveRate", upRate);
        out.put("items", items);
        return Api.ok(out);
    }

    /** 管理员一键将用户反馈样本晋升为 eval_cases 评估集用例，用于后续回归评测。 */
    @PostMapping("/api/admin/feedback/{id}/promote")
    public Api.Response<Map<String, Object>> promote(HttpServletRequest req,
                                                     @PathVariable long id,
                                                     @RequestBody(required = false) PromoteReq body) {
        requireSysAdmin(req);
        Map<String, Object> fb = feedbackRepo.findFeedback(id);
        if (fb == null) throw BizException.notFound("反馈记录不存在");
        long sid = ((Number) fb.get("session_id")).longValue();
        long mid = ((Number) fb.get("message_id")).longValue();
        String question = feedbackRepo.findPrecedingUserQuestion(sid, mid);
        if (question.isBlank()) throw BizException.badRequest("未找到关联的原始提问");
        String dept = body != null && body.departmentCode() != null && !body.departmentCode().isBlank()
                ? body.departmentCode().strip().toUpperCase()
                : (fb.get("dept_code") == null ? "IT" : String.valueOf(fb.get("dept_code")));
        boolean shouldRefuse = body != null && Boolean.TRUE.equals(body.shouldRefuse());
        String expectedDoc = body == null ? null : body.expectedDocTitle();
        String expectedKw = body == null ? null : body.expectedKeywords();
        long evalCaseId = ragRepo.insertEvalCase(question, expectedDoc, expectedKw, shouldRefuse, dept);
        feedbackRepo.updateStatus(id, "PROMOTED");
        return Api.ok(Map.of("feedbackId", id, "evalCaseId", evalCaseId, "status", "PROMOTED", "question", question));
    }

    private User requireSysAdmin(HttpServletRequest req) {
        User user = AuthInterceptor.currentUser(req);
        if (!user.isSysAdmin()) throw BizException.forbidden("需要系统管理员权限");
        return user;
    }
}
