package com.ltx.rag.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.concurrent.*;

/**
 * Agent 工具注册表：由 LangChain4j ToolSpecifications 从 @Tool 注解生成工具规格（名称/描述/参数 Schema），
 * 统一承担参数校验（含长度上限）、执行超时兜底（5 秒），执行器为有界线程池（队列满拒绝）。
 * MCP 服务端与大模型 AiServices 共用本注册表的工具定义与执行入口，保证权限口径一致。
 */
@Component
public class ToolRegistry {
    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);
    private static final long TIMEOUT_MS = 5000;

    /** 对外暴露的工具定义（MCP tools/list 与 /api/mcp/tools 共用）。 */
    public record ToolDef(String name, String description, Map<String, Object> inputSchema, String permission) {}

    private static final ObjectMapper mapper = new ObjectMapper();
    private final HybridRetriever retriever;
    private final RagRepository repo;
    private final List<ToolDef> defs;
    private final ExecutorService executor;

    /** MCP 对外开放的工具（写操作工具仅供 Agent 引导，不经 MCP 暴露）。 */
    public static final List<String> MCP_TOOLS = List.of("search_documents", "get_department_directory", "get_document_chunk");

    public ToolRegistry(HybridRetriever retriever, RagRepository repo,
                        @Qualifier("toolExecutor") ExecutorService executor) {
        this.retriever = retriever;
        this.repo = repo;
        this.executor = executor;
        List<ToolDef> list = new ArrayList<>();
        for (ToolSpecification spec : ToolSpecifications.toolSpecificationsFrom(AgentTools.class)) {
            list.add(new ToolDef(spec.name(), spec.description(), schemaOf(spec), permissionOf(spec.name())));
        }
        list.sort(Comparator.comparing(d -> {
            int i = MCP_TOOLS.indexOf(d.name());
            return i < 0 ? 99 : i;
        }));
        this.defs = List.copyOf(list);
    }

    public List<ToolDef> definitions() { return defs; }

    public List<ToolDef> mcpDefinitions() {
        return defs.stream().filter(d -> MCP_TOOLS.contains(d.name())).toList();
    }

    public boolean exists(String name) {
        return defs.stream().anyMatch(d -> d.name().equals(name));
    }

    private String permissionOf(String name) {
        return switch (name) {
            case "search_documents" -> "登录用户（结果按部门权限过滤）";
            case "get_department_directory" -> "登录用户";
            case "get_document_chunk" -> "登录用户（需对分块所属知识库有访问权限）";
            case "request_document_upload" -> "部门管理员（仅引导，不直接执行）";
            default -> "登录用户";
        };
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> schemaOf(ToolSpecification spec) {
        try {
            Map<String, Object> json = mapper.readValue(spec.toJson(), Map.class);
            Object params = json.get("parameters");
            if (params instanceof Map) return (Map<String, Object>) params;
        } catch (Exception e) {
            log.warn("工具 {} 参数 Schema 解析失败，退化为宽松 schema: {}", spec.name(), e.getMessage());
        }
        return Map.of("type", "object", "properties", Map.of());
    }

    /** 校验参数并执行工具（超时兜底）。参数错误抛 INVALID_PARAMS，越权抛 DENIED。 */
    public Object execute(User user, String name, Map<String, Object> args) {
        if (args == null) args = Map.of();
        AgentTools tools = new AgentTools(user, retriever, repo);
        Callable<Object> task = switch (name) {
            case "search_documents" -> {
                String query = requireString(args, "query", 1000);
                Integer topK = optionalInt(args, "topK");
                yield () -> tools.searchDocuments(query, topK);
            }
            case "get_department_directory" -> tools::getDepartmentDirectory;
            case "get_document_chunk" -> {
                long chunkId = requireLong(args, "chunkId");
                yield () -> tools.getDocumentChunk(chunkId);
            }
            case "request_document_upload" -> {
                String kbName = requireString(args, "kbName", 128);
                String fileName = requireString(args, "fileName", 255);
                yield () -> tools.requestDocumentUpload(kbName, fileName);
            }
            default -> throw new AgentTools.ToolException(AgentTools.ToolException.INVALID_PARAMS, "未知工具: " + name);
        };
        Future<Object> future;
        try {
            future = executor.submit(task);
        } catch (RejectedExecutionException e) {
            log.warn("工具执行队列已满，拒绝调用: {}", name);
            throw new AgentTools.ToolException("ERROR", "系统繁忙，请稍后重试");
        }
        try {
            return future.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new AgentTools.ToolException("TIMEOUT", "工具执行超时（" + TIMEOUT_MS + "ms）: " + name);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof AgentTools.ToolException te) throw te;
            throw new AgentTools.ToolException("ERROR", "工具执行失败: " + name);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AgentTools.ToolException("ERROR", "工具执行被中断: " + name);
        }
    }

    private String requireString(Map<String, Object> args, String key, int maxLength) {
        Object v = args.get(key);
        if (v == null || v.toString().isBlank()) {
            throw new AgentTools.ToolException(AgentTools.ToolException.INVALID_PARAMS, "缺少必填参数: " + key);
        }
        if (!(v instanceof String)) {
            throw new AgentTools.ToolException(AgentTools.ToolException.INVALID_PARAMS, "参数类型错误（应为 string）: " + key);
        }
        String s = (String) v;
        if (s.length() > maxLength) {
            throw new AgentTools.ToolException(AgentTools.ToolException.INVALID_PARAMS,
                    "参数过长（上限 " + maxLength + " 字）: " + key);
        }
        return s;
    }

    private long requireLong(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v instanceof Number n) return n.longValue();
        throw new AgentTools.ToolException(AgentTools.ToolException.INVALID_PARAMS, "缺少或类型错误的参数（应为 integer）: " + key);
    }

    private Integer optionalInt(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null) return null;
        if (v instanceof Number n) return n.intValue();
        throw new AgentTools.ToolException(AgentTools.ToolException.INVALID_PARAMS, "参数类型错误（应为 integer）: " + key);
    }
}
