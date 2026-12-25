package com.ltx.rag;

import com.ltx.rag.common.JwtUtil;
import com.ltx.rag.common.QueryPreprocessor;
import com.ltx.rag.common.TextTokenizer;
import com.ltx.rag.common.TokenEstimator;
import com.ltx.rag.core.AnswerEngine;
import com.ltx.rag.core.Bm25Index;
import com.ltx.rag.core.Chunker;
import com.ltx.rag.core.DocumentParser;
import com.ltx.rag.core.HashEmbedding;
import com.ltx.rag.service.ChatService;
import com.ltx.rag.service.McpService;
import com.ltx.rag.service.SeedService;
import com.ltx.rag.web.ChatController;
import com.ltx.rag.web.DocumentController;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 核心算法单元测试：切分、分词、哈希向量、BM25、JWT、token 估算、文件名清洗。 */
class CoreUnitTest {

    @Test
    void chunkerKeepsMarkdownSection() {
        var pieces = Chunker.split("# 标题\n## 年假规定\n员工入职满一年享有五天年假。\n## 病假规定\n病假须提供医院证明。");
        assertEquals(2, pieces.size());
        assertEquals("年假规定", pieces.get(0).section());
        assertEquals("病假规定", pieces.get(1).section());
        assertTrue(pieces.get(0).content().contains("五天年假"));
    }

    @Test
    void chunkerRecognizesChineseHeadings() {
        var pieces = Chunker.split("一、总则\n本制度适用于全体员工。\n二、考勤管理\n员工须按时打卡。");
        assertEquals(2, pieces.size());
        assertEquals("一、总则", pieces.get(0).section());
        assertEquals("二、考勤管理", pieces.get(1).section());
    }

    @Test
    void chunkerSplitsLongTextWithOverlap() {
        StringBuilder sb = new StringBuilder("## 长章节\n");
        for (int i = 0; i < 60; i++) sb.append("这是第").append(i).append("句制度说明文字，用于验证切分长度与重叠。");
        var pieces = Chunker.split(sb.toString());
        assertTrue(pieces.size() >= 3, "长文本应切成多块，实际 " + pieces.size());
        for (var p : pieces) assertTrue(p.content().length() <= 520, "chunk 不应过长: " + p.content().length());
        // 相邻 chunk 存在重叠内容
        String tail = pieces.get(0).content().substring(pieces.get(0).content().length() - 20);
        assertTrue(pieces.get(1).content().contains(tail.substring(0, 10)), "相邻 chunk 应有重叠");
    }

    @Test
    void chunkerEmptyInput() {
        assertTrue(Chunker.split("").isEmpty());
        assertTrue(Chunker.split(null).isEmpty());
    }

    @Test
    void tokenizerChineseBigramAndEnglishWords() {
        List<String> tokens = TextTokenizer.tokenize("年假申请 VPN连接");
        assertTrue(tokens.contains("年假"));
        assertTrue(tokens.contains("假申"));
        assertTrue(tokens.contains("vpn"));
        assertTrue(tokens.contains("连接"));
    }

    @Test
    void hashEmbeddingDeterministicAndNormalized() {
        float[] a = HashEmbedding.embed("年假申请流程");
        float[] b = HashEmbedding.embed("年假申请流程");
        assertEquals(HashEmbedding.DIM, a.length);
        assertArrayEquals(a, b, 0.0001f);
        double norm = 0;
        for (float x : a) norm += (double) x * x;
        assertEquals(1.0, Math.sqrt(norm), 0.001);
    }

    @Test
    void cosineSimilarHigherThanUnrelated() {
        float[] q = HashEmbedding.embed("年假有多少天");
        double sim = HashEmbedding.cosine(q, HashEmbedding.embed("员工年假天数按工龄计算，满五年十天"));
        double unrel = HashEmbedding.cosine(q, HashEmbedding.embed("服务器机房温度巡检记录"));
        assertTrue(sim > unrel, "相关文本余弦应更高: " + sim + " vs " + unrel);
        assertEquals(1.0, HashEmbedding.cosine(q, q), 0.001);
    }

    @Test
    void bm25RanksRelevantDocFirst() {
        Bm25Index index = new Bm25Index();
        index.rebuild(Map.of(
                1L, "年假申请须提前三天提交，主管审批后生效",
                2L, "报销发票须为增值税电子发票，抬头填写公司全称",
                3L, "VPN 连接失败时检查网关地址与账号密码"));
        Map<Long, Double> scores = index.search("年假申请");
        assertTrue(scores.getOrDefault(1L, 0.0) > scores.getOrDefault(2L, 0.0));
        assertTrue(scores.getOrDefault(1L, 0.0) > 0);
    }

