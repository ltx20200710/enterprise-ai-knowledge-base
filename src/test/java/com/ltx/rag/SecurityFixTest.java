package com.ltx.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ltx.rag.repo.RagRepository;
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
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

/**
 * 安全深挖修复回归测试：管理端权限收紧、登录锁定、注册校验、上传魔数、
 * MCP Key 上限/过期/改密吊销、配额拦截、同义词召回、近域拒答、缓存失效、安全响应头。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:ragsec;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
})
class SecurityFixTest {
    @Autowired MockMvc mvc;
    @Autowired RagRepository repo;
    private final ObjectMapper mapper = new ObjectMapper();

    private JsonNode json(MvcResult r) throws Exception {
        return mapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private String login(String username, String password) throws Exception {
        MvcResult r = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("username", username, "password", password))))
                .andExpect(result -> assertEquals(200, result.getResponse().getStatus())).andReturn();
        return json(r).get("data").get("token").asText();
    }

    private JsonNode register(String username) throws Exception {
        MvcResult r = mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "username", username, "password", "secret123", "displayName", "测试用户"))))
                .andExpect(result -> assertEquals(200, result.getResponse().getStatus())).andReturn();
        return json(r).get("data");
    }

    private JsonNode ask(String token, String question) throws Exception {
        MvcResult r = mvc.perform(post("/api/chat/ask").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("question", question))))
                .andReturn();
        return json(r);
    }

    private String createKey(String token, String name) throws Exception {
        MvcResult r = mvc.perform(post("/api/mcp/keys").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("name", name)))).andReturn();
        assertEquals(0, json(r).get("code").asInt(), json(r).toString());
        return json(r).get("data").get("apiKey").asText();
    }

    private int rpcStatus(String apiKey, String method) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jsonrpc", "2.0");
        payload.put("id", 1);
        payload.put("method", method);
        MvcResult r = mvc.perform(post("/mcp").header("X-Api-Key", apiKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(payload))).andReturn();
        return r.getResponse().getStatus();
    }

    @Test
    void adminEndpointsSysAdminOnly() throws Exception {
        String deptAdmin = login("hr_admin", "admin123");
        for (String path : new String[]{"/api/admin/dashboard", "/api/eval/cases", "/api/eval/runs",
                "/api/admin/audit-logs", "/api/mcp/audit"}) {
            mvc.perform(get(path).header("Authorization", "Bearer " + deptAdmin))
                    .andExpect(result -> assertEquals(403, result.getResponse().getStatus(), path));
        }
        mvc.perform(post("/api/eval/run").header("Authorization", "Bearer " + deptAdmin))
                .andExpect(result -> assertEquals(403, result.getResponse().getStatus()));
        String employee = login("zhangsan", "user123");
        mvc.perform(get("/api/eval/cases").header("Authorization", "Bearer " + employee))
                .andExpect(result -> assertEquals(403, result.getResponse().getStatus()));
    }

    @Test
    void loginFailureLockout() throws Exception {
        for (int i = 0; i < 5; i++) {
            mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsString(
                                    Map.of("username", "locktest99", "password", "wrongpass"))))
                    .andExpect(result -> assertEquals(401, result.getResponse().getStatus()));
        }
        mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(
                                Map.of("username", "locktest99", "password", "wrongpass"))))
                .andExpect(result -> assertEquals(429, result.getResponse().getStatus()));
    }

    @Test
    void registerValidation() throws Exception {
        // 密码 8~72 位
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "username", "shortpw1", "password", "1234567", "displayName", "甲"))))
                .andExpect(result -> assertEquals(400, result.getResponse().getStatus()));
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "username", "longpw1", "password", "a".repeat(73), "displayName", "甲"))))
                .andExpect(result -> assertEquals(400, result.getResponse().getStatus()));
        // 姓名超长 400 不 500
        mvc.perform(post("/api/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "username", "longname1", "password", "secret123",
                                "displayName", "名".repeat(65)))))
                .andExpect(result -> assertEquals(400, result.getResponse().getStatus()));
    }

    @Test
    void registerNoDepartmentIsolation() throws Exception {
        JsonNode data = register("isolation1");
        String token = data.get("token").asText();
        assertTrue(data.get("user").get("departmentId").isNull());
        // 部门文档不可见：薪酬问题不得引用财务文档
        JsonNode salary = ask(token, "公司薪酬结构是怎样的？年终奖什么时候发？").get("data");
        for (JsonNode c : salary.get("citations")) {
            assertNotEquals("薪酬保密制度", c.get("docTitle").asText());
        }
        // 公开库可答
        JsonNode meeting = ask(token, "会议纪要在会后多久内发出？").get("data");
        assertFalse(meeting.get("refused").asBoolean());
        assertEquals("会议与沟通规范", meeting.get("citations").get(0).get("docTitle").asText());
    }

    @Test
    void uploadMagicMismatchRejected() throws Exception {
        String admin = login("admin", "admin123");
        MvcResult kbs = mvc.perform(get("/api/knowledge-bases")
                .header("Authorization", "Bearer " + admin)).andReturn();
        long kbId = json(kbs).get("data").get(0).get("id").asLong();
        MockMultipartFile fakePdf = new MockMultipartFile("file", "制度.pdf", "application/pdf",
                "这不是真正的PDF文件内容".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/documents/upload").file(fakePdf)
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(result -> assertEquals(400, result.getResponse().getStatus()));
        MockMultipartFile fakeMd = new MockMultipartFile("file", "制度.md", "text/markdown",
                new byte[]{0x4d, 0x5a, 0x00, 0x01, 0x02});
        mvc.perform(multipart("/api/documents/upload").file(fakeMd)
                        .param("kbId", String.valueOf(kbId))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(result -> assertEquals(400, result.getResponse().getStatus()));
        // 标题超长 400
        MockMultipartFile ok = new MockMultipartFile("file", "说明.md", "text/markdown",
                "# 说明\n正文内容足够长。".getBytes(StandardCharsets.UTF_8));
        mvc.perform(multipart("/api/documents/upload").file(ok)
                        .param("kbId", String.valueOf(kbId))
                        .param("title", "题".repeat(256))
                        .header("Authorization", "Bearer " + admin))
                .andExpect(result -> assertEquals(400, result.getResponse().getStatus()));
    }

    @Test
    void mcpKeyCapNameAndExpiry() throws Exception {
        JsonNode data = register("keycapuser");
        String token = data.get("token").asText();
        long userId = data.get("user").get("id").asLong();
        for (int i = 0; i < 5; i++) createKey(token, "密钥" + i);
        MvcResult sixth = mvc.perform(post("/api/mcp/keys").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("name", "第六个")))).andReturn();
        assertEquals(409, sixth.getResponse().getStatus());
        // 名称超长 400
        mvc.perform(post("/api/mcp/keys").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("name", "名".repeat(65)))))
                .andExpect(result -> assertEquals(400, result.getResponse().getStatus()));
        // 列表含过期时间
        MvcResult keys = mvc.perform(get("/api/mcp/keys")
                .header("Authorization", "Bearer " + token)).andReturn();
        assertTrue(json(keys).get("data").get(0).hasNonNull("expiresAt"));
        // 过期 key 鉴权失败
        String expiredPlain = "rag_expired_test_key_0123456789";
        repo.insertApiKey(userId, "已过期", expiredPlain.substring(0, 12),
                sha256(expiredPlain), LocalDateTime.now().minusDays(1));
        assertEquals(401, rpcStatus(expiredPlain, "tools/list"));
    }

    @Test
    void changePasswordRevokesMcpKeys() throws Exception {
        JsonNode data = register("revokeuser");
        String token = data.get("token").asText();
        String key = createKey(token, "改密吊销测试");
        assertEquals(200, rpcStatus(key, "tools/list"));
        mvc.perform(post("/api/auth/change-password").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(
                                Map.of("oldPassword", "secret123", "newPassword", "newsecret456"))))
                .andExpect(result -> assertEquals(200, result.getResponse().getStatus()));
        assertEquals(401, rpcStatus(key, "tools/list"));
    }

    @Test
    void monthlyQuotaIntercept() throws Exception {
        JsonNode data = register("quotauser");
        String token = data.get("token").asText();
        long userId = data.get("user").get("id").asLong();
        repo.insertUsage(userId, null, 200000, 0, null); // 当月用量已达配额
        MvcResult r = mvc.perform(post("/api/chat/ask").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("question", "年假有多少天？"))))
                .andReturn();
        assertEquals(429, r.getResponse().getStatus());
        assertTrue(json(r).get("message").asText().contains("配额"), json(r).toString());
    }

    @Test
    void synonymRecall() throws Exception {
        JsonNode hotel = ask(login("lisi", "user123"), "出差住酒店，一线城市每晚最多报多少？").get("data");
        assertFalse(hotel.get("refused").asBoolean(), hotel.toString());
        assertEquals("报销制度", hotel.get("citations").get(0).get("docTitle").asText());
        JsonNode leave = ask(login("hr_admin", "admin123"), "我想休假，入职满五年能休几天？").get("data");
        assertFalse(leave.get("refused").asBoolean(), leave.toString());
        assertEquals("考勤与年假制度", leave.get("citations").get(0).get("docTitle").asText());
        assertTrue(leave.get("answer").asText().contains("10 天"));
        JsonNode resign = ask(login("wangwu", "user123"), "辞职后账号什么时候回收？").get("data");
        assertFalse(resign.get("refused").asBoolean(), resign.toString());
        assertEquals("账号与设备管理规范", resign.get("citations").get(0).get("docTitle").asText());
    }

    @Test
    void nearDomainRefusal() throws Exception {
        JsonNode option = ask(login("hr_admin", "admin123"),
                "公司有股票期权激励计划吗？期权怎么行权？").get("data");
        assertTrue(option.get("refused").asBoolean(), option.toString());
        JsonNode tax = ask(login("lisi", "user123"),
                "年终奖的个人所得税怎么扣？税率是多少？").get("data");
        assertTrue(tax.get("refused").asBoolean(), tax.toString());
    }

    @Test
    void cacheInvalidatedByIngestion() throws Exception {
        String hrToken = login("hr_admin", "admin123");
        String question = "弹性福利积分每年发多少？";
        JsonNode before = ask(hrToken, question).get("data");
        assertTrue(before.get("refused").asBoolean(), before.toString());
        // 上传含答案的文档，入库成功应清缓存
        MvcResult kbs = mvc.perform(get("/api/knowledge-bases")
                .header("Authorization", "Bearer " + hrToken)).andReturn();
        long hrKb = -1;
        for (JsonNode kb : json(kbs).get("data")) {
            if (kb.hasNonNull("departmentName") && "人力资源部".equals(kb.get("departmentName").asText())) {
                hrKb = kb.get("id").asLong();
            }
        }
        String content = "# 弹性福利说明\n## 福利积分\n公司每年为每位员工发放弹性福利积分三千分，可用于兑换体检套餐、健身卡与图书。积分当年有效，次年一月底清零。";
        MockMultipartFile file = new MockMultipartFile("file", "弹性福利说明.md", "text/markdown",
                content.getBytes(StandardCharsets.UTF_8));
        MvcResult up = mvc.perform(multipart("/api/documents/upload").file(file)
                        .param("kbId", String.valueOf(hrKb))
                        .header("Authorization", "Bearer " + hrToken)).andReturn();
        long docId = json(up).get("data").get("id").asLong();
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
        JsonNode after = ask(hrToken, question).get("data");
        assertFalse(after.get("cached").asBoolean(), "入库后缓存应失效");
        assertFalse(after.get("refused").asBoolean(), after.toString());
        assertEquals("弹性福利说明", after.get("citations").get(0).get("docTitle").asText());
        mvc.perform(delete("/api/documents/" + docId).header("Authorization", "Bearer " + hrToken));
    }

    @Test
    void securityHeadersPresent() throws Exception {
        MvcResult r = mvc.perform(get("/api/health")).andReturn();
        assertEquals("nosniff", r.getResponse().getHeader("X-Content-Type-Options"));
        assertEquals("DENY", r.getResponse().getHeader("X-Frame-Options"));
        String csp = r.getResponse().getHeader("Content-Security-Policy");
        assertNotNull(csp);
        assertTrue(csp.contains("default-src 'self'"), csp);
        assertNotNull(r.getResponse().getHeader("Referrer-Policy"));
    }

    @Test
    void kbNameTooLongRejected() throws Exception {
        String admin = login("admin", "admin123");
        mvc.perform(post("/api/knowledge-bases").header("Authorization", "Bearer " + admin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of(
                                "name", "库".repeat(129), "visibility", "PUBLIC"))))
                .andExpect(result -> assertEquals(400, result.getResponse().getStatus()));
    }

    @Test
    void auditDetailDesensitized() throws Exception {
        String token = login("lisi", "user123");
        String key = createKey(token, "审计脱敏测试");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("jsonrpc", "2.0");
        payload.put("id", 1);
        payload.put("method", "tools/call");
        payload.put("params", Map.of("name", "search_documents",
                "arguments", Map.of("query", "出差住宿标准是多少一线城市二线城市这段尾巴不该进审计", "topK", 3)));
        mvc.perform(post("/mcp").header("X-Api-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(payload)));
        MvcResult audit = mvc.perform(get("/api/mcp/audit?limit=20")
                .header("Authorization", "Bearer " + login("admin", "admin123"))).andReturn();
        boolean sawDesensitized = false;
        for (JsonNode a : json(audit).get("data")) {
            String detail = a.get("detail").isNull() ? "" : a.get("detail").asText();
            assertFalse(detail.contains("这段尾巴不该进审计"), detail);
            if (detail.contains("len=")) sawDesensitized = true;
        }
        assertTrue(sawDesensitized);
    }

    private static String sha256(String s) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
