package com.ltx.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ltx.rag.core.HybridRetriever;
import com.ltx.rag.domain.Models.EvalCase;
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
 * 评估集（47 条）指标与冷却测试：命中率/Top1/MRR/拒答 P/R 新指标齐全，
 * 改写类（同义/口语/错别字/中文数字/繁体）大部分命中，近域拒答不误答；
 * 连续第二次运行触发冷却 429。同时打印每条用例最高分，供拒答阈值标定复核。
 */
@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:rageval;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
})
class EvalMetricsTest {
    @Autowired MockMvc mvc;
    @Autowired RagRepository repo;
    @Autowired HybridRetriever retriever;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void evalMetricsAndCooldown() throws Exception {
        // 阈值标定数据：逐条打印最高融合分与期望（应答/应拒答）
        for (EvalCase c : repo.listEvalCases()) {
            User actor = actorFor(c.departmentCode());
            var hits = retriever.search(actor, c.question(), null, 8);
            double top = hits.isEmpty() ? 0 : hits.get(0).score();
            String topDoc = hits.isEmpty() ? "-" : hits.get(0).docTitle();
            System.out.printf("[eval-score] refuse=%s top=%.4f topDoc=%s expected=%s q=%s%n",
                    c.shouldRefuse(), top, topDoc, c.expectedDocTitle(), c.question());
        }

        String admin = login();
        MvcResult run = mvc.perform(post("/api/eval/run")
                        .header("Authorization", "Bearer " + admin))
                .andExpect(result -> assertEquals(200, result.getResponse().getStatus())).andReturn();
        JsonNode d = mapper.readTree(run.getResponse().getContentAsString(StandardCharsets.UTF_8)).get("data");
        System.out.printf("[eval-metrics] total=%d hitRate=%s top1=%s mrr=%s citationAcc=%s refusalP=%s refusalR=%s%n",
                d.get("total").asInt(), d.get("hitRate"), d.get("top1Accuracy"), d.get("mrr"),
                d.get("citationAccuracy"), d.get("refusalPrecision"), d.get("refusalRecall"));
        for (JsonNode r : d.get("results")) {
            boolean ok = r.get("shouldRefuse").asBoolean() ? r.get("refused").asBoolean()
                    : r.get("hit").asBoolean() && r.get("citationOk").asBoolean();
            if (!ok) {
                System.out.printf("[eval-fail] q=%s expected=%s topDoc=%s refused=%s citationOk=%s%n",
                        r.get("question").asText(), r.get("expectedDocTitle"),
                        r.get("topDocTitle"), r.get("refused"), r.get("citationOk"));
            }
        }
        assertEquals(47, d.get("total").asInt());
        assertTrue(d.get("hitRate").asDouble() >= 0.85, "hitRate=" + d.get("hitRate"));
        assertTrue(d.get("top1Accuracy").asDouble() >= 0.75, "top1=" + d.get("top1Accuracy"));
        assertTrue(d.get("mrr").asDouble() >= 0.80, "mrr=" + d.get("mrr"));
        assertTrue(d.get("refusalRecall").asDouble() >= 0.80, "refusalRecall=" + d.get("refusalRecall"));
        assertTrue(d.get("refusalPrecision").asDouble() >= 0.80,
                "refusalPrecision=" + d.get("refusalPrecision"));
        // 冷却：60 秒内第二次运行拒绝
        mvc.perform(post("/api/eval/run").header("Authorization", "Bearer " + admin))
                .andExpect(result -> assertEquals(429, result.getResponse().getStatus()));
    }

    private String login() throws Exception {
        MvcResult r = mvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsString(Map.of("username", "admin", "password", "admin123"))))
                .andReturn();
        return mapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .get("data").get("token").asText();
    }

    private User actorFor(String deptCode) {
        var dept = repo.findDepartmentByCode(deptCode);
        User u = repo.findFirstUserByDeptAndRole(dept.id(), "EMPLOYEE");
        if (u == null) u = repo.findFirstUserByDeptAndRole(dept.id(), "DEPT_ADMIN");
        return u;
    }
}
