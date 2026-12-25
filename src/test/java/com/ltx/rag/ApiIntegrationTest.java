package com.ltx.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 接口集成测试：认证、权限隔离、问答引用/拒答/缓存、上传流水线、MCP、评估、看板。
 * 使用独立 H2 库名，避免与其它测试上下文串数据。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ragapi;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
})
class ApiIntegrationTest {
    @Autowired MockMvc mvc;
    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode json(MvcResult r) throws Exception {
        return mapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String login(String username, String password) throws Exception {
        MvcResult r = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("username", username, "password", password))))
                .andExpect(status().isOk()).andReturn();
        JsonNode body = json(r);
        assertEquals(0, body.get("code").asInt());
        return body.get("data").get("token").asText();
    }

    private JsonNode ask(String token, String question) throws Exception {
        MvcResult r = mvc.perform(post("/api/chat/ask").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("question", question))))
                .andExpect(status().isOk()).andReturn();
        return json(r).get("data");
    }

    @Test
    void healthUp() throws Exception {
        mvc.perform(get("/api/health")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("UP"));
    }

    @Test
    void loginSuccessAndUnifiedFailure() throws Exception {
        String token = login("admin", "admin123");
        assertFalse(token.isBlank());
        // 密码错误与用户不存在统一文案（防账号枚举）
        for (String[] cred : new String[][]{{"admin", "wrong"}, {"nosuchuser", "whatever"}}) {
            MvcResult r = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(Map.of("username", cred[0], "password", cred[1]))))
                    .andExpect(status().isUnauthorized()).andReturn();
            assertEquals("用户名或密码错误", json(r).get("message").asText());
        }
    }

    @Test
    void registerAndMe() throws Exception {
        // 开放注册不自选部门：即使请求带 departmentId 也被忽略，新用户仅公开库可见
        MvcResult depts = mvc.perform(get("/api/departments")
                .header("Authorization", "Bearer " + login("admin", "admin123"))).andReturn();
        long deptId = json(depts).get("data").get(0).get("id").asLong();
        String username = "newuser" + System.nanoTime() % 100000;
        MvcResult r = mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "username", username, "password", "secret123",
                                "displayName", "新员工", "departmentId", deptId))))
                .andExpect(status().isOk()).andReturn();
        String token = json(r).get("data").get("token").asText();
        long userId = json(r).get("data").get("user").get("id").asLong();
        assertTrue(json(r).get("data").get("user").get("departmentId").isNull(),
                "注册新用户 departmentId 必须为 null");
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.username").value(username))
                .andExpect(jsonPath("$.data.role").value("EMPLOYEE"))
                .andExpect(jsonPath("$.data.departmentId").value(org.hamcrest.Matchers.nullValue()));
        // 仅公开库可见
        MvcResult kbs = mvc.perform(get("/api/knowledge-bases")
                .header("Authorization", "Bearer " + token)).andReturn();
        JsonNode kbData = json(kbs).get("data");
        assertEquals(1, kbData.size());
        assertEquals("PUBLIC", kbData.get(0).get("visibility").asText());
        // 管理员分配部门后，重新登录可见部门库
        mvc.perform(put("/api/admin/users/" + userId)
                        .header("Authorization", "Bearer " + login("admin", "admin123"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("departmentId", deptId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.departmentId").value((int) deptId));
        String token2 = login(username, "secret123");
        MvcResult kbs2 = mvc.perform(get("/api/knowledge-bases")
                .header("Authorization", "Bearer " + token2)).andReturn();
        assertEquals(2, json(kbs2).get("data").size());
    }

    @Test
    void unauthenticatedRejected() throws Exception {
        // 部门列表为注册页公开接口；其余接口未登录拒绝
        mvc.perform(get("/api/departments")).andExpect(status().isOk());
        mvc.perform(get("/api/knowledge-bases")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/chat/sessions").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void logoutRevokesToken() throws Exception {
        String token = login("wangwu", "user123");
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        mvc.perform(post("/api/auth/logout").header("Authorization", "Bearer " + token)).andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void changePasswordInvalidatesOldToken() throws Exception {
        // 使用独立临时账号测试改密策略，不影响其它用例依赖的种子账号密码
        String uname = "pwchg" + System.nanoTime() % 1_000_000;
        MvcResult reg = mvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "username", uname, "password", "initpass123", "displayName", "改密测试"))))
                .andExpect(status().isOk()).andReturn();
        String token = json(reg).get("data").get("token").asText();
        // 短于 8 位或与原密码相同须拒绝
        mvc.perform(post("/api/auth/change-password").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("oldPassword", "initpass123", "newPassword", "1234567"))))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/auth/change-password").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("oldPassword", "initpass123", "newPassword", "initpass123"))))
                .andExpect(status().isBadRequest());
        MvcResult r = mvc.perform(post("/api/auth/change-password").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("oldPassword", "initpass123", "newPassword", "newpass456"))))
                .andExpect(status().isOk()).andReturn();
        String newToken = json(r).get("data").get("token").asText();
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + newToken)).andExpect(status().isOk());
    }

    @Test
    void departmentsHaveCounts() throws Exception {
        // 公开部门接口不泄露成员数/文档数
        MvcResult r = mvc.perform(get("/api/departments")).andReturn();
        JsonNode data = json(r).get("data");
        assertEquals(4, data.size());
        assertFalse(data.get(0).has("memberCount"), "公开接口不应返回 memberCount");
        assertFalse(data.get(0).has("docCount"), "公开接口不应返回 docCount");
    }

    @Test
    void knowledgeBasesFilteredByPermission() throws Exception {
        // 产品部员工只看到产品库 + 公开库
        MvcResult r = mvc.perform(get("/api/knowledge-bases")
                .header("Authorization", "Bearer " + login("zhangsan", "user123"))).andReturn();
        JsonNode data = json(r).get("data");
        assertEquals(2, data.size());
        for (JsonNode kb : data) {
            assertTrue(kb.get("visibility").asText().equals("PUBLIC")
                    || "产品部".equals(kb.get("departmentName").asText()));
        }
        // 系统管理员看到全部 5 个
        MvcResult r2 = mvc.perform(get("/api/knowledge-bases")
                .header("Authorization", "Bearer " + login("admin", "admin123"))).andReturn();
        assertEquals(5, json(r2).get("data").size());
    }

    @Test
    void askReturnsCitationsWithMarkers() throws Exception {
        JsonNode data = ask(login("hr_admin", "admin123"), "年假有多少天？入职满5年呢？");
        assertFalse(data.get("refused").asBoolean());
        assertTrue(data.get("answer").asText().contains("[1]"));
        assertTrue(data.get("answer").asText().contains("10 天"));
        JsonNode citations = data.get("citations");
        assertTrue(citations.size() >= 1);
        assertEquals("考勤与年假制度", citations.get(0).get("docTitle").asText());
        assertTrue(citations.get(0).has("section") && citations.get(0).has("snippet")
                && citations.get(0).has("score") && citations.get(0).has("chunkId"));
        assertTrue(data.get("tokenUsage").get("totalTokens").asInt() > 0);
        assertTrue(data.get("sessionId").asLong() > 0);
    }

    @Test
    void permissionIsolationSalaryDoc() throws Exception {
        // IT 员工检索不到财务薪酬文档（引用中绝不出现）
        JsonNode itData = ask(login("wangwu", "user123"), "公司薪酬结构是怎样的？年终奖什么时候发？");
        for (JsonNode c : itData.get("citations")) {
            assertNotEquals("薪酬保密制度", c.get("docTitle").asText());
        }
        assertFalse(itData.get("answer").asText().contains("薪酬保密制度"));
        // 财务员工可命中
        JsonNode finData = ask(login("lisi", "user123"), "公司薪酬结构是怎样的？年终奖什么时候发？");
        assertFalse(finData.get("refused").asBoolean());
        assertEquals("薪酬保密制度", finData.get("citations").get(0).get("docTitle").asText());
    }

    @Test
    void refusalOnIrrelevantQuestion() throws Exception {
        JsonNode data = ask(login("zhangsan", "user123"), "明天上海天气怎么样？会下雨吗？");
        assertTrue(data.get("refused").asBoolean());
        assertEquals(0, data.get("citations").size());
    }

    @Test
    void secondIdenticalAskHitsCache() throws Exception {
        String token = login("wangwu", "user123");
        String q = "VPN网关地址和端口分别是什么？";
        JsonNode first = ask(token, q);
        JsonNode second = ask(token, q);
        assertFalse(first.get("cached").asBoolean());
        assertTrue(second.get("cached").asBoolean());
        assertEquals(first.get("answer").asText(), second.get("answer").asText());
    }

    @Test
    void sessionsMessagesAndDelete() throws Exception {
        String token = login("zhangsan", "user123");
        JsonNode data = ask(token, "产品发布灰度比例是多少？");
        long sessionId = data.get("sessionId").asLong();
        MvcResult sessions = mvc.perform(get("/api/chat/sessions")
                .header("Authorization", "Bearer " + token)).andReturn();
        boolean found = false;
        for (JsonNode s : json(sessions).get("data")) if (s.get("id").asLong() == sessionId) found = true;
        assertTrue(found);
        MvcResult messages = mvc.perform(get("/api/chat/sessions/" + sessionId + "/messages")
                .header("Authorization", "Bearer " + token)).andReturn();
        JsonNode msgs = json(messages).get("data");
        assertEquals(2, msgs.size());
        assertEquals("user", msgs.get(0).get("role").asText());
        assertEquals("assistant", msgs.get(1).get("role").asText());
        mvc.perform(delete("/api/chat/sessions/" + sessionId).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mvc.perform(get("/api/chat/sessions/" + sessionId + "/messages")
                .header("Authorization", "Bearer " + token)).andExpect(status().isNotFound());
    }

    @Test
    void uploadPipelineAndSearchable() throws Exception {
        String hrToken = login("hr_admin", "admin123");
        MvcResult kbs = mvc.perform(get("/api/knowledge-bases")
                .header("Authorization", "Bearer " + hrToken)).andReturn();
        long hrKb = -1;
        for (JsonNode kb : json(kbs).get("data")) {
            if (kb.hasNonNull("departmentName") && "人力资源部".equals(kb.get("departmentName").asText())) {
                hrKb = kb.get("id").asLong();
            }
        }
        assertTrue(hrKb > 0);
        String content = "# 弹性福利说明\n## 福利积分\n公司每年为每位员工发放弹性福利积分三千分，可用于兑换体检套餐、健身卡与图书。积分当年有效，次年一月底清零。";
        MockMultipartFile file = new MockMultipartFile("file", "弹性福利说明.md", "text/markdown",
                content.getBytes(StandardCharsets.UTF_8));
        MvcResult up = mvc.perform(multipart("/api/documents/upload").file(file)
                        .param("kbId", String.valueOf(hrKb))
                        .header("Authorization", "Bearer " + hrToken))
                .andExpect(status().isOk()).andReturn();
        long docId = json(up).get("data").get("id").asLong();
        // 轮询异步流水线直到 DONE
        String status = "";
        for (int i = 0; i < 50 && !"DONE".equals(status); i++) {
            Thread.sleep(200);
            MvcResult docs = mvc.perform(get("/api/documents?kbId=" + hrKb)
                    .header("Authorization", "Bearer " + hrToken)).andReturn();
            for (JsonNode d : json(docs).get("data")) {
                if (d.get("id").asLong() == docId) status = d.get("status").asText();
            }
        }
        assertEquals("DONE", status);
        MvcResult chunks = mvc.perform(get("/api/documents/" + docId + "/chunks")
                .header("Authorization", "Bearer " + hrToken)).andReturn();
        assertTrue(json(chunks).get("data").size() >= 1);
        JsonNode data = ask(hrToken, "弹性福利积分每年发多少？");
        assertFalse(data.get("refused").asBoolean());
        assertEquals("弹性福利说明", data.get("citations").get(0).get("docTitle").asText());
        // 清理：删除文档
        mvc.perform(delete("/api/documents/" + docId).header("Authorization", "Bearer " + hrToken))
                .andExpect(status().isOk());
    }

    @Test
    void uploadForbiddenForEmployeeAndBadType() throws Exception {
        String empToken = login("zhangsan", "user123");
        MvcResult kbs = mvc.perform(get("/api/knowledge-bases")
                .header("Authorization", "Bearer " + empToken)).andReturn();
        long kbId = json(kbs).get("data").get(0).get("id").asLong();
        MockMultipartFile file = new MockMultipartFile("file", "a.md", "text/markdown",
                "# 标题\n内容".getBytes(StandardCharsets.UTF_8));
        // 上传无管理权与不存在统一 404，不泄露知识库存在性
        mvc.perform(multipart("/api/documents/upload").file(file)
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + empToken))
                .andExpect(status().isNotFound());
        String adminToken = login("admin", "admin123");
        MockMultipartFile exe = new MockMultipartFile("file", "evil.exe", "application/octet-stream",
                new byte[]{1, 2, 3});
        mvc.perform(multipart("/api/documents/upload").file(exe)
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isBadRequest());
    }

    @Test
    void documentsListPermissionFiltered() throws Exception {
        MvcResult r = mvc.perform(get("/api/documents")
                .header("Authorization", "Bearer " + login("wangwu", "user123"))).andReturn();
        for (JsonNode d : json(r).get("data")) {
            assertNotEquals("薪酬保密制度", d.get("title").asText());
            assertNotEquals("财务知识库", d.get("kbName").asText());
        }
    }

    @Test
    void dashboardAdminOnlyAndConsistent() throws Exception {
        mvc.perform(get("/api/admin/dashboard")
                .header("Authorization", "Bearer " + login("zhangsan", "user123")))
                .andExpect(status().isForbidden());
        MvcResult r = mvc.perform(get("/api/admin/dashboard")
                .header("Authorization", "Bearer " + login("admin", "admin123"))).andReturn();
        JsonNode d = json(r).get("data");
        assertTrue(d.get("questionCount").asInt() >= 30);
        assertTrue(d.get("docCount").asInt() >= 15);
        assertTrue(d.get("chunkCount").asInt() > 0);
        assertEquals(5, d.get("kbCount").asInt());
        assertTrue(d.get("totalTokens").asLong() > 0);
        assertEquals(14, d.get("questionsByDay").size());
        assertTrue(d.get("hitRate").asDouble() > 0.5);
    }

    @Test
    void adminUsersManage() throws Exception {
        String adminToken = login("admin", "admin123");
        MvcResult r = mvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk()).andReturn();
        assertTrue(json(r).get("data").size() >= 7);
        mvc.perform(get("/api/admin/users").header("Authorization", "Bearer " + login("hr_admin", "admin123")))
                .andExpect(status().isForbidden());
    }

    @Test
    void evalCasesAndRun() throws Exception {
        MvcResult cases = mvc.perform(get("/api/eval/cases")
                .header("Authorization", "Bearer " + login("admin", "admin123"))).andReturn();
        assertEquals(47, json(cases).get("data").size());
        MvcResult run = mvc.perform(post("/api/eval/run")
                .header("Authorization", "Bearer " + login("admin", "admin123")))
                .andExpect(status().isOk()).andReturn();
        JsonNode d = json(run).get("data");
        assertEquals(47, d.get("total").asInt());
        assertEquals(47, d.get("results").size());
        assertTrue(d.has("top1Accuracy") && d.has("mrr")
                && d.has("refusalPrecision") && d.has("refusalRecall"), d.toString());
        assertTrue(d.get("hitRate").asDouble() >= 0.8, "hitRate=" + d.get("hitRate"));
        assertTrue(d.get("refusalAccuracy").asDouble() >= 0.8, "refusalAccuracy=" + d.get("refusalAccuracy"));
        MvcResult runs = mvc.perform(get("/api/eval/runs")
                .header("Authorization", "Bearer " + login("admin", "admin123"))).andReturn();
        assertTrue(json(runs).get("data").size() >= 1);
    }

    @Test
    void usageMe() throws Exception {
        String token = login("lisi", "user123");
        ask(token, "报销发票有什么要求？");
        MvcResult r = mvc.perform(get("/api/usage/me").header("Authorization", "Bearer " + token)).andReturn();
        JsonNode d = json(r).get("data");
        assertTrue(d.get("totalTokens").asLong() > 0);
        assertTrue(d.get("questionCount").asInt() > 0);
        assertTrue(d.get("quota").asLong() > 0);
    }

    // ---------- MCP ----------
    private String createApiKey(String token) throws Exception {
        MvcResult r = mvc.perform(post("/api/mcp/keys").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("name", "测试密钥"))))
                .andExpect(status().isOk()).andReturn();
        return json(r).get("data").get("apiKey").asText();
    }

    private JsonNode rpc(String apiKey, String method, Map<String, Object> params) throws Exception {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("jsonrpc", "2.0");
        payload.put("id", 1);
        payload.put("method", method);
        if (params != null) payload.put("params", params);
        var req = post("/mcp").contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(payload));
        if (apiKey != null) req.header("X-Api-Key", apiKey);
        MvcResult r = mvc.perform(req).andReturn();
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return body.isBlank() ? null : mapper.readTree(body);
    }

    @Test
    void mcpInitializeAndToolsList() throws Exception {
        String key = createApiKey(login("lisi", "user123"));
        JsonNode init = rpc(key, "initialize", Map.of("protocolVersion", "2025-03-26"));
        assertEquals("2025-03-26", init.get("result").get("protocolVersion").asText());
        assertTrue(init.get("result").has("capabilities"));
        assertTrue(init.get("result").get("capabilities").has("tools"));
        assertEquals("enterprise-rag", init.get("result").get("serverInfo").get("name").asText());
        JsonNode list = rpc(key, "tools/list", null);
        assertEquals(3, list.get("result").get("tools").size());
        assertTrue(list.get("result").get("tools").get(0).has("inputSchema"));
    }

    @Test
    void mcpToolsCallSearchAndDirectory() throws Exception {
        String key = createApiKey(login("lisi", "user123"));
        JsonNode call = rpc(key, "tools/call", Map.of(
                "name", "search_documents", "arguments", Map.of("query", "出差住宿标准", "topK", 3)));
        JsonNode hits = call.get("result").get("structuredContent");
        assertTrue(hits.size() >= 1);
        assertEquals("报销制度", hits.get(0).get("docTitle").asText());
        JsonNode dir = rpc(key, "tools/call", Map.of("name", "get_department_directory", "arguments", Map.of()));
        assertEquals(4, dir.get("result").get("structuredContent").size());
    }

    @Test
    void mcpDeniedCrossDepartmentChunk() throws Exception {
        String finKey = createApiKey(login("lisi", "user123"));
        JsonNode call = rpc(finKey, "tools/call", Map.of(
                "name", "search_documents", "arguments", Map.of("query", "薪酬结构 年终奖", "topK", 1)));
        long chunkId = call.get("result").get("structuredContent").get(0).get("chunkId").asLong();
        String itKey = createApiKey(login("wangwu", "user123"));
        JsonNode denied = rpc(itKey, "tools/call", Map.of(
                "name", "get_document_chunk", "arguments", Map.of("chunkId", chunkId)));
        assertTrue(denied.has("error"), denied.toString());
        // 审计中应有 DENIED 记录
        MvcResult audit = mvc.perform(get("/api/mcp/audit?limit=50")
                .header("Authorization", "Bearer " + login("admin", "admin123"))).andReturn();
        boolean hasDenied = false;
        for (JsonNode a : json(audit).get("data")) {
            if ("DENIED".equals(a.get("status").asText())) hasDenied = true;
        }
        assertTrue(hasDenied);
    }

    @Test
    void mcpInvalidParamsAndUnknownMethod() throws Exception {
        String key = createApiKey(login("zhangsan", "user123"));
        JsonNode invalid = rpc(key, "tools/call", Map.of("name", "search_documents", "arguments", Map.of()));
        assertEquals(-32602, invalid.get("error").get("code").asInt());
        JsonNode unknown = rpc(key, "resources/list", null);
        assertEquals(-32601, unknown.get("error").get("code").asInt());
        JsonNode unknownTool = rpc(key, "tools/call", Map.of("name", "drop_table", "arguments", Map.of()));
        assertEquals(-32602, unknownTool.get("error").get("code").asInt());
    }

    @Test
    void mcpUnauthorizedWithoutKey() throws Exception {
        Map<String, Object> payload = Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list");
        mvc.perform(post("/mcp").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(payload)))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/mcp").header("X-Api-Key", "rag_invalid_key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(payload)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void mcpKeyMaskedInList() throws Exception {
        String token = login("zhangsan", "user123");
        String key = createApiKey(token);
        MvcResult r = mvc.perform(get("/api/mcp/keys").header("Authorization", "Bearer " + token)).andReturn();
        String body = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertFalse(body.contains(key), "列表不应返回明文 Key");
        assertTrue(body.contains("****"));
    }

    @Test
    void mcpToolsEndpoint() throws Exception {
        MvcResult r = mvc.perform(get("/api/mcp/tools")
                .header("Authorization", "Bearer " + login("admin", "admin123"))).andReturn();
        JsonNode data = json(r).get("data");
        assertEquals(3, data.size());
        assertTrue(data.get(0).has("permission") && data.get(0).has("callCount")
                && data.get(0).has("inputSchema"));
    }

    @Test
    void feedbackLifecycleAndPromoteToEval() throws Exception {
        String zhang = login("zhangsan", "user123");
        String wang = login("wangwu", "user123");
        String admin = login("admin", "admin123");

        // 张三发起问答获得 assistant messageId
        MvcResult askRes = mvc.perform(post("/api/chat/ask").header("Authorization", "Bearer " + zhang)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("question", "产品发布灰度比例是多少？"))))
                .andExpect(status().isOk()).andReturn();
        long msgId = json(askRes).get("data").get("messageId").asLong();
        assertTrue(msgId > 0);

        // 王五越权给张三的消息提交反馈 -> 404
        mvc.perform(post("/api/chat/messages/" + msgId + "/feedback").header("Authorization", "Bearer " + wang)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("rating", "DOWN", "comment", "越权"))))
                .andExpect(status().isNotFound());

        // 张三提交点踩与纠错意见
        MvcResult fbRes = mvc.perform(post("/api/chat/messages/" + msgId + "/feedback")
                        .header("Authorization", "Bearer " + zhang)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("rating", "DOWN", "comment", "希望补充回滚阈值"))))
                .andExpect(status().isOk()).andReturn();
        long fbId = json(fbRes).get("data").get("id").asLong();

        // 非管理员查看反馈列表 -> 403
        mvc.perform(get("/api/admin/feedback").header("Authorization", "Bearer " + zhang))
                .andExpect(status().isForbidden());

        // 管理员查看反馈列表并一键晋升为 eval_cases
        MvcResult listRes = mvc.perform(get("/api/admin/feedback").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andReturn();
        assertTrue(json(listRes).get("data").get("downCount").asLong() >= 1);

        MvcResult promoteRes = mvc.perform(post("/api/admin/feedback/" + fbId + "/promote")
                        .header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "expectedDocTitle", "产品发布流程", "expectedKeywords", "5%,1%", "shouldRefuse", false))))
                .andExpect(status().isOk()).andReturn();
        assertEquals("PROMOTED", json(promoteRes).get("data").get("status").asText());
        assertTrue(json(promoteRes).get("data").get("evalCaseId").asLong() > 0);
    }

    @Test
    void ablationEvalCoversAllModesAndHoldout() throws Exception {
        String admin = login("admin", "admin123");
        MvcResult r = mvc.perform(get("/api/eval/ablation").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andReturn();
        JsonNode d = json(r).get("data");
        assertTrue(d.get("mainSetSize").asInt() >= 47);
        assertEquals(25, d.get("holdoutSetSize").asInt());
        assertEquals(4, d.get("mainSet").size());
        assertEquals(4, d.get("holdoutSet").size());
    }

    @Test
    void adminSystemEndpointRequiresSysAdminAndReportsModes() throws Exception {
        String user = login("zhangsan", "user123");
        mvc.perform(get("/api/admin/system").header("Authorization", "Bearer " + user))
                .andExpect(status().isForbidden());

        String admin = login("admin", "admin123");
        MvcResult r = mvc.perform(get("/api/admin/system").header("Authorization", "Bearer " + admin))
                .andExpect(status().isOk()).andReturn();
        JsonNode d = json(r).get("data");
        assertEquals("UP", d.get("status").asText());
        assertEquals("local-lru", d.get("answerCacheMode").asText());
        assertEquals("local-atomic", d.get("rateLimiterMode").asText());
        assertEquals("hash-384", d.get("embeddingMode").asText());
    }
}
