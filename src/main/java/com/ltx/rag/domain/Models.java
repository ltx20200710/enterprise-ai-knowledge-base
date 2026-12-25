package com.ltx.rag.domain;

import java.time.LocalDateTime;

/** 领域模型（与 db/schema.sql 一一对应）。角色：SYS_ADMIN 系统管理员 / DEPT_ADMIN 部门管理员 / EMPLOYEE 员工。 */
public final class Models {
    private Models() {}

    public record Department(long id, String name, String code, String description) {}

    public record User(long id, String username, String passwordHash, String displayName, String role,
                       Long departmentId, String departmentName, boolean enabled, int tokenVersion) {
        public boolean isSysAdmin() { return "SYS_ADMIN".equals(role); }
        public boolean isDeptAdmin() { return "DEPT_ADMIN".equals(role); }
        public boolean isAdmin() { return isSysAdmin() || isDeptAdmin(); }
    }

    public record KnowledgeBase(long id, String name, Long departmentId, String departmentName,
                                String description, String visibility) {
        public boolean isPublic() { return "PUBLIC".equals(visibility); }
    }

    public record Document(long id, long kbId, String title, String fileName, String fileType, long sizeBytes,
                           String status, int progress, int chunkCount, Long uploaderId, String uploaderName,
                           String errorMessage, LocalDateTime createdAt) {}

    public record Chunk(long id, long documentId, long kbId, Long departmentId, int chunkIndex,
                        String section, String content, int tokenCount, float[] embedding) {}

    public record ChatSession(long id, long userId, String title, LocalDateTime createdAt) {}

    public record Citation(long docId, String docTitle, String section, long chunkId, String snippet, double score) {}

    public record McpApiKey(long id, long userId, String name, String keyPrefix, String keyHash,
                            boolean enabled, LocalDateTime createdAt, LocalDateTime lastUsedAt,
                            LocalDateTime expiresAt) {}

    public record EvalCase(long id, String question, String expectedDocTitle, String expectedKeywords,
                           boolean shouldRefuse, String departmentCode) {}
}
