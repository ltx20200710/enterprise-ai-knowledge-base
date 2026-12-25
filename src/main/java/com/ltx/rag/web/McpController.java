package com.ltx.rag.web;

import com.ltx.rag.common.BizException;
import com.ltx.rag.config.AuthInterceptor;
import com.ltx.rag.core.ToolRegistry;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import com.ltx.rag.service.McpService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 入口（POST /mcp，JSON-RPC 2.0 / Streamable HTTP）与 MCP 管理接口
 * （工具列表、审计日志、个人 API Key 管理）。/mcp 不走 JWT 拦截器，由 McpService 自行鉴权
 * （X-Api-Key 或 Bearer JWT）。
 */
@RestController
public class McpController {
    private final McpService mcp;
    private final ToolRegistry registry;
    private final RagRepository repo;

    public McpController(McpService mcp, ToolRegistry registry, RagRepository repo) {
        this.mcp = mcp;
        this.registry = registry;
        this.repo = repo;
    }

    public record CreateKeyReq(String name) {}

    @PostMapping("/mcp")
    public ResponseEntity<Map<String, Object>> rpc(@RequestBody(required = false) Map<String, Object> request,
                                                   @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
                                                   @RequestHeader(value = "Authorization", required = false) String auth) {
        if (request == null) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("jsonrpc", "2.0");
            err.put("id", null);
            err.put("error", Map.of("code", -32700, "message", "Parse error: 请求体须为 JSON-RPC 对象"));
            return ResponseEntity.badRequest().body(err);
        }
        McpService.RpcResult r = mcp.handle(request, apiKey, auth);
        if (r.body() == null) return ResponseEntity.status(r.httpStatus()).build();
        return ResponseEntity.status(r.httpStatus()).body(r.body());
    }

    @GetMapping("/api/mcp/tools")
    public Api.Response<List<Map<String, Object>>> tools() {
        Map<String, Long> counts = repo.auditCountByTool();
        return Api.ok(registry.mcpDefinitions().stream().map(d -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", d.name());
            m.put("description", d.description());
            m.put("inputSchema", d.inputSchema());
            m.put("permission", d.permission());
            m.put("callCount", counts.getOrDefault(d.name(), 0L));
            return m;
        }).toList());
    }

    /** MCP 审计日志含全员调用记录，仅系统管理员可见。 */
    @GetMapping("/api/mcp/audit")
    public Api.Response<List<Map<String, Object>>> audit(HttpServletRequest req,
                                                         @RequestParam(defaultValue = "50") int limit) {
        User user = AuthInterceptor.currentUser(req);
        if (!user.isSysAdmin()) throw BizException.forbidden("需要系统管理员权限");
        int capped = Math.max(1, Math.min(200, limit));
        return Api.ok(repo.listAudit(capped).stream().map(row -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", ((Number) row.get("id")).longValue());
            m.put("toolName", row.get("tool_name"));
            m.put("username", row.get("username"));
            m.put("departmentName", row.get("department_name"));
            m.put("status", row.get("status"));
            m.put("latencyMs", ((Number) row.get("latency_ms")).longValue());
            Object created = row.get("created_at");
            m.put("createdAt", created == null ? null : created.toString().replace(' ', 'T'));
            m.put("detail", row.get("detail"));
            return m;
        }).toList());
    }

    @GetMapping("/api/mcp/keys")
    public Api.Response<List<Map<String, Object>>> keys(HttpServletRequest req) {
        return Api.ok(mcp.listKeys(AuthInterceptor.currentUser(req)));
    }

    @PostMapping("/api/mcp/keys")
    public Api.Response<Map<String, Object>> createKey(HttpServletRequest req, @RequestBody CreateKeyReq body) {
        return Api.ok(mcp.createKey(AuthInterceptor.currentUser(req), body.name()));
    }

    @DeleteMapping("/api/mcp/keys/{id}")
    public Api.Response<Map<String, Object>> deleteKey(HttpServletRequest req, @PathVariable long id) {
        User user = AuthInterceptor.currentUser(req);
        if (!mcp.deleteKey(user, id)) throw BizException.notFound("API Key 不存在");
        return Api.ok(Map.of("deleted", true));
    }
}
