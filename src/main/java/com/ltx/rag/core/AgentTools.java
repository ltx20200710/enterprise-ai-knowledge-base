package com.ltx.rag.core;

import com.ltx.rag.domain.Models.Chunk;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 工具定义层（LangChain4j @Tool 注解）：同一套工具同时服务于
 * ① 配置大模型时的 AiServices 工具调用；② MCP 服务端 tools/list 与 tools/call（经 ToolRegistry 管理）。
 * 每个实例绑定当前用户，工具内部执行部门权限过滤，越权数据不可见。
 * 写操作工具 request_document_upload 只返回引导与二次确认提示，绝不直接执行。
 */
public class AgentTools {
    private final User user;
    private final HybridRetriever retriever;
    private final RagRepository repo;

    public AgentTools(User user, HybridRetriever retriever, RagRepository repo) {
        this.user = user;
        this.retriever = retriever;
        this.repo = repo;
    }

    @Tool(name = "search_documents", description = "在当前用户有权访问的企业知识库中检索文档片段，返回标题、章节、片段内容与相关度分数")
    public List<Map<String, Object>> searchDocuments(
            @P(name = "query", description = "检索关键词或问题") String query,
            @P(name = "topK", description = "返回条数，默认 5，最大 10", required = false) Integer topK) {
        if (query == null || query.isBlank()) {
            throw new ToolException(ToolException.INVALID_PARAMS, "query 不能为空");
        }
        if (query.length() > 1000) {
            throw new ToolException(ToolException.INVALID_PARAMS, "query 过长（上限 1000 字）");
        }
        int k = topK == null ? 5 : Math.max(1, Math.min(10, topK));
        return retriever.search(user, query, null, k).stream().map(h -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("docId", h.chunk().documentId());
            m.put("docTitle", h.docTitle());
            m.put("section", h.chunk().section());
            m.put("chunkId", h.chunk().id());
            m.put("content", h.chunk().content());
            m.put("score", h.score());
            return m;
        }).toList();
    }

    @Tool(name = "get_department_directory", description = "查询公司部门目录：部门名称、编码、成员数与文档数")
    public List<Map<String, Object>> getDepartmentDirectory() {
        Map<Long, long[]> counts = repo.departmentCounts(); // 聚合 SQL 一次查完，消 N+1
        return repo.listDepartments().stream().map(d -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", d.id());
            m.put("name", d.name());
            m.put("code", d.code());
            m.put("description", d.description());
            long[] c = counts.getOrDefault(d.id(), new long[]{0, 0});
            m.put("memberCount", c[0]);
            m.put("docCount", c[1]);
            return m;
        }).toList();
    }

    @Tool(name = "get_document_chunk", description = "按 chunkId 获取单个文档分块的完整内容（需对所属知识库有访问权限）")
    public Map<String, Object> getDocumentChunk(
            @P(name = "chunkId", description = "分块 ID") Long chunkId) {
        Chunk c = chunkId == null ? null : repo.findChunk(chunkId);
        // 不存在与无权对外统一错误，不泄露越权分块的存在性（kind 仅供内部审计区分）
        if (c == null) throw new ToolException(ToolException.NOT_FOUND, "资源不存在或无权访问");
        if (!retriever.canAccessKb(user, c.kbId())) {
            throw new ToolException(ToolException.DENIED, "资源不存在或无权访问");
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("chunkId", c.id());
        m.put("docId", c.documentId());
        m.put("docTitle", retriever.docTitle(c.documentId()));
        m.put("section", c.section());
        m.put("content", c.content());
        m.put("tokenCount", c.tokenCount());
        return m;
    }

    @Tool(name = "request_document_upload", description = "申请向知识库上传文档（写操作）：仅返回操作引导与二次确认提示，不直接执行上传")
    public Map<String, Object> requestDocumentUpload(
            @P(name = "kbName", description = "目标知识库名称") String kbName,
            @P(name = "fileName", description = "拟上传文件名") String fileName) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("executed", false);
        m.put("requiresConfirmation", true);
        m.put("guidance", "上传属于写操作，Agent 不会直接执行。请由本部门管理员在「知识库管理」页面选择知识库《"
                + kbName + "》后上传文件 " + fileName + "（支持 pdf/docx/md/txt，≤20MB），"
                + "并在页面二次确认后提交；提交后系统将异步解析、切分与向量化。");
        return m;
    }

    /** 工具执行异常：kind 区分越权拒绝（审计 DENIED）与普通错误。 */
    public static class ToolException extends RuntimeException {
        public static final String DENIED = "DENIED";
        public static final String NOT_FOUND = "NOT_FOUND";
        public static final String INVALID_PARAMS = "INVALID_PARAMS";
        private final String kind;
        public ToolException(String kind, String message) { super(message); this.kind = kind; }
        public String kind() { return kind; }
    }
}