    @Test
    void bm25NoHitReturnsEmpty() {
        Bm25Index index = new Bm25Index();
        index.rebuild(Map.of(1L, "考勤制度说明"));
        assertTrue(index.search("火星探测").isEmpty());
    }

    @Test
    void jwtIssueParseAndTamper() {
        String secret = "test-secret-at-least-32-characters-long";
        String token = JwtUtil.issue(secret, 7, "zhangsan", "EMPLOYEE", 3);
        JwtUtil.Claims claims = JwtUtil.parse(secret, token);
        assertNotNull(claims);
        assertEquals(7, claims.userId());
        assertEquals("zhangsan", claims.username());
        assertEquals(3, claims.tokenVersion());
        assertFalse(claims.jti().isBlank());
        assertNull(JwtUtil.parse(secret, token + "x"));
        assertNull(JwtUtil.parse("another-secret-at-least-32-characters", token));
    }

    @Test
    void tokenEstimatorCountsChineseAndEnglish() {
        assertEquals(4, TokenEstimator.estimate("年假申请"));
        assertTrue(TokenEstimator.estimate("hello world this is a test") >= 5);
        assertEquals(0, TokenEstimator.estimate(""));
    }

    @Test
    void sanitizeFileNameBlocksPathTraversal() throws Exception {
        var m = DocumentController.class.getDeclaredMethod("sanitizeFileName", String.class);
        m.setAccessible(true);
        assertEquals("evil.md", m.invoke(null, "../../etc/evil.md"));
        assertEquals("a.md", m.invoke(null, "C:\\temp\\a.md"));
    }

    // ---------- 查询预处理（R1/R2/R8） ----------
    @Test
    void chineseNumeralsNormalized() {
        assertEquals("采购50万以上", QueryPreprocessor.normalize("采购五十万以上"));
        assertEquals("入职10年", QueryPreprocessor.normalize("入职十年"));
        assertEquals("满5年", QueryPreprocessor.normalize("满五年"));
        assertEquals("1.5倍", QueryPreprocessor.normalize("一点五倍"));
        assertEquals("3000分", QueryPreprocessor.normalize("三千分"));
        assertEquals("一线城市", QueryPreprocessor.normalize("一线城市")); // 不误转
        assertEquals("万一迟到", QueryPreprocessor.normalize("万一迟到"));
    }

    @Test
    void traditionalToSimplified() {
        assertEquals("报销发票有什么要求", QueryPreprocessor.normalize("報銷發票有什麼要求"));
    }

    @Test
    void stopwordsFilteredAndSynonymsExpanded() {
        var prepared = QueryPreprocessor.prepare("我想休假，怎么请假呢？");
        assertFalse(prepared.tokenWeights().containsKey("怎么"));
        assertFalse(prepared.tokenWeights().containsKey("呢"));
        assertEquals(1.0, prepared.tokenWeights().get("休假"));
        assertEquals(0.5, prepared.tokenWeights().get("年假")); // 休假→年假 降权扩展
        var hotel = QueryPreprocessor.prepare("出差住酒店多少钱");
        assertEquals(0.5, hotel.tokenWeights().get("住宿"));     // 酒店→住宿
        var typo = QueryPreprocessor.prepare("报消流程");
        assertEquals(0.5, typo.tokenWeights().get("报销"));      // 错别字扩展
    }

    @Test
    void chunkerNumberedListNotHeading() {
        var pieces = Chunker.split("## 申请流程\n1. 提交申请\n2. 主管审批\n3. 财务打款，报销完成。");
        assertEquals(1, pieces.size());
        assertTrue(pieces.get(0).content().contains("提交申请"), pieces.get(0).content());
        assertTrue(pieces.get(0).content().contains("主管审批"));
    }

    @Test
    void chunkerHardCapNoPunctuation() {
        String longText = "## 长文\n" + "制".repeat(3000);
        var pieces = Chunker.split(longText);
        assertTrue(pieces.size() >= 4);
        for (var piece : pieces) {
            assertTrue(piece.content().length() <= 800, "chunk 超硬上限: " + piece.content().length());
        }
    }

    @Test
    void jwtRejectsAlgNone() {
        String secret = "test-secret-at-least-32-characters-long";
        String token = JwtUtil.issue(secret, 7, "zhangsan", "EMPLOYEE", 0);
        String[] parts = token.split("\\.");
        String noneHeader = java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertNull(JwtUtil.parse(secret, noneHeader + "." + parts[1] + "." + parts[2]));
        assertNotNull(JwtUtil.parse(secret, token));
    }

