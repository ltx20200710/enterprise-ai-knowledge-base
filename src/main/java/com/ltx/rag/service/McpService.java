package com.ltx.rag.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ltx.rag.common.BizException;
import com.ltx.rag.common.JwtUtil;
import com.ltx.rag.core.AgentTools;
import com.ltx.rag.core.ToolRegistry;
import com.ltx.rag.domain.Models.McpApiKey;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * MCP（Model Context Protocol）服务端：Streamable HTTP + JSON-RPC 2.0。
 * 支持 initialize / notifications/initialized / ping / tools/list / tools/call；
 * 鉴权 Header X-Api-Key 或 Authorization Bearer JWT，工具权限与问答一致（部门隔离），
 * 每次调用（含越权拒绝、参数错误、限流、未预期异常）全部审计落库，审计 detail 中 query 脱敏。
 *
 * API Key 治理：每用户上限 5 个、90 天过期、改密全吊销、last_used_at 节流写；
 * 限流按 userId 计（不按 key，防多 key 绕过），所有 JSON-RPC 方法统一限流。
 */
@Service
public class McpService {
    private static final Logger log = LoggerFactory.getLogger(McpService.class);
    public static final String PROTOCOL_VERSION = "2025-03-26";
    static final int MAX_KEYS_PER_USER = 5;
    static final int KEY_EXPIRE_DAYS = 90;
    static final int MAX_KEY_NAME_LENGTH = 64;

    public record RpcResult(int httpStatus, Map<String, Object> body) {}
    private record Caller(User user) {}

    private static final ObjectMapper mapper = new ObjectMapper();
    private final RagRepository repo;
    private final ToolRegistry registry;
    private final RateLimiter rateLimiter;
    private final String jwtSecret;
    private final int mcpPerMinute;
    private final SecureRandom random = new SecureRandom();

    public McpService(RagRepository repo, ToolRegistry registry, RateLimiter rateLimiter, String jwtSecret,
                      @Value("${rag.rate.mcp-per-minute:60}") int mcpPerMinute) {
        this.repo = repo;
        this.registry = registry;
        this.rateLimiter = rateLimiter;
        this.jwtSecret = jwtSecret;
        this.mcpPerMinute = mcpPerMinute;
    }

    // ---------- API Key 管理 ----------
    public Map<String, Object> createKey(User user, String name) {
        String keyName = name == null || name.isBlank() ? "默认密钥" : name.strip();
        if (keyName.length() > MAX_KEY_NAME_LENGTH) {
            throw BizException.badRequest("密钥名称过长（上限 " + MAX_KEY_NAME_LENGTH + " 字）");
        }
        if (repo.countActiveApiKeys(user.id()) >= MAX_KEYS_PER_USER) {
            throw BizException.conflict("API Key 数量已达上限（" + MAX_KEYS_PER_USER + " 个），请先删除不用的密钥");
        }
        byte[] buf = new byte[24];
        random.nextBytes(buf);
        String plain = "rag_" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
        String prefix = plain.substring(0, 12);
        LocalDateTime expiresAt = LocalDateTime.now().plusDays(KEY_EXPIRE_DAYS);
        long id = repo.insertApiKey(user.id(), keyName, prefix, sha256(plain), expiresAt);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", keyName);
        m.put("apiKey", plain); // 明文仅此一次返回，库中只存 SHA-256
        m.put("maskedKey", prefix + "****");
        m.put("createdAt", LocalDateTime.now().toString());
        m.put("expiresAt", expiresAt.toString());
        return m;
    }

