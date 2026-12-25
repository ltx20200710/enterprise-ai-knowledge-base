package com.ltx.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ltx.rag.core.AgentTools;
import com.ltx.rag.core.ToolRegistry;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * 限流与工具注册表测试：以极小阈值（问答 2/分钟、MCP 3/分钟）验证超限行为；
 * 工具注册表验证 @Tool 规格生成、参数长度上限、写操作工具只引导不执行。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ragrate;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "rag.rate.chat-per-minute=2",
        "rag.rate.mcp-per-minute=3"
})
class RateLimitTest {
    @Autowired MockMvc mvc;
    @Autowired ToolRegistry registry;
    @Autowired RagRepository repo;
    private final ObjectMapper mapper = new ObjectMapper();

    private String login(String username, String password) throws Exception {
        MvcResult r = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("username", username, "password", password)))).andReturn();
        return mapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("data").get("token").asText();
    }

    @Test
    void chatRateLimitReturns429() throws Exception {
        String token = login("zhangsan", "user123");
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/api/chat/ask").header("Authorization", "Bearer " + token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(Map.of("question", "产品手册讲了什么" + i))))
                    .andExpect(result -> assertEquals(200, result.getResponse().getStatus()));
        }
        mvc.perform(post("/api/chat/ask").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("question", "再问一个问题"))))
                .andExpect(result -> assertEquals(429, result.getResponse().getStatus()));
    }

    @Test
    void mcpRateLimitReturnsError() throws Exception {
        String token = login("lisi", "user123");
        MvcResult keyResult = mvc.perform(post("/api/mcp/keys").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("name", "限流测试")))).andReturn();
        String key = mapper.readTree(keyResult.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("data").get("apiKey").asText();
        JsonNode last = null;
        for (int i = 0; i < 4; i++) {
            MvcResult r = mvc.perform(post("/mcp").header("X-Api-Key", key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(Map.of(
                                    "jsonrpc", "2.0", "id", i, "method", "tools/call",
                                    "params", Map.of("name", "get_department_directory", "arguments", Map.of())))))
                    .andReturn();
            last = mapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        }
        assertNotNull(last);
        assertTrue(last.has("error"), last.toString());
        assertTrue(last.get("error").get("message").asText().contains("上限"));
    }

    @Test
    void toolRegistryDefinitionsFromAnnotations() {
        var defs = registry.definitions();
        assertEquals(4, defs.size());
        assertTrue(defs.stream().anyMatch(d -> d.name().equals("search_documents")
                && d.inputSchema().toString().contains("query")));
        assertEquals(3, registry.mcpDefinitions().size());
    }

    @Test
    void toolQueryTooLongRejected() {
        User user = repo.findUserByUsername("zhangsan");
        var ex = assertThrows(AgentTools.ToolException.class,
                () -> registry.execute(user, "search_documents",
                        Map.of("query", "年".repeat(1001))));
        assertEquals(AgentTools.ToolException.INVALID_PARAMS, ex.kind());
    }

    @Test
    void mcpAllMethodsRateLimited() throws Exception {
        // 所有 JSON-RPC 方法统一限流（按 userId）：initialize 也计数
        String token = login("wangwu", "user123");
        MvcResult keyResult = mvc.perform(post("/api/mcp/keys").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("name", "全方法限流")))).andReturn();
        String key = mapper.readTree(keyResult.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("data").get("apiKey").asText();
        JsonNode last = null;
        for (int i = 0; i < 4; i++) {
            MvcResult r = mvc.perform(post("/mcp").header("X-Api-Key", key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(Map.of(
                                    "jsonrpc", "2.0", "id", i, "method", "initialize"))))
                    .andReturn();
            last = mapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
        }
        assertNotNull(last);
        assertTrue(last.has("error"), last.toString());
        assertTrue(last.get("error").get("message").asText().contains("上限"));
    }

    @Test
    void writeToolOnlyGuidesNotExecutes() {
        User user = repo.findUserByUsername("hr_admin");
        Object result = registry.execute(user, "request_document_upload",
                Map.of("kbName", "人力资源知识库", "fileName", "新制度.md"));
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) result;
        assertEquals(false, m.get("executed"));
        assertEquals(true, m.get("requiresConfirmation"));
        assertTrue(m.get("guidance").toString().contains("二次确认"));
    }

    @Test
    void toolInvalidParamsRejected() {
        User user = repo.findUserByUsername("zhangsan");
        var ex = assertThrows(AgentTools.ToolException.class,
                () -> registry.execute(user, "search_documents", Map.of()));
        assertEquals(AgentTools.ToolException.INVALID_PARAMS, ex.kind());
        assertThrows(AgentTools.ToolException.class,
                () -> registry.execute(user, "get_document_chunk", Map.of("chunkId", "not-a-number")));
    }

    @Test
    void rateLimiterConcurrentNoBypass() throws Exception {
        com.ltx.rag.service.RateLimiter limiter = new com.ltx.rag.service.RateLimiter();
        int threads = 40;
        int limit = 10;
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threads);
        java.util.concurrent.atomic.AtomicInteger allowed = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        if (limiter.tryAcquire("concurrent:user", limit, 60_000)) allowed.incrementAndGet();
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            done.await();
            assertEquals(limit, allowed.get(), "并发下滑动窗口限流不得超过配额");
        } finally {
            pool.shutdownNow();
        }
    }
}