    @Test
    void stripInvalidCitationMarkers() {
        assertEquals("结论一 [1]，结论二 ，结论三 [2]",
                AnswerEngine.stripInvalidCitations("结论一 [1]，结论二 [9]，结论三 [2]", 2));
        assertEquals("无引用", AnswerEngine.stripInvalidCitations("无引用 [0]", 3));
    }

    @Test
    void bm25DedupesQueryTerms() {
        Bm25Index index = new Bm25Index();
        index.rebuild(Map.of(1L, "年假申请须提前三天提交"));
        double once = index.search("年假").get(1L);
        double thrice = index.search("年假年假年假").get(1L);
        assertEquals(once, thrice, 0.0001);
    }

    @Test
    void snippetCenteredOnBestSentence() {
        String content = "本制度适用于全体员工，日常管理由各部门负责执行并定期检查落实情况。"
                + "员工入职满五年享有十天带薪年假，申请须提前三个工作日提交。"
                + "其它未尽事宜由人力资源部负责解释并另行通知各部门遵照执行。";
        String snippet = AnswerEngine.snippet(content,
                QueryPreprocessor.prepare("年假有多少天").tokenWeights());
        assertTrue(snippet.contains("十天带薪年假"), snippet);
    }

    @Test
    void magicBytesValidation() {
        assertThrows(IllegalArgumentException.class,
                () -> DocumentParser.validateMagic("pdf", "这不是PDF".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class,
                () -> DocumentParser.validateMagic("docx", "PK不是zip".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class,
                () -> DocumentParser.validateMagic("md", new byte[]{1, 2, 0, 3}));
        DocumentParser.validateMagic("pdf", "%PDF-1.7 fake".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        DocumentParser.validateMagic("md", "# 标题\n正文".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void subQuestionSplitAndFollowUpRewrite() {
        assertEquals(4, ChatService.splitSubQuestions("我想了解一下：年假满五年有几天？病假工资按多少发？加班费怎么算？补卡每月最多几次？").size());
        assertEquals(1, ChatService.splitSubQuestions("出差可以带家属吗？家属的费用能报销吗？").size()); // 短问题不拆，防近域误答
        assertEquals(1, ChatService.splitSubQuestions("年假有多少天？").size());
        // 短追问拼接上一问关键词
        String rewritten = ChatService.rewriteFollowUp("公司薪酬结构是怎样的？", "那年终奖呢？");
        assertTrue(rewritten.contains("薪酬"), rewritten);
        // 话题切换不拼接
        String switched = ChatService.rewriteFollowUp("公司薪酬结构是怎样的？", "会议室怎么预订使用");
        assertEquals("会议室怎么预订使用", switched);
    }

    @Test
    void seedGateLogic() {
        assertTrue(SeedService.seedEnabled(true, false, false));
        assertFalse(SeedService.seedEnabled(false, true, false));
        assertTrue(SeedService.seedEnabled(false, true, true));
        assertFalse(SeedService.seedEnabled(false, false, false));
        assertFalse(SeedService.seedEnabled(true, true, false));
    }

    @Test
    void auditSummaryDesensitizesQuery() {
        String summary = McpService.summarizeArgs(Map.of("query", "这是一个超过二十个字的完整问题内容不应该全部落审计表", "topK", 3));
        assertTrue(summary.contains("len="), summary);
        assertFalse(summary.contains("不应该全部落审计表"), summary);
    }

    @Test
    void answerCacheRedisSerializationRoundTrip() throws Exception {
        // Redis 缓存存的是 Generated 的 JSON，验证 record 序列化/反序列化往返无损
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var generated = new AnswerEngine.Generated("回答 [1]",
                java.util.List.of(new com.ltx.rag.domain.Models.Citation(
                        1L, "考勤与年假制度", "年假天数与申请", 2L, "片段", 0.44)),
                false, 100, 50);
        String json = mapper.writeValueAsString(generated);
        var restored = mapper.readValue(json, AnswerEngine.Generated.class);
        assertEquals(generated.answer(), restored.answer());
        assertEquals(1, restored.citations().size());
        assertEquals("考勤与年假制度", restored.citations().get(0).docTitle());
        assertEquals(100, restored.promptTokens());
    }

    @Test
    void sseSplitPiecesPreservesContent() throws Exception {
        var m = ChatController.class.getDeclaredMethod("splitPieces", String.class);
        m.setAccessible(true);
        String answer = "根据知识库检索结果，员工满五年享有十天年假。[1]\n出处为考勤制度。";
        @SuppressWarnings("unchecked")
        List<String> pieces = (List<String>) m.invoke(null, answer);
        assertEquals(answer, String.join("", pieces));
        assertTrue(pieces.size() > 1);
    }
}
