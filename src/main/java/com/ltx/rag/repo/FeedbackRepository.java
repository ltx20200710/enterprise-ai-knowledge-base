package com.ltx.rag.repo;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

/**
 * 回答反馈数据访问层（按领域拆分，避免继续膨胀 RagRepository）：
 * 负责点赞/点踩记录的读写、消息归属查询与晋升评估集状态更新。
 */
@Repository
public class FeedbackRepository {
    private final JdbcTemplate jdbc;

    public FeedbackRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Map<String, Object> findAssistantMessage(long messageId) {
        List<Map<String, Object>> list = jdbc.queryForList(
                "SELECT m.id, m.session_id, m.user_id, m.role, m.content, m.refused " +
                        "FROM chat_messages m WHERE m.id=?",
                messageId);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 查找紧邻该助手回复的上一条用户提问，供管理员审核反馈与一键晋升为评估用例。 */
    public String findPrecedingUserQuestion(long sessionId, long assistantMessageId) {
        List<String> list = jdbc.queryForList(
                "SELECT content FROM chat_messages WHERE session_id=? AND id < ? AND role='user' " +
                        "ORDER BY id DESC LIMIT 1",
                String.class, sessionId, assistantMessageId);
        return list.isEmpty() ? "" : list.get(0);
    }

    /** 新增或更新同一用户对同一条回答的反馈（幂等 upsert，防重复提交报错）。 */
    public long upsertFeedback(long messageId, long sessionId, long userId, String rating, String comment) {
        String safeComment = comment == null ? null
                : (comment.length() > 512 ? comment.substring(0, 512) : comment);
        List<Long> existing = jdbc.queryForList(
                "SELECT id FROM answer_feedback WHERE message_id=? AND user_id=?",
                Long.class, messageId, userId);
        if (!existing.isEmpty()) {
            jdbc.update("UPDATE answer_feedback SET rating=?, comment=?, status='OPEN' WHERE id=?",
                    rating, safeComment, existing.get(0));
            return existing.get(0);
        }
        GeneratedKeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO answer_feedback(message_id,session_id,user_id,rating,comment,status) VALUES(?,?,?,?,?,'OPEN')",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, messageId);
            ps.setLong(2, sessionId);
            ps.setLong(3, userId);
            ps.setString(4, rating);
            ps.setString(5, safeComment);
            return ps;
        }, kh);
        return ((Number) kh.getKeyList().get(0).get("id")).longValue();
    }

    public List<Map<String, Object>> listFeedback(String rating, String status, int limit) {
        StringBuilder sql = new StringBuilder(
                "SELECT f.id, f.message_id, f.session_id, f.user_id, u.username, d.code AS dept_code, " +
                        "f.rating, f.comment, f.status, f.created_at, m.content AS answer " +
                        "FROM answer_feedback f " +
                        "LEFT JOIN users u ON f.user_id = u.id " +
                        "LEFT JOIN departments d ON u.department_id = d.id " +
                        "LEFT JOIN chat_messages m ON f.message_id = m.id WHERE 1=1 ");
        java.util.ArrayList<Object> args = new java.util.ArrayList<>();
        if (rating != null && !rating.isBlank()) {
            sql.append("AND f.rating=? ");
            args.add(rating.toUpperCase());
        }
        if (status != null && !status.isBlank()) {
            sql.append("AND f.status=? ");
            args.add(status.toUpperCase());
        }
        sql.append("ORDER BY f.id DESC LIMIT ?");
        args.add(limit);
        return jdbc.queryForList(sql.toString(), args.toArray());
    }

    public Map<String, Object> findFeedback(long id) {
        List<Map<String, Object>> list = jdbc.queryForList(
                "SELECT f.id, f.message_id, f.session_id, f.user_id, d.code AS dept_code, " +
                        "f.rating, f.comment, f.status " +
                        "FROM answer_feedback f " +
                        "LEFT JOIN users u ON f.user_id = u.id " +
                        "LEFT JOIN departments d ON u.department_id = d.id " +
                        "WHERE f.id=?",
                id);
        return list.isEmpty() ? null : list.get(0);
    }

    public void updateStatus(long id, String status) {
        jdbc.update("UPDATE answer_feedback SET status=? WHERE id=?", status, id);
    }

    public Map<String, Long> countByRating() {
        Map<String, Long> map = new java.util.LinkedHashMap<>();
        jdbc.query("SELECT rating, COUNT(*) AS c FROM answer_feedback GROUP BY rating",
                rs -> { map.put(rs.getString("rating"), rs.getLong("c")); });
        return map;
    }
}