    public List<Map<String, Object>> listKeys(User user) {
        return repo.listApiKeys(user.id()).stream().map(k -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", k.id());
            m.put("name", k.name());
            m.put("maskedKey", k.keyPrefix() + "****");
            m.put("enabled", k.enabled());
            m.put("createdAt", k.createdAt() == null ? null : k.createdAt().toString());
            m.put("lastUsedAt", k.lastUsedAt() == null ? null : k.lastUsedAt().toString());
            m.put("expiresAt", k.expiresAt() == null ? null : k.expiresAt().toString());
            return m;
        }).toList();
    }

    public boolean deleteKey(User user, long id) {
        return repo.deleteApiKey(id, user.id()) > 0;
    }

    static String sha256(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    // ---------- JSON-RPC 处理 ----------
    public RpcResult handle(Map<String, Object> request, String apiKeyHeader, String authHeader) {
        Object id = request.get("id");
        Object jsonrpc = request.get("jsonrpc");
        if (jsonrpc != null && !"2.0".equals(String.valueOf(jsonrpc))) {
            return new RpcResult(400, error(id, -32600, "Invalid Request: jsonrpc 必须为 2.0"));
        }
        String method = Objects.toString(request.get("method"), "");
        Caller caller = authenticate(apiKeyHeader, authHeader);
        if (caller == null) {
            return new RpcResult(401, error(id, -32001, "未授权：请提供有效的 X-Api-Key 或 Bearer JWT"));
        }
        User user = caller.user();
        // 所有 JSON-RPC 方法统一限流（按 userId，防多 key 叠加配额）
        if (!rateLimiter.tryAcquire("mcp:user:" + user.id(), mcpPerMinute)) {
            audit(auditToolName(method, request), user, "RATE_LIMITED",
                    System.currentTimeMillis(), "超过 " + mcpPerMinute + " 次/分钟上限");
            return new RpcResult(200, error(id, -32000,
                    "调用过于频繁，超过上限 " + mcpPerMinute + " 次/分钟"));
        }
        // JSON-RPC 通知（无 id 且以 notifications/ 开头）按规范返回 202 且无响应体
        if (id == null && method.startsWith("notifications/")) {
            return new RpcResult(202, null);
        }
        try {
            return switch (method) {
                case "initialize" -> new RpcResult(200, result(id, initializeResult()));
                case "notifications/initialized" -> new RpcResult(202, null);
                case "ping" -> new RpcResult(200, result(id, Map.of()));
                case "tools/list" -> new RpcResult(200, result(id, toolsList()));
                case "tools/call" -> toolsCall(id, request, caller);
                default -> new RpcResult(200, error(id, -32601, "未知方法: " + truncate(method, 64)));
            };
        } catch (Exception e) {
            // 未预期异常也写审计并返回 JSON-RPC error，不把堆栈/内部细节外泄
            log.warn("MCP 处理异常 method={} userId={}", method, user.id(), e);
            audit(auditToolName(method, request), user, "ERROR",
                    System.currentTimeMillis(), "内部错误");
            return new RpcResult(200, error(id, -32603, "内部错误，请稍后重试"));
        }
    }

    /** 审计 tool_name：tools/call 记工具名，其余记方法名。 */
    @SuppressWarnings("unchecked")
    private String auditToolName(String method, Map<String, Object> request) {
        if ("tools/call".equals(method) && request.get("params") instanceof Map) {
            Object name = ((Map<String, Object>) request.get("params")).get("name");
            return Objects.toString(name, method);
        }
        return method;
    }

    private Caller authenticate(String apiKeyHeader, String authHeader) {
        if (apiKeyHeader != null && !apiKeyHeader.isBlank()) {
            McpApiKey key = repo.findApiKeyByHash(sha256(apiKeyHeader.strip())); // 含过期校验
            if (key == null) return null;
            User user = repo.findUserById(key.userId());
            if (user == null || !user.enabled()) return null;
            repo.touchApiKey(key.id()); // SQL 层节流：距上次 >60s 才写
            return new Caller(user);
        }
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            JwtUtil.Claims claims = JwtUtil.parse(jwtSecret, authHeader.substring(7).strip());
            if (claims == null || repo.isTokenRevoked(claims.jti())) return null;
            User user = repo.findUserById(claims.userId());
            if (user == null || !user.enabled() || user.tokenVersion() != claims.tokenVersion()) return null;
            return new Caller(user);
        }
        return null;
    }

    private Map<String, Object> initializeResult() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("protocolVersion", PROTOCOL_VERSION);
        m.put("capabilities", Map.of("tools", Map.of("listChanged", false)));
        m.put("serverInfo", Map.of("name", "enterprise-rag", "version", "1.0.0"));
        m.put("instructions", "企业知识库 MCP 服务：search_documents 检索有权访问的文档片段，"
                + "get_department_directory 查询部门目录，get_document_chunk 获取分块全文。结果按调用者部门权限过滤。");
        return m;
    }

    private Map<String, Object> toolsList() {
        List<Map<String, Object>> tools = registry.mcpDefinitions().stream().map(d -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", d.name());
            m.put("description", d.description());
            m.put("inputSchema", d.inputSchema());
            return m;
        }).toList();
        return Map.of("tools", tools);
    }

    @SuppressWarnings("unchecked")
    private RpcResult toolsCall(Object id, Map<String, Object> request, Caller caller) {
        long start = System.currentTimeMillis();
        Map<String, Object> params = request.get("params") instanceof Map
                ? (Map<String, Object>) request.get("params") : Map.of();
        String name = Objects.toString(params.get("name"), "");
        Map<String, Object> args = params.get("arguments") instanceof Map
                ? (Map<String, Object>) params.get("arguments") : Map.of();
        User user = caller.user();

        if (!ToolRegistry.MCP_TOOLS.contains(name)) {
            audit(name, user, "ERROR", start, "未知工具");
            return new RpcResult(200, error(id, -32602, "未知工具: " + truncate(name, 64)));
        }
        try {
            Object value = registry.execute(user, name, args);
            audit(name, user, "SUCCESS", start, summarizeArgs(args));
            Map<String, Object> content = new LinkedHashMap<>();
            content.put("content", List.of(Map.of("type", "text", "text", toJson(value))));
            content.put("structuredContent", value);
            content.put("isError", false);
            return new RpcResult(200, result(id, content));
        } catch (AgentTools.ToolException e) {
            boolean denied = AgentTools.ToolException.DENIED.equals(e.kind());
            boolean notFound = AgentTools.ToolException.NOT_FOUND.equals(e.kind());
            boolean invalid = AgentTools.ToolException.INVALID_PARAMS.equals(e.kind());
            audit(name, user, denied ? "DENIED" : "ERROR", start, summarizeArgs(args));
            int code = invalid ? -32602 : -32000;
            // 不存在/无权对外统一文案，不泄露越权资源存在性
            String message = (denied || notFound) ? "资源不存在或无权访问" : e.getMessage();
            return new RpcResult(200, error(id, code, message));
        } catch (Exception e) {
            log.warn("MCP 工具执行异常 tool={} userId={}", name, user.id(), e);
            audit(name, user, "ERROR", start, "内部错误");
            return new RpcResult(200, error(id, -32603, "内部错误，请稍后重试"));
        }
    }

    private void audit(String tool, User user, String status, long start, String detail) {
        repo.insertAudit(tool, user.id(), user.username(), user.departmentId(), status,
                Math.max(0, System.currentTimeMillis() - start), detail);
    }

    /**
     * 审计参数摘要（脱敏）：query 只存长度+前 20 字，其它字符串参数截断 32 字，
     * 避免用户完整问题/敏感内容长期落审计表。
     */
    public static String summarizeArgs(Map<String, Object> args) {
        if (args == null || args.isEmpty()) return "{}";
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : args.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(e.getKey()).append('=');
            Object v = e.getValue();
            if (v instanceof String s) {
                if ("query".equals(e.getKey())) {
                    sb.append("[len=").append(s.length()).append("]")
                            .append(s, 0, Math.min(20, s.length()))
                            .append(s.length() > 20 ? "…" : "");
                } else {
                    sb.append(s, 0, Math.min(32, s.length())).append(s.length() > 32 ? "…" : "");
                }
            } else {
                sb.append(v);
            }
        }
        return sb.append('}').toString();
    }

    private static String truncate(String s, int max) {
        return s == null ? "" : (s.length() <= max ? s : s.substring(0, max));
    }

    private Map<String, Object> result(Object id, Object result) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("result", result);
        return m;
    }

    private Map<String, Object> error(Object id, int code, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("error", Map.of("code", code, "message", message));
        return m;
    }

    private String toJson(Object o) {
        try { return mapper.writeValueAsString(o); }
        catch (Exception e) {
            log.warn("MCP 结果 JSON 序列化失败: {}", e.getMessage());
            return "null";
        }
    }
}
