package com.ltx.rag.service;

import com.ltx.rag.common.QueryPreprocessor;
import com.ltx.rag.common.TokenEstimator;
import com.ltx.rag.core.Chunker;
import com.ltx.rag.core.DocumentParser;
import com.ltx.rag.core.HashEmbedding;
import com.ltx.rag.core.HybridRetriever;
import com.ltx.rag.domain.Models.Document;
import com.ltx.rag.domain.Models.KnowledgeBase;
import com.ltx.rag.repo.RagRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

/**
 * 文档入库流水线：QUEUED → PARSING → SPLITTING → EMBEDDING → DONE（失败 FAILED + 分类错误信息，可 retry）。
 *
 * 一致性与并发：
 * - 状态流转全部 CAS（UPDATE ... WHERE status IN (...)），retry/重复提交只有一个执行者能抢占；
 * - chunk 替换（删旧+插新+置 DONE）在单事务内完成，中途失败旧 chunk 不丢、不会半成品；
 * - 事务内复查文档仍存在，删除与入库竞态时整事务回滚；
 * - 进度更新节流：状态变更才写，EMBEDDING 阶段每约 10% 写一次。
 * 对外 errorMessage 只存分类文案，解析器原文只记日志。
 */
@Service
public class IngestionService {
    private static final Logger log = LoggerFactory.getLogger(IngestionService.class);
    private final RagRepository repo;
    private final HybridRetriever retriever;
    private final ExecutorService executor;
    private final TransactionTemplate tx;
    private final AnswerCache answerCache;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.ltx.rag.core.EmbeddingClient embeddingClient;

    public IngestionService(RagRepository repo, HybridRetriever retriever,
                            @Qualifier("ingestionExecutor") ExecutorService executor,
                            TransactionTemplate tx, AnswerCache answerCache) {
        this.repo = repo;
        this.retriever = retriever;
        this.executor = executor;
        this.tx = tx;
        this.answerCache = answerCache;
    }

    /** 异步提交；队列满返回 false（调用方负责把文档置 FAILED 并提示用户稍后重试）。 */
    public boolean submitAsync(long docId) {
        try {
            executor.submit(() -> runPipeline(docId));
            return true;
        } catch (RejectedExecutionException e) {
            log.warn("入库队列已满，拒绝 docId={}", docId);
            return false;
        }
    }

    private record PreparedChunk(int index, String section, String content, int tokenCount, String embedding) {}

    /** 同步执行流水线（种子数据与测试用）；异步入口 submitAsync 调用同一逻辑。 */
    public void runPipeline(long docId) {
        Document doc = repo.findDocument(docId);
        if (doc == null) return;
        // CAS 抢占：只有 QUEUED 状态能进入流水线，防 retry/重复提交双跑
        if (repo.casDocumentStatus(docId, List.of("QUEUED"), "PARSING", 15, null) == 0) {
            log.info("文档 docId={} 状态非 QUEUED（当前 {}），跳过入库（防并发双跑）", docId, doc.status());
            return;
        }
        try {
            byte[] content = repo.documentContent(docId);
            if (content == null || content.length == 0) {
                throw new IngestionFailure("文件内容为空，请重新上传");
            }
            String text;
            try {
                text = DocumentParser.parse(doc.fileType(), content);
            } catch (Exception e) {
                log.warn("文档解析失败 docId={} fileType={}: {}", docId, doc.fileType(), e.toString());
                throw new IngestionFailure("文档解析失败，请确认文件未损坏且格式正确");
            }
            if (text == null || text.isBlank()) {
                throw new IngestionFailure("未能从文件中解析出文本内容");
            }
            if (text.length() > DocumentParser.MAX_TEXT_CHARS) {
                throw new IngestionFailure("文档内容过长（上限 " + DocumentParser.MAX_TEXT_CHARS + " 字），请拆分后上传");
            }

            repo.casDocumentStatus(docId, List.of("PARSING"), "SPLITTING", 40, null);
            List<Chunker.Piece> pieces = Chunker.split(text);
            if (pieces.isEmpty()) throw new IngestionFailure("切分后无有效片段");

            repo.casDocumentStatus(docId, List.of("SPLITTING"), "EMBEDDING", 65, null);
            KnowledgeBase kb = repo.findKb(doc.kbId());
            Long deptId = kb == null ? null : kb.departmentId();

            // 向量化在事务外算好（CPU 密集不占 DB 事务）；索引文本拼标题+章节名，与检索侧一致
            List<PreparedChunk> prepared = new ArrayList<>(pieces.size());
            int progressStep = Math.max(1, pieces.size() / 10);
            for (int i = 0; i < pieces.size(); i++) {
                Chunker.Piece piece = pieces.get(i);
                String section = Chunker.truncateSection(piece.section());
                String indexText = QueryPreprocessor.normalize(
                        doc.title() + " " + (section == null ? "" : section) + " " + piece.content());
                float[] vector = embeddingClient != null
                        ? embeddingClient.embedDocument(indexText)
                        : HashEmbedding.embed(indexText);
                prepared.add(new PreparedChunk(i, section, piece.content(),
                        TokenEstimator.estimate(piece.content()), RagRepository.formatEmbedding(vector)));
                if ((i + 1) % progressStep == 0 && i + 1 < pieces.size()) {
                    repo.casDocumentStatus(docId, List.of("EMBEDDING"), "EMBEDDING",
                            65 + (int) (30.0 * (i + 1) / pieces.size()), null);
                }
            }

            // chunk 替换单事务：复查文档仍存在（删除竞态）→ 删旧 → 插新 → CAS 置 DONE
            Boolean committed = tx.execute(status -> {
                if (!repo.documentExists(docId)) {
                    log.warn("入库事务内发现文档已被删除 docId={}，回滚 chunk 替换", docId);
                    status.setRollbackOnly();
                    return false;
                }
                repo.deleteChunksByDocument(docId);
                for (PreparedChunk pc : prepared) {
                    repo.insertChunk(docId, doc.kbId(), deptId, pc.index(), pc.section(),
                            pc.content(), pc.tokenCount(), pc.embedding());
                }
                if (repo.casDocumentDone(docId, List.of("EMBEDDING", "SPLITTING", "PARSING"),
                        prepared.size()) == 0) {
                    log.warn("入库置 DONE 时状态已变更 docId={}，回滚 chunk 替换", docId);
                    status.setRollbackOnly();
                    return false;
                }
                return true;
            });
            if (!Boolean.TRUE.equals(committed)) return;
            retriever.refresh();
            answerCache.clear(); // 入库成功清问答缓存，避免答旧内容
            log.info("文档入库完成 docId={} chunks={}", docId, prepared.size());
        } catch (IngestionFailure e) {
            log.warn("文档入库失败 docId={}: {}", docId, e.getMessage());
            repo.casDocumentStatus(docId, List.of("PARSING", "SPLITTING", "EMBEDDING", "QUEUED"),
                    "FAILED", 0, e.getMessage());
        } catch (Exception e) {
            log.warn("文档入库异常 docId={}", docId, e);
            repo.casDocumentStatus(docId, List.of("PARSING", "SPLITTING", "EMBEDDING", "QUEUED"),
                    "FAILED", 0, "入库失败，请稍后重试");
        }
    }

    /** 对外分类错误：message 直接落库展示，不含解析器/内部细节。 */
    private static class IngestionFailure extends RuntimeException {
        IngestionFailure(String message) { super(message); }
    }
}
