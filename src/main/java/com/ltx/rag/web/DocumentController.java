package com.ltx.rag.web;

import com.ltx.rag.common.BizException;
import com.ltx.rag.config.AuthInterceptor;
import com.ltx.rag.core.DocumentParser;
import com.ltx.rag.core.HybridRetriever;
import com.ltx.rag.domain.Models.Document;
import com.ltx.rag.domain.Models.KnowledgeBase;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import com.ltx.rag.service.ChatService;
import com.ltx.rag.service.IngestionService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDate;
import java.util.*;

/**
 * 文档接口：列表（权限过滤+筛选）、上传（类型白名单 pdf/docx/md/txt、≤20MB、防路径穿越、
 * magic bytes 嗅探防伪造后缀、单用户每日配额，限本部门管理员/系统管理员，异步流水线入库）、
 * 失败重试（CAS 防并发双跑）、删除（事务）、分块查看。上传目标不存在/无权统一 404。
 */
@RestController
@RequestMapping("/api/documents")
public class DocumentController {
    private static final Set<String> ALLOWED_TYPES = Set.of("pdf", "docx", "md", "txt");
    private static final long MAX_BYTES = 20L * 1024 * 1024;

    private final RagRepository repo;
    private final HybridRetriever retriever;
    private final IngestionService ingestion;
    private final ChatService chat;
    private final TransactionTemplate tx;
    private final int dailyUploadQuota;

    public DocumentController(RagRepository repo, HybridRetriever retriever,
                              IngestionService ingestion, ChatService chat, TransactionTemplate tx,
                              @Value("${rag.upload.daily-quota:50}") int dailyUploadQuota) {
        this.repo = repo;
        this.retriever = retriever;
        this.ingestion = ingestion;
        this.chat = chat;
        this.tx = tx;
        this.dailyUploadQuota = dailyUploadQuota;
    }

