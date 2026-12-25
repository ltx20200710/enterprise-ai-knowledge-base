package com.ltx.rag.repo;

import com.ltx.rag.domain.Models.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 数据访问层：JdbcTemplate 显式 SQL。local 为 H2，prod 为 PostgreSQL（SQL 保持兼容写法）。
 * 列表类查询一律显式列名（不 SELECT *），尤其 documents 列表绝不带 content_bytes 原始字节；
 * 计数类一律聚合 SQL 一次查完，禁止逐行 N+1。
 */
@Repository
public class RagRepository {
    private final JdbcTemplate jdbc;
    /** prod 打开后：入库同步写 chunks.embedding_vector，向量召回走 pgvector <=> SQL。 */
    private final boolean pgvectorEnabled;

    public RagRepository(JdbcTemplate jdbc,
                         @Value("${rag.retrieval.pgvector:false}") boolean pgvectorEnabled) {
        this.jdbc = jdbc;
        this.pgvectorEnabled = pgvectorEnabled;
    }

    public boolean pgvectorEnabled() { return pgvectorEnabled; }

    private long insert(String sql, Object... args) {
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        }, kh);
        // H2 会同时返回 id 与带默认值的 created_at 等生成列，取 id 列
        Object id = kh.getKeyList().get(0).get("id");
        return ((Number) id).longValue();
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    // ---------- 部门 ----------
    private static final String DEPT_COLS = "id, name, code, description";
    public List<Department> listDepartments() {
        return jdbc.query("SELECT " + DEPT_COLS + " FROM departments ORDER BY id",
                (rs, i) -> new Department(rs.getLong("id"), rs.getString("name"), rs.getString("code"), rs.getString("description")));
    }
    public Department findDepartment(long id) {
        List<Department> l = jdbc.query("SELECT " + DEPT_COLS + " FROM departments WHERE id=?",
                (rs, i) -> new Department(rs.getLong("id"), rs.getString("name"), rs.getString("code"), rs.getString("description")), id);
        return l.isEmpty() ? null : l.get(0);
    }
    public Department findDepartmentByCode(String code) {
        List<Department> l = jdbc.query("SELECT " + DEPT_COLS + " FROM departments WHERE code=?",
                (rs, i) -> new Department(rs.getLong("id"), rs.getString("name"), rs.getString("code"), rs.getString("description")), code);
        return l.isEmpty() ? null : l.get(0);
    }
    public long insertDepartment(String name, String code, String desc) {
        return insert("INSERT INTO departments(name,code,description) VALUES(?,?,?)", name, code, desc);
    }
    /** 部门成员数/文档数聚合（一条 SQL，消 N+1）：deptId -> [memberCount, docCount]。 */
    public Map<Long, long[]> departmentCounts() {
        Map<Long, long[]> m = new HashMap<>();
        jdbc.query("SELECT d.id AS dept_id, COUNT(DISTINCT u.id) AS member_count, COUNT(DISTINCT doc.id) AS doc_count " +
                        "FROM departments d " +
                        "LEFT JOIN users u ON u.department_id = d.id " +
                        "LEFT JOIN knowledge_bases k ON k.department_id = d.id " +
                        "LEFT JOIN documents doc ON doc.kb_id = k.id " +
                        "GROUP BY d.id",
                rs -> { m.put(rs.getLong("dept_id"),
                        new long[]{rs.getLong("member_count"), rs.getLong("doc_count")}); });
        return m;
    }

    // ---------- 用户 ----------
    private User mapUser(java.sql.ResultSet rs) throws java.sql.SQLException {
        long dept = rs.getLong("department_id");
        boolean deptNull = rs.wasNull();
        return new User(rs.getLong("id"), rs.getString("username"), rs.getString("password_hash"),
                rs.getString("display_name"), rs.getString("role"),
                deptNull ? null : dept, rs.getString("department_name"),
                rs.getBoolean("enabled"), rs.getInt("token_version"));
    }
    private static final String USER_SQL =
            "SELECT u.id, u.username, u.password_hash, u.display_name, u.role, u.department_id, " +
            "u.enabled, u.token_version, d.name AS department_name " +
            "FROM users u LEFT JOIN departments d ON u.department_id=d.id ";
    public User findUserById(long id) {
        List<User> l = jdbc.query(USER_SQL + "WHERE u.id=?", (rs, i) -> mapUser(rs), id);
        return l.isEmpty() ? null : l.get(0);
    }
    public User findUserByUsername(String username) {
        List<User> l = jdbc.query(USER_SQL + "WHERE u.username=?", (rs, i) -> mapUser(rs), username);
        return l.isEmpty() ? null : l.get(0);
    }
    public List<User> listUsers() {
        return jdbc.query(USER_SQL + "ORDER BY u.id", (rs, i) -> mapUser(rs));
    }
    public User findFirstUserByDeptAndRole(long deptId, String role) {
        List<User> l = jdbc.query(USER_SQL + "WHERE u.department_id=? AND u.role=? AND u.enabled=TRUE ORDER BY u.id",
                (rs, i) -> mapUser(rs), deptId, role);
        return l.isEmpty() ? null : l.get(0);
    }
    public User findFirstUserByRole(String role) {
        List<User> l = jdbc.query(USER_SQL + "WHERE u.role=? AND u.enabled=TRUE ORDER BY u.id",
                (rs, i) -> mapUser(rs), role);
        return l.isEmpty() ? null : l.get(0);
    }
    public long insertUser(String username, String hash, String displayName, String role, Long deptId) {
        return insert("INSERT INTO users(username,password_hash,display_name,role,department_id) VALUES(?,?,?,?,?)",
                username, hash, displayName, role, deptId);
    }
    public void updatePassword(long userId, String hash) {
        jdbc.update("UPDATE users SET password_hash=?, token_version=token_version+1 WHERE id=?", hash, userId);
    }
    public void updateUserAdmin(long userId, String role, Long deptId, boolean enabled) {
        // 角色/部门/启用状态变化后递增 tokenVersion，旧 token 立即失效
        jdbc.update("UPDATE users SET role=?, department_id=?, enabled=?, token_version=token_version+1 WHERE id=?",
                role, deptId, enabled, userId);
    }
    public int countUsers() { return jdbc.queryForObject("SELECT COUNT(*) FROM users", Integer.class); }

    // ---------- token 吊销 ----------
    public void revokeToken(String jti, long expEpochSec) {
        try {
            jdbc.update("INSERT INTO revoked_tokens(jti,expires_at) VALUES(?,?)",
                    jti, Timestamp.valueOf(LocalDateTime.now().plusSeconds(Math.max(0, expEpochSec - System.currentTimeMillis() / 1000))));
        } catch (org.springframework.dao.DuplicateKeyException ignored) { /* 重复登出同一 token，幂等 */ }
    }
    public boolean isTokenRevoked(String jti) {
        if (jti == null || jti.isBlank()) return false;
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM revoked_tokens WHERE jti=? AND expires_at > CURRENT_TIMESTAMP",
                Integer.class, jti);
        return n != null && n > 0;
    }
    /** 清理已过期的吊销记录（登录/启动时顺手调用，防表无限增长）。 */
    public int deleteExpiredRevokedTokens() {
        return jdbc.update("DELETE FROM revoked_tokens WHERE expires_at <= CURRENT_TIMESTAMP");
    }

    // ---------- 知识库 ----------
    private KnowledgeBase mapKb(java.sql.ResultSet rs) throws java.sql.SQLException {
        long dept = rs.getLong("department_id");
        boolean deptNull = rs.wasNull();
        return new KnowledgeBase(rs.getLong("id"), rs.getString("name"), deptNull ? null : dept,
                rs.getString("department_name"), rs.getString("description"), rs.getString("visibility"));
    }
    private static final String KB_SQL =
            "SELECT k.id, k.name, k.department_id, k.description, k.visibility, d.name AS department_name " +
            "FROM knowledge_bases k LEFT JOIN departments d ON k.department_id=d.id ";
    public List<KnowledgeBase> listKnowledgeBases() {
        return jdbc.query(KB_SQL + "ORDER BY k.id", (rs, i) -> mapKb(rs));
    }
    public KnowledgeBase findKb(long id) {
        List<KnowledgeBase> l = jdbc.query(KB_SQL + "WHERE k.id=?", (rs, i) -> mapKb(rs), id);
        return l.isEmpty() ? null : l.get(0);
    }
    public long insertKb(String name, Long deptId, String desc, String visibility) {
        return insert("INSERT INTO knowledge_bases(name,department_id,description,visibility) VALUES(?,?,?,?)",
                name, deptId, desc, visibility);
    }
    /** 知识库文档数/分块数聚合（一条 SQL，消 N+1）：kbId -> [docCount, chunkCount]。 */
    public Map<Long, long[]> kbCounts() {
        Map<Long, long[]> m = new HashMap<>();
        jdbc.query("SELECT k.id AS kb_id, COUNT(DISTINCT d.id) AS doc_count, COUNT(DISTINCT c.id) AS chunk_count " +
                        "FROM knowledge_bases k " +
                        "LEFT JOIN documents d ON d.kb_id = k.id " +
                        "LEFT JOIN chunks c ON c.kb_id = k.id " +
                        "GROUP BY k.id",
                rs -> { m.put(rs.getLong("kb_id"),
                        new long[]{rs.getLong("doc_count"), rs.getLong("chunk_count")}); });
        return m;
    }
    public int countKbs() { return jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_bases", Integer.class); }

    // ---------- 文档与分块 ----------
    private Document mapDoc(java.sql.ResultSet rs) throws java.sql.SQLException {
        long up = rs.getLong("uploader_id");
        boolean upNull = rs.wasNull();
        Timestamp ts = rs.getTimestamp("created_at");
        return new Document(rs.getLong("id"), rs.getLong("kb_id"), rs.getString("title"), rs.getString("file_name"),
                rs.getString("file_type"), rs.getLong("size_bytes"), rs.getString("status"), rs.getInt("progress"),
                rs.getInt("chunk_count"), upNull ? null : up, rs.getString("uploader_name"),
                rs.getString("error_message"), ts == null ? null : ts.toLocalDateTime());
    }
    /** 显式列：绝不带 content_bytes（原始文件字节只走 documentContent 单独查询）。 */
    private static final String DOC_SQL =
            "SELECT d.id, d.kb_id, d.title, d.file_name, d.file_type, d.size_bytes, d.status, d.progress, " +
            "d.chunk_count, d.uploader_id, d.error_message, d.created_at, d.updated_at, " +
            "u.display_name AS uploader_name, k.name AS kb_name FROM documents d " +
            "LEFT JOIN users u ON d.uploader_id=u.id LEFT JOIN knowledge_bases k ON d.kb_id=k.id ";
    public List<Map<String, Object>> listDocumentsRaw() {
        return jdbc.queryForList(DOC_SQL + "ORDER BY d.id DESC");
    }
    public Document findDocument(long id) {
        List<Document> l = jdbc.query(DOC_SQL + "WHERE d.id=?", (rs, i) -> mapDoc(rs), id);
        return l.isEmpty() ? null : l.get(0);
    }
    public boolean documentExists(long id) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM documents WHERE id=?", Integer.class, id);
        return n != null && n > 0;
    }
    public String kbNameOfDocument(long docId) {
        List<String> l = jdbc.query("SELECT k.name FROM documents d JOIN knowledge_bases k ON d.kb_id=k.id WHERE d.id=?",
                (rs, i) -> rs.getString(1), docId);
        return l.isEmpty() ? null : l.get(0);
    }
    public long insertDocument(long kbId, String title, String fileName, String fileType, long size,
                               Long uploaderId, byte[] content) {
        return insert("INSERT INTO documents(kb_id,title,file_name,file_type,size_bytes,status,progress,uploader_id,content_bytes) " +
                "VALUES(?,?,?,?,?,'QUEUED',0,?,?)", kbId, truncate(title, 255), truncate(fileName, 255),
                fileType, size, uploaderId, content);
    }
    public byte[] documentContent(long docId) {
        List<byte[]> l = jdbc.query("SELECT content_bytes FROM documents WHERE id=?", (rs, i) -> rs.getBytes(1), docId);
        return l.isEmpty() ? null : l.get(0);
    }
    public void updateDocumentStatus(long docId, String status, int progress, String error) {
        jdbc.update("UPDATE documents SET status=?, progress=?, error_message=?, updated_at=CURRENT_TIMESTAMP WHERE id=?",
                status, progress, truncate(error, 512), docId);
    }
    /**
     * 状态流转 CAS：仅当当前状态在 fromStatuses 内才更新，返回受影响行数。
     * 入库抢占（QUEUED→PARSING）、retry 防并发双跑（FAILED→QUEUED）都靠它保证只有一个执行者。
     */
    public int casDocumentStatus(long docId, List<String> fromStatuses, String status, int progress, String error) {
        String placeholders = fromStatuses.stream().map(s -> "?").collect(Collectors.joining(","));
        Object[] args = new Object[fromStatuses.size() + 4];
        args[0] = status; args[1] = progress; args[2] = truncate(error, 512); args[3] = docId;
        for (int i = 0; i < fromStatuses.size(); i++) args[4 + i] = fromStatuses.get(i);
        return jdbc.update("UPDATE documents SET status=?, progress=?, error_message=?, " +
                "updated_at=CURRENT_TIMESTAMP WHERE id=? AND status IN (" + placeholders + ")", args);
    }
    public int casDocumentDone(long docId, List<String> fromStatuses, int chunkCount) {
        String placeholders = fromStatuses.stream().map(s -> "?").collect(Collectors.joining(","));
        Object[] args = new Object[fromStatuses.size() + 2];
        args[0] = chunkCount; args[1] = docId;
        for (int i = 0; i < fromStatuses.size(); i++) args[2 + i] = fromStatuses.get(i);
        return jdbc.update("UPDATE documents SET status='DONE', progress=100, chunk_count=?, error_message=NULL, " +
                "updated_at=CURRENT_TIMESTAMP WHERE id=? AND status IN (" + placeholders + ")", args);
    }
    public void deleteDocument(long docId) {
        jdbc.update("DELETE FROM chunks WHERE document_id=?", docId);
        jdbc.update("DELETE FROM documents WHERE id=?", docId);
    }
    public int countDocuments() { return jdbc.queryForObject("SELECT COUNT(*) FROM documents", Integer.class); }
    public int countChunks() { return jdbc.queryForObject("SELECT COUNT(*) FROM chunks", Integer.class); }
    /** 单用户当日上传配额计数（since 为当日零点）。 */
    public int countUploadsSince(long userId, LocalDateTime since) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM documents WHERE uploader_id=? AND created_at >= ?",
                Integer.class, userId, Timestamp.valueOf(since));
        return n == null ? 0 : n;
    }

    public void deleteChunksByDocument(long docId) {
        jdbc.update("DELETE FROM chunks WHERE document_id=?", docId);
    }
    public long insertChunk(long docId, long kbId, Long deptId, int index, String section, String content,
                            int tokenCount, String embedding) {
        if (pgvectorEnabled) {
            // prod：同步写 pgvector 列（文本向量转 vector 字面量 cast），供 <=> 近邻召回
            String vectorLiteral = "[" + embedding + "]";
            return insert("INSERT INTO chunks(document_id,kb_id,department_id,chunk_index,section,content,token_count,embedding,embedding_vector) " +
                            "VALUES(?,?,?,?,?,?,?,?,CAST(? AS vector))",
                    docId, kbId, deptId, index, truncate(section, 255), content, tokenCount, embedding, vectorLiteral);
        }
        return insert("INSERT INTO chunks(document_id,kb_id,department_id,chunk_index,section,content,token_count,embedding) " +
                "VALUES(?,?,?,?,?,?,?,?)", docId, kbId, deptId, index, truncate(section, 255), content, tokenCount, embedding);
    }

    public record VectorHit(long chunkId, double distance) {}

    /**
     * pgvector 向量召回（prod）：余弦距离 <=> 排序，kb_id IN (有权知识库) 做权限过滤，
     * 越权分块不进候选。allowedKbIds 为空直接返回空。
     */
    public List<VectorHit> pgvectorSearch(Set<Long> allowedKbIds, float[] queryVector, int limit) {
        if (allowedKbIds == null || allowedKbIds.isEmpty()) return List.of();
        String placeholders = allowedKbIds.stream().map(id -> "?").collect(Collectors.joining(","));
        StringBuilder literal = new StringBuilder("[");
        for (int i = 0; i < queryVector.length; i++) {
            if (i > 0) literal.append(',');
            literal.append(String.format(java.util.Locale.ROOT, "%.6f", queryVector[i]));
        }
        literal.append(']');
        Object[] args = new Object[allowedKbIds.size() + 2];
        args[0] = literal.toString();
        int i = 1;
        for (Long kbId : allowedKbIds) args[i++] = kbId;
        args[i] = limit;
        return jdbc.query("SELECT id, embedding_vector <=> CAST(? AS vector) AS distance FROM chunks " +
                        "WHERE embedding_vector IS NOT NULL AND kb_id IN (" + placeholders + ") " +
                        "ORDER BY distance LIMIT ?",
                (rs, n) -> new VectorHit(rs.getLong("id"), rs.getDouble("distance")), args);
    }

    private static final String CHUNK_COLS =
            "id, document_id, kb_id, department_id, chunk_index, section, content, token_count, embedding";
    public List<Chunk> listChunksByDocument(long docId) {
        return jdbc.query("SELECT " + CHUNK_COLS + " FROM chunks WHERE document_id=? ORDER BY chunk_index",
                (rs, i) -> mapChunk(rs), docId);
    }
    public Chunk findChunk(long chunkId) {
        List<Chunk> l = jdbc.query("SELECT " + CHUNK_COLS + " FROM chunks WHERE id=?", (rs, i) -> mapChunk(rs), chunkId);
        return l.isEmpty() ? null : l.get(0);
    }
    public List<Chunk> listAllChunks() {
        return jdbc.query("SELECT " + CHUNK_COLS + " FROM chunks ORDER BY id", (rs, i) -> mapChunk(rs));
    }
    private Chunk mapChunk(java.sql.ResultSet rs) throws java.sql.SQLException {
        long dept = rs.getLong("department_id");
        boolean deptNull = rs.wasNull();
        return new Chunk(rs.getLong("id"), rs.getLong("document_id"), rs.getLong("kb_id"),
                deptNull ? null : dept, rs.getInt("chunk_index"), rs.getString("section"),
                rs.getString("content"), rs.getInt("token_count"), parseEmbedding(rs.getString("embedding")));
    }
    public static String formatEmbedding(float[] v) {
        StringBuilder sb = new StringBuilder(v.length * 8);
        for (int i = 0; i < v.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(java.util.Locale.ROOT, "%.6f", v[i]));
        }
        return sb.toString();
    }
    public static float[] parseEmbedding(String s) {
        if (s == null || s.isBlank()) return new float[0];
        String[] parts = s.split(",");
        float[] v = new float[parts.length];
        for (int i = 0; i < parts.length; i++) v[i] = Float.parseFloat(parts[i]);
        return v;
    }

    // ---------- 会话与消息 ----------
    public long insertSession(long userId, String title, LocalDateTime createdAt) {
        String t = truncate(title, 255);
        if (createdAt == null) return insert("INSERT INTO chat_sessions(user_id,title) VALUES(?,?)", userId, t);
        return insert("INSERT INTO chat_sessions(user_id,title,created_at) VALUES(?,?,?)",
                userId, t, Timestamp.valueOf(createdAt));
    }
    public ChatSession findSession(long id) {
        List<ChatSession> l = jdbc.query("SELECT id, user_id, title, created_at FROM chat_sessions WHERE id=?",
                (rs, i) -> new ChatSession(rs.getLong("id"), rs.getLong("user_id"), rs.getString("title"),
                        rs.getTimestamp("created_at").toLocalDateTime()), id);
        return l.isEmpty() ? null : l.get(0);
    }
    public List<Map<String, Object>> listSessions(long userId) {
        return jdbc.queryForList("SELECT s.id, s.title, s.created_at, COUNT(m.id) AS message_count " +
                "FROM chat_sessions s LEFT JOIN chat_messages m ON m.session_id=s.id " +
                "WHERE s.user_id=? GROUP BY s.id, s.title, s.created_at ORDER BY s.id DESC", userId);
    }
    public void deleteSession(long id) {
        jdbc.update("DELETE FROM chat_messages WHERE session_id=?", id);
        jdbc.update("DELETE FROM chat_sessions WHERE id=?", id);
    }
    public long insertMessage(long sessionId, long userId, String role, String content, String citationsJson,
                              boolean refused, Long kbId, int promptTokens, int completionTokens,
                              long latencyMs, boolean cached, LocalDateTime createdAt) {
        if (createdAt == null) {
            return insert("INSERT INTO chat_messages(session_id,user_id,role,content,citations,refused,kb_id," +
                            "prompt_tokens,completion_tokens,latency_ms,cached) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    sessionId, userId, role, content, citationsJson, refused, kbId,
                    promptTokens, completionTokens, latencyMs, cached);
        }
        return insert("INSERT INTO chat_messages(session_id,user_id,role,content,citations,refused,kb_id," +
                        "prompt_tokens,completion_tokens,latency_ms,cached,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                sessionId, userId, role, content, citationsJson, refused, kbId,
                promptTokens, completionTokens, latencyMs, cached, Timestamp.valueOf(createdAt));
    }
    public List<Map<String, Object>> listMessages(long sessionId) {
        return jdbc.queryForList("SELECT id, session_id, user_id, role, content, citations, refused, kb_id, " +
                "prompt_tokens, completion_tokens, latency_ms, cached, created_at " +
                "FROM chat_messages WHERE session_id=? ORDER BY id", sessionId);
    }
    public List<String> recentUserQuestions(long sessionId, int limit) {
        return jdbc.query("SELECT content FROM chat_messages WHERE session_id=? AND role='user' ORDER BY id DESC LIMIT ?",
                (rs, i) -> rs.getString(1), sessionId, limit);
    }

    // ---------- 用量 ----------
    public void insertUsage(long userId, Long kbId, int prompt, int completion, LocalDateTime createdAt) {
        if (createdAt == null) {
            jdbc.update("INSERT INTO usage_records(user_id,kb_id,prompt_tokens,completion_tokens,total_tokens) VALUES(?,?,?,?,?)",
                    userId, kbId, prompt, completion, prompt + completion);
        } else {
            jdbc.update("INSERT INTO usage_records(user_id,kb_id,prompt_tokens,completion_tokens,total_tokens,created_at) VALUES(?,?,?,?,?,?)",
                    userId, kbId, prompt, completion, prompt + completion, Timestamp.valueOf(createdAt));
        }
    }
    public long totalTokens() {
        Long v = jdbc.queryForObject("SELECT COALESCE(SUM(total_tokens),0) FROM usage_records", Long.class);
        return v == null ? 0 : v;
    }
    /** 区间用量（配额按自然月统计，from=当月1日零点，to=下月1日零点）。 */
    public Map<String, Object> usageOfUserBetween(long userId, LocalDateTime from, LocalDateTime to) {
        return jdbc.queryForMap("SELECT COALESCE(SUM(total_tokens),0) AS tokens, COUNT(*) AS questions " +
                        "FROM usage_records WHERE user_id=? AND created_at >= ? AND created_at < ?",
                userId, Timestamp.valueOf(from), Timestamp.valueOf(to));
    }
    public long tokensOfUserBetween(long userId, LocalDateTime from, LocalDateTime to) {
        Long v = jdbc.queryForObject("SELECT COALESCE(SUM(total_tokens),0) FROM usage_records " +
                        "WHERE user_id=? AND created_at >= ? AND created_at < ?",
                Long.class, userId, Timestamp.valueOf(from), Timestamp.valueOf(to));
        return v == null ? 0 : v;
    }
    public List<Map<String, Object>> tokensByKb() {
        return jdbc.queryForList("SELECT COALESCE(k.name,'未指定知识库') AS kb_name, SUM(u.total_tokens) AS tokens " +
                "FROM usage_records u LEFT JOIN knowledge_bases k ON u.kb_id=k.id GROUP BY k.name ORDER BY tokens DESC");
    }
    public List<Map<String, Object>> tokensByKbOfUser(long userId) {
        return jdbc.queryForList("SELECT COALESCE(k.name,'未指定知识库') AS kb_name, SUM(u.total_tokens) AS tokens " +
                "FROM usage_records u LEFT JOIN knowledge_bases k ON u.kb_id=k.id WHERE u.user_id=? GROUP BY k.name ORDER BY tokens DESC", userId);
    }

    // ---------- 看板统计 ----------
    public int countQuestions() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM chat_messages WHERE role='user'", Integer.class);
    }
    public int countTodayQuestions() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM chat_messages WHERE role='user' AND CAST(created_at AS DATE)=CURRENT_DATE", Integer.class);
    }
    public int countRefused() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM chat_messages WHERE role='assistant' AND refused=TRUE", Integer.class);
    }
    public int countAnswered() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM chat_messages WHERE role='assistant'", Integer.class);
    }
    public List<Map<String, Object>> questionsByDay() {
        return jdbc.queryForList("SELECT CAST(created_at AS DATE) AS d, COUNT(*) AS c FROM chat_messages " +
                "WHERE role='user' AND created_at >= CURRENT_TIMESTAMP - INTERVAL '13' DAY " +
                "GROUP BY CAST(created_at AS DATE) ORDER BY d");
    }
    public List<Map<String, Object>> topQuestions(int limit) {
        return jdbc.queryForList("SELECT content AS question, COUNT(*) AS c FROM chat_messages WHERE role='user' " +
                "GROUP BY content ORDER BY c DESC, question LIMIT ?", limit);
    }

    // ---------- MCP ----------
    public long insertApiKey(long userId, String name, String prefix, String hash, LocalDateTime expiresAt) {
        return insert("INSERT INTO mcp_api_keys(user_id,name,key_prefix,key_hash,expires_at) VALUES(?,?,?,?,?)",
                userId, truncate(name, 64), prefix, hash,
                expiresAt == null ? null : Timestamp.valueOf(expiresAt));
    }
    private static final String KEY_COLS =
            "id, user_id, name, key_prefix, key_hash, enabled, created_at, last_used_at, expires_at";
    public List<McpApiKey> listApiKeys(long userId) {
        return jdbc.query("SELECT " + KEY_COLS + " FROM mcp_api_keys WHERE user_id=? ORDER BY id DESC",
                (rs, i) -> mapKey(rs), userId);
    }
    /** 有效 key 查询：启用且未过期（expires_at 为空视为不过期，兼容旧数据）。 */
    public McpApiKey findApiKeyByHash(String hash) {
        List<McpApiKey> l = jdbc.query("SELECT " + KEY_COLS + " FROM mcp_api_keys WHERE key_hash=? AND enabled=TRUE " +
                        "AND (expires_at IS NULL OR expires_at > CURRENT_TIMESTAMP)",
                (rs, i) -> mapKey(rs), hash);
        return l.isEmpty() ? null : l.get(0);
    }
    /** 每用户有效 key 数（上限校验用）。 */
    public int countActiveApiKeys(long userId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM mcp_api_keys WHERE user_id=? AND enabled=TRUE " +
                        "AND (expires_at IS NULL OR expires_at > CURRENT_TIMESTAMP)",
                Integer.class, userId);
        return n == null ? 0 : n;
    }
    /** 改密/安全事件时吊销该用户全部 API Key。 */
    public int revokeAllApiKeys(long userId) {
        return jdbc.update("UPDATE mcp_api_keys SET enabled=FALSE WHERE user_id=? AND enabled=TRUE", userId);
    }
    /** last_used_at 节流写：距上次超过 60 秒才更新，避免每次调用都写库。 */
    public void touchApiKey(long id) {
        jdbc.update("UPDATE mcp_api_keys SET last_used_at=CURRENT_TIMESTAMP WHERE id=? " +
                "AND (last_used_at IS NULL OR last_used_at < CURRENT_TIMESTAMP - INTERVAL '60' SECOND)", id);
    }
    public int deleteApiKey(long id, long userId) {
        return jdbc.update("DELETE FROM mcp_api_keys WHERE id=? AND user_id=?", id, userId);
    }
    private McpApiKey mapKey(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp created = rs.getTimestamp("created_at");
        Timestamp used = rs.getTimestamp("last_used_at");
        Timestamp expires = rs.getTimestamp("expires_at");
        return new McpApiKey(rs.getLong("id"), rs.getLong("user_id"), rs.getString("name"),
                rs.getString("key_prefix"), rs.getString("key_hash"), rs.getBoolean("enabled"),
                created == null ? null : created.toLocalDateTime(),
                used == null ? null : used.toLocalDateTime(),
                expires == null ? null : expires.toLocalDateTime());
    }
    public void insertAudit(String tool, Long userId, String username, Long deptId, String status, long latencyMs, String detail) {
        jdbc.update("INSERT INTO mcp_audit(tool_name,user_id,username,department_id,status,latency_ms,detail) VALUES(?,?,?,?,?,?,?)",
                truncate(tool, 64), userId, truncate(username, 64), deptId, status, latencyMs, truncate(detail, 512));
    }
    public List<Map<String, Object>> listAudit(int limit) {
        return jdbc.queryForList("SELECT a.id, a.tool_name, a.user_id, a.username, a.department_id, a.status, " +
                "a.latency_ms, a.detail, a.created_at, d.name AS department_name FROM mcp_audit a " +
                "LEFT JOIN departments d ON a.department_id=d.id ORDER BY a.id DESC LIMIT ?", limit);
    }
    public int countAudit() { return jdbc.queryForObject("SELECT COUNT(*) FROM mcp_audit", Integer.class); }
    public Map<String, Long> auditCountByTool() {
        Map<String, Long> m = new HashMap<>();
        jdbc.query("SELECT tool_name, COUNT(*) AS c FROM mcp_audit GROUP BY tool_name",
                rs -> { m.put(rs.getString(1), rs.getLong(2)); });
        return m;
    }

    // ---------- 评估 ----------
    public long insertEvalCase(String q, String expectedTitle, String keywords, boolean shouldRefuse, String deptCode) {
        return insert("INSERT INTO eval_cases(question,expected_doc_title,expected_keywords,should_refuse,department_code) VALUES(?,?,?,?,?)",
                truncate(q, 512), truncate(expectedTitle, 255), truncate(keywords, 512), shouldRefuse, deptCode);
    }
    public List<EvalCase> listEvalCases() {
        return jdbc.query("SELECT id, question, expected_doc_title, expected_keywords, should_refuse, department_code " +
                        "FROM eval_cases ORDER BY id", (rs, i) -> new EvalCase(
                rs.getLong("id"), rs.getString("question"), rs.getString("expected_doc_title"),
                rs.getString("expected_keywords"), rs.getBoolean("should_refuse"), rs.getString("department_code")));
    }
    public long insertEvalRun(int total, int hitCount, double hitRate, double citationAcc, double refusalAcc,
                              double top1Accuracy, double mrr, double refusalPrecision, double refusalRecall,
                              String resultsJson) {
        return insert("INSERT INTO eval_runs(total,hit_count,hit_rate,citation_accuracy,refusal_accuracy," +
                        "top1_accuracy,mrr,refusal_precision,refusal_recall,results) VALUES(?,?,?,?,?,?,?,?,?,?)",
                total, hitCount, hitRate, citationAcc, refusalAcc,
                top1Accuracy, mrr, refusalPrecision, refusalRecall, resultsJson);
    }
    private static final String EVAL_RUN_COLS =
            "id, total, hit_count, hit_rate, citation_accuracy, refusal_accuracy, " +
            "top1_accuracy, mrr, refusal_precision, refusal_recall, results, created_at";
    public List<Map<String, Object>> listEvalRuns() {
        return jdbc.queryForList("SELECT " + EVAL_RUN_COLS + " FROM eval_runs ORDER BY id DESC LIMIT 20");
    }
    public Map<String, Object> findEvalRun(long id) {
        List<Map<String, Object>> l = jdbc.queryForList(
                "SELECT " + EVAL_RUN_COLS + " FROM eval_runs WHERE id=?", id);
        return l.isEmpty() ? null : l.get(0);
    }
}
