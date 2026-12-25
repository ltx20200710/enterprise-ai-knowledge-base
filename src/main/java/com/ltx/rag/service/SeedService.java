package com.ltx.rag.service;

import com.ltx.rag.core.HybridRetriever;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * 种子数据初始化（仅空库时执行）：4 部门、7 用户、5 知识库（每部门 1 个 + 公司公开库）、
 * 15 份制度文档走真实切分+向量化流水线入库、47 条评估用例、历史问答经真实 ask 逻辑落库。
 * 初始账号：admin/admin123（系统管理员），hr_admin/it_admin/fin_admin 部门管理员（admin123），
 * zhangsan/lisi/wangwu 员工（user123）。
 *
 * 安全门控：仅当 profile 含 local 或显式配置 rag.seed.enabled=true 时才种子；
 * prod 默认不创建任何种子账号（防默认口令账号进入生产）。
 */
@Component
public class SeedService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(SeedService.class);
    private final RagRepository repo;
    private final PasswordEncoder encoder;
    private final IngestionService ingestion;
    private final HybridRetriever retriever;
    private final ChatService chat;
    private final Environment env;
    private final boolean seedConfigured;

    public SeedService(RagRepository repo, PasswordEncoder encoder, IngestionService ingestion,
                       HybridRetriever retriever, ChatService chat, Environment env,
                       @Value("${rag.seed.enabled:false}") boolean seedConfigured) {
        this.repo = repo;
        this.encoder = encoder;
        this.ingestion = ingestion;
        this.retriever = retriever;
        this.chat = chat;
        this.env = env;
        this.seedConfigured = seedConfigured;
    }

    /**
     * 种子开关判定（可单测）：显式 rag.seed.enabled=true 才开（prod 亦可显式开）；
     * 未显式配置时仅 local profile 开，prod 一律关。
     * 注意 local 是 default profile，须用 acceptsProfiles 判断（getActiveProfiles 为空）。
     */
    public static boolean seedEnabled(boolean localActive, boolean prodActive, boolean configured) {
        if (configured) return true;
        if (prodActive) return false;
        return localActive;
    }

    @Override
    public void run(ApplicationArguments args) {
        repo.deleteExpiredRevokedTokens();
        boolean localActive = env.acceptsProfiles(org.springframework.core.env.Profiles.of("local"));
        boolean prodActive = env.acceptsProfiles(org.springframework.core.env.Profiles.of("prod"));
        if (!seedEnabled(localActive, prodActive, seedConfigured)) {
            retriever.refresh();
            log.info("种子初始化未启用（非 local 且 rag.seed.enabled!=true），跳过；内存索引分块数={}",
                    retriever.chunkCount());
            return;
        }
        if (!repo.listDepartments().isEmpty()) {
            retriever.refresh();
            syncEvalCases();
            log.info("已有数据，跳过种子初始化；内存索引分块数={}", retriever.chunkCount());
            return;
        }
        long hr = repo.insertDepartment("人力资源部", "HR", "招聘、培训、绩效与员工关系");
        long it = repo.insertDepartment("IT部", "IT", "内部信息化、账号设备与信息安全");
        long pm = repo.insertDepartment("产品部", "PM", "产品规划、设计与发布管理");
        long fin = repo.insertDepartment("财务部", "FIN", "财务核算、预算、采购与报销");
        Map<String, Long> deptByCode = Map.of("HR", hr, "IT", it, "PM", pm, "FIN", fin);

        String adminHash = encoder.encode("admin123");
        String userHash = encoder.encode("user123");
        long adminId = repo.insertUser("admin", adminHash, "系统管理员", "SYS_ADMIN", null);
        long hrAdmin = repo.insertUser("hr_admin", adminHash, "王晓梅", "DEPT_ADMIN", hr);
        long itAdmin = repo.insertUser("it_admin", adminHash, "陈志强", "DEPT_ADMIN", it);
        long finAdmin = repo.insertUser("fin_admin", adminHash, "刘建国", "DEPT_ADMIN", fin);
        repo.insertUser("zhangsan", userHash, "张三", "EMPLOYEE", pm);
        repo.insertUser("lisi", userHash, "李四", "EMPLOYEE", fin);
        repo.insertUser("wangwu", userHash, "王五", "EMPLOYEE", it);

        Map<String, Long> kbByCode = new HashMap<>();
        kbByCode.put("HR", repo.insertKb("人力资源知识库", hr, "考勤、入职、培训晋升等人事制度", "DEPARTMENT"));
        kbByCode.put("IT", repo.insertKb("IT 支持知识库", it, "VPN、账号设备、信息安全等 IT 规范", "DEPARTMENT"));
        kbByCode.put("PM", repo.insertKb("产品知识库", pm, "产品手册、发布流程与需求规范", "DEPARTMENT"));
        kbByCode.put("FIN", repo.insertKb("财务知识库", fin, "报销、薪酬保密、预算采购等财务制度", "DEPARTMENT"));
        kbByCode.put("PUBLIC", repo.insertKb("公司公开知识库", null, "公司简介、会议规范与行政服务，全员可见", "PUBLIC"));

        Map<String, Long> uploaderByCode = Map.of(
                "HR", hrAdmin, "IT", itAdmin, "PM", adminId, "FIN", finAdmin, "PUBLIC", adminId);
        for (SeedData.SeedDoc doc : SeedData.DOCS) {
            byte[] bytes = doc.content().getBytes(StandardCharsets.UTF_8);
            long docId = repo.insertDocument(kbByCode.get(doc.kbCode()), doc.title(),
                    doc.title() + ".md", "md", bytes.length, uploaderByCode.get(doc.kbCode()), bytes);
            ingestion.runPipeline(docId);
        }
        retriever.refresh();

        syncEvalCases();

        // 历史问答：经真实 ask 逻辑落库（回溯日期），看板数字与消息/用量表自洽
        for (SeedData.SeedHistory h : SeedData.HISTORY) {
            User user = repo.findUserByUsername(h.username());
            LocalDateTime at = LocalDateTime.now().minusDays(h.daysAgo())
                    .withHour(10).withMinute(15).withSecond(0).withNano(0);
            chat.askInternal(user, h.question(), null, true, at, false);
        }
        log.info("种子初始化完成：文档={} 分块={} 评估用例={} 历史问答={}",
                repo.countDocuments(), repo.countChunks(), SeedData.EVAL_CASES.size(), SeedData.HISTORY.size());
    }

    /** 评估集同步：已有库升级时补齐新增标注用例（按问题去重，不重复插入）。 */
    private void syncEvalCases() {
        java.util.Set<String> existing = new java.util.HashSet<>();
        repo.listEvalCases().forEach(c -> existing.add(c.question()));
        int added = 0;
        for (SeedData.SeedEval e : SeedData.EVAL_CASES) {
            if (existing.add(e.question())) {
                repo.insertEvalCase(e.question(), e.expectedDocTitle(), e.keywords(),
                        e.shouldRefuse(), e.deptCode());
                added++;
            }
        }
        if (added > 0) log.info("评估集同步新增 {} 条标注用例", added);
    }
}