    @GetMapping
    public Api.Response<List<Map<String, Object>>> list(HttpServletRequest req,
                                                        @RequestParam(required = false) Long kbId,
                                                        @RequestParam(required = false) String keyword,
                                                        @RequestParam(required = false) String status) {
        User user = AuthInterceptor.currentUser(req);
        Set<Long> allowed = retriever.accessibleKbIds(user);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : repo.listDocumentsRaw()) {
            long rowKb = ((Number) row.get("kb_id")).longValue();
            if (!allowed.contains(rowKb)) continue;
            if (kbId != null && rowKb != kbId) continue;
            if (status != null && !status.isBlank() && !status.equalsIgnoreCase((String) row.get("status"))) continue;
            if (keyword != null && !keyword.isBlank()) {
                String title = Objects.toString(row.get("title"), "");
                String fileName = Objects.toString(row.get("file_name"), "");
                if (!title.contains(keyword) && !fileName.contains(keyword)) continue;
            }
            out.add(docView(row));
        }
        return Api.ok(out);
    }

    @PostMapping("/upload")
    public Api.Response<Map<String, Object>> upload(HttpServletRequest req,
                                                    @RequestParam("file") MultipartFile file,
                                                    @RequestParam("kbId") Long kbId,
                                                    @RequestParam(required = false) String title) throws IOException {
        User user = AuthInterceptor.currentUser(req);
        KnowledgeBase kb = kbId == null ? null : repo.findKb(kbId);
        // 不存在与无管理权统一 404，不泄露越权知识库存在性
        if (kb == null || !canManage(user, kb)) throw BizException.notFound("知识库不存在");
        if (file == null || file.isEmpty()) throw BizException.badRequest("请选择要上传的文件");
        if (file.getSize() > MAX_BYTES) throw BizException.badRequest("文件超过大小上限（20MB）");
        if (title != null && title.strip().length() > 255) {
            throw BizException.badRequest("文档标题过长（上限 255 字）");
        }
        String safeName = sanitizeFileName(file.getOriginalFilename());
        String ext = extension(safeName);
        if (!ALLOWED_TYPES.contains(ext)) {
            throw BizException.badRequest("仅支持 pdf/docx/md/txt 文件");
        }
        byte[] bytes = file.getBytes();
        try {
            DocumentParser.validateMagic(ext, bytes); // magic bytes 与后缀一致性
        } catch (IllegalArgumentException e) {
            throw BizException.badRequest(e.getMessage());
        }
        int todayUploads = repo.countUploadsSince(user.id(), LocalDate.now().atStartOfDay());
        if (todayUploads >= dailyUploadQuota) {
            throw BizException.tooMany("今日上传已达上限（" + dailyUploadQuota + " 个/天），请明天再试");
        }
        String docTitle = (title == null || title.isBlank())
                ? safeName.substring(0, safeName.length() - ext.length() - 1) : title.strip();
        long docId = repo.insertDocument(kbId, docTitle, safeName, ext, file.getSize(), user.id(), bytes);
        if (!ingestion.submitAsync(docId)) {
            repo.casDocumentStatus(docId, List.of("QUEUED"), "FAILED", 0, "系统繁忙，请稍后重试");
            throw BizException.tooMany("入库队列已满，请稍后在文档列表重试");
        }
        return Api.ok(docView(repo.findDocument(docId), kb.name()));
    }

    @PostMapping("/{id}/retry")
    public Api.Response<Map<String, Object>> retry(HttpServletRequest req, @PathVariable long id) {
        User user = AuthInterceptor.currentUser(req);
        Document doc = requireDocument(user, id);
        requireManagePermission(user, repo.findKb(doc.kbId()));
        if (!"FAILED".equals(doc.status())) throw BizException.badRequest("只有入库失败的文档可重试");
        // CAS 抢占：并发重试只有一个能把 FAILED 置为 QUEUED，防双跑
        if (repo.casDocumentStatus(id, List.of("FAILED"), "QUEUED", 0, null) == 0) {
            throw BizException.conflict("文档状态已变更，请刷新后重试");
        }
        if (!ingestion.submitAsync(id)) {
            repo.casDocumentStatus(id, List.of("QUEUED"), "FAILED", 0, "系统繁忙，请稍后重试");
            throw BizException.tooMany("入库队列已满，请稍后重试");
        }
        return Api.ok(docView(repo.findDocument(id), repo.kbNameOfDocument(id)));
    }

    @DeleteMapping("/{id}")
    public Api.Response<Map<String, Object>> delete(HttpServletRequest req, @PathVariable long id) {
        User user = AuthInterceptor.currentUser(req);
        Document doc = requireDocument(user, id);
        requireManagePermission(user, repo.findKb(doc.kbId()));
        tx.executeWithoutResult(status -> repo.deleteDocument(id));
        retriever.refresh();
        chat.clearCache();
        return Api.ok(Map.of("deleted", true));
    }

    @GetMapping("/{id}/chunks")
    public Api.Response<List<Map<String, Object>>> chunks(HttpServletRequest req, @PathVariable long id) {
        User user = AuthInterceptor.currentUser(req);
        requireDocument(user, id);
        return Api.ok(repo.listChunksByDocument(id).stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.id());
            m.put("chunkIndex", c.chunkIndex());
            m.put("section", c.section());
            m.put("content", c.content());
            m.put("tokenCount", c.tokenCount());
            return m;
        }).toList());
    }

    /** 文档可见性：所属知识库可访问才可见，否则按不存在处理（不泄露越权文档存在性）。 */
    private Document requireDocument(User user, long id) {
        Document doc = repo.findDocument(id);
        if (doc == null || !retriever.canAccessKb(user, doc.kbId())) throw BizException.notFound("文档不存在");
        return doc;
    }

    /** 上传/重试/删除权限：系统管理员全部；部门管理员限本部门知识库；公开库仅系统管理员。 */
    private boolean canManage(User user, KnowledgeBase kb) {
        if (kb == null) return false;
        if (user.isSysAdmin()) return true;
        return user.isDeptAdmin() && kb.departmentId() != null
                && kb.departmentId().equals(user.departmentId());
    }

    private void requireManagePermission(User user, KnowledgeBase kb) {
        if (kb == null) throw BizException.notFound("知识库不存在");
        if (!canManage(user, kb)) {
            throw BizException.forbidden("只有本部门管理员或系统管理员可管理该知识库文档");
        }
    }

    /** 防路径穿越：只取文件名部分并剔除危险字符。 */
    static String sanitizeFileName(String original) {
        if (original == null || original.isBlank()) throw BizException.badRequest("文件名不能为空");
        String name = original.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).strip();
        name = name.replaceAll("[\\u0000-\\u001f<>:\"|?*]", "_");
        if (name.isBlank() || name.startsWith(".")) throw BizException.badRequest("文件名不合法");
        return name.length() > 200 ? name.substring(name.length() - 200) : name;
    }

    static String extension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase();
    }

    private Map<String, Object> docView(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", ((Number) row.get("id")).longValue());
        m.put("kbId", ((Number) row.get("kb_id")).longValue());
        m.put("kbName", row.get("kb_name"));
        m.put("title", row.get("title"));
        m.put("fileName", row.get("file_name"));
        m.put("fileType", row.get("file_type"));
        m.put("sizeBytes", ((Number) row.get("size_bytes")).longValue());
        m.put("status", row.get("status"));
        m.put("progress", ((Number) row.get("progress")).intValue());
        m.put("chunkCount", ((Number) row.get("chunk_count")).intValue());
        m.put("uploaderName", row.get("uploader_name"));
        Object created = row.get("created_at");
        m.put("createdAt", created == null ? null : created.toString().replace(' ', 'T'));
        m.put("errorMessage", row.get("error_message"));
        return m;
    }

    private Map<String, Object> docView(Document d, String kbName) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", d.id());
        m.put("kbId", d.kbId());
        m.put("kbName", kbName);
        m.put("title", d.title());
        m.put("fileName", d.fileName());
        m.put("fileType", d.fileType());
        m.put("sizeBytes", d.sizeBytes());
        m.put("status", d.status());
        m.put("progress", d.progress());
        m.put("chunkCount", d.chunkCount());
        m.put("uploaderName", d.uploaderName());
        m.put("createdAt", d.createdAt() == null ? null : d.createdAt().toString());
        m.put("errorMessage", d.errorMessage());
        return m;
    }
}
