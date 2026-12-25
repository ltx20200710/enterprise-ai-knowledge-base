package com.ltx.rag.web;

import com.ltx.rag.common.BizException;
import com.ltx.rag.config.AuthInterceptor;
import com.ltx.rag.domain.Models.Citation;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import com.ltx.rag.service.ChatService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 问答接口：同步 ask 与 SSE 流式 stream（meta/token/citations/done/error 事件），
 * 以及会话列表/消息/删除。流式接口先完成检索生成，再逐段推送 token 事件。
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {
    private static final Logger log = LoggerFactory.getLogger(ChatController.class);
    private final ChatService chat;
    private final RagRepository repo;
    private final ExecutorService sseExecutor;

    public ChatController(ChatService chat, RagRepository repo,
                          @Qualifier("sseExecutor") ExecutorService sseExecutor) {
        this.chat = chat;
        this.repo = repo;
        this.sseExecutor = sseExecutor;
    }

    public record AskReq(String question, Long sessionId, Long kbId) {}

    @PostMapping("/ask")
    public Api.Response<Map<String, Object>> ask(HttpServletRequest req, @RequestBody AskReq body) {
        User user = AuthInterceptor.currentUser(req);
        ChatService.AskResult r = chat.ask(user, body.question(), body.sessionId(), body.kbId());
        return Api.ok(askView(r));
    }

    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(HttpServletRequest req, @RequestBody AskReq body) {
        User user = AuthInterceptor.currentUser(req);
        SseEmitter emitter = new SseEmitter(120_000L);
        AtomicReference<Future<?>> taskRef = new AtomicReference<>();
        // 客户端断开/超时即取消推送任务，不再空转生成与发送
        Runnable cancel = () -> {
            Future<?> f = taskRef.get();
            if (f != null) f.cancel(true);
        };
        emitter.onCompletion(cancel);
        emitter.onTimeout(cancel);
        emitter.onError(e -> cancel.run());
        try {
            taskRef.set(sseExecutor.submit(() -> {
                try {
                    ChatService.AskResult r = chat.askStream(
                            user, body.question(), body.sessionId(), body.kbId(),
                            sid -> sendEvent(emitter, "meta", Map.of("sessionId", sid)),
                            token -> sendEvent(emitter, "token", Map.of("text", token)));
                    emitter.send(SseEmitter.event().name("citations").data(citationViews(r.citations())));
                    Map<String, Object> done = new LinkedHashMap<>();
                    done.put("messageId", r.messageId());
                    done.put("refused", r.refused());
                    done.put("latencyMs", r.latencyMs());
                    done.put("ttftMs", r.ttftMs());
                    done.put("tokenUsage", tokenUsage(r));
                    done.put("cached", r.cached());
                    done.put("generationMode", r.generationMode());
                    emitter.send(SseEmitter.event().name("done").data(done));
                    emitter.complete();
                } catch (BizException e) {
                    sendError(emitter, e.getMessage());
                } catch (Exception e) {
                    log.warn("SSE 问答推送异常 userId={}: {}", user.id(), e.getMessage());
                    sendError(emitter, "服务器内部错误，请稍后重试");
                }
            }));
        } catch (RejectedExecutionException e) {
            log.warn("SSE 执行队列已满，拒绝流式问答 userId={}", user.id());
            sendError(emitter, "系统繁忙，请稍后重试");
        }
        return emitter;
    }

    private void sendEvent(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (IOException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void sendError(SseEmitter emitter, String message) {
        try {
            emitter.send(SseEmitter.event().name("error").data(Map.of("message", message)));
        } catch (IOException ignored) { /* 客户端已断开 */ }
        emitter.complete();
    }

    /** 按句/短语切分流式片段，模拟逐段输出。 */
    static List<String> splitPieces(String answer) {
        List<String> pieces = new java.util.ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < answer.length(); i++) {
            char c = answer.charAt(i);
            cur.append(c);
            if ((c == '。' || c == '\n' || cur.length() >= 24) && cur.length() >= 4) {
                pieces.add(cur.toString());
                cur.setLength(0);
            }
        }
        if (cur.length() > 0) pieces.add(cur.toString());
        return pieces;
    }

    @GetMapping("/sessions")
    public Api.Response<List<Map<String, Object>>> sessions(HttpServletRequest req) {
        User user = AuthInterceptor.currentUser(req);
        return Api.ok(repo.listSessions(user.id()).stream().map(row -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) row.get("id")).longValue());
            m.put("title", row.get("title"));
            Object created = row.get("created_at");
            m.put("createdAt", created == null ? null : created.toString().replace(' ', 'T'));
            m.put("messageCount", ((Number) row.get("message_count")).intValue());
            return m;
        }).toList());
    }

    @GetMapping("/sessions/{id}/messages")
    public Api.Response<List<Map<String, Object>>> messages(HttpServletRequest req, @PathVariable long id) {
        User user = AuthInterceptor.currentUser(req);
        var session = repo.findSession(id);
        if (session == null || session.userId() != user.id()) throw BizException.notFound("会话不存在");
        return Api.ok(repo.listMessages(id).stream().map(row -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) row.get("id")).longValue());
            m.put("role", row.get("role"));
            m.put("content", row.get("content"));
            m.put("citations", citationViews(chat.citationsFromJson((String) row.get("citations"))));
            Object created = row.get("created_at");
            m.put("createdAt", created == null ? null : created.toString().replace(' ', 'T'));
            m.put("refused", Boolean.TRUE.equals(row.get("refused")));
            m.put("latencyMs", row.get("latency_ms") == null ? null : ((Number) row.get("latency_ms")).longValue());
            m.put("promptTokens", row.get("prompt_tokens") == null ? null : ((Number) row.get("prompt_tokens")).intValue());
            m.put("completionTokens", row.get("completion_tokens") == null ? null : ((Number) row.get("completion_tokens")).intValue());
            m.put("cached", Boolean.TRUE.equals(row.get("cached")));
            return m;
        }).toList());
    }

    @DeleteMapping("/sessions/{id}")
    public Api.Response<Map<String, Object>> deleteSession(HttpServletRequest req, @PathVariable long id) {
        User user = AuthInterceptor.currentUser(req);
        var session = repo.findSession(id);
        if (session == null || session.userId() != user.id()) throw BizException.notFound("会话不存在");
        repo.deleteSession(id);
        return Api.ok(Map.of("deleted", true));
    }

    private Map<String, Object> askView(ChatService.AskResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sessionId", r.sessionId());
        m.put("messageId", r.messageId());
        m.put("answer", r.answer());
        m.put("citations", citationViews(r.citations()));
        m.put("refused", r.refused());
        m.put("latencyMs", r.latencyMs());
        m.put("ttftMs", r.ttftMs());
        m.put("tokenUsage", tokenUsage(r));
        m.put("cached", r.cached());
        m.put("generationMode", r.generationMode());
        return m;
    }

    private Map<String, Object> tokenUsage(ChatService.AskResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("promptTokens", r.promptTokens());
        m.put("completionTokens", r.completionTokens());
        m.put("totalTokens", r.promptTokens() + r.completionTokens());
        return m;
    }

    static List<Map<String, Object>> citationViews(List<Citation> citations) {
        return citations.stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("docId", c.docId());
            m.put("docTitle", c.docTitle());
            m.put("section", c.section());
            m.put("chunkId", c.chunkId());
            m.put("snippet", c.snippet());
            m.put("score", c.score());
            return m;
        }).toList();
    }
}
