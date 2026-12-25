package com.ltx.rag.service;

import com.ltx.rag.common.BizException;
import com.ltx.rag.common.JwtUtil;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.repo.RagRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 认证服务：注册/登录（BCrypt、防账号枚举统一文案+dummy 哈希抹平时序）/登出吊销/改密失效旧 token。
 *
 * 安全口径：
 * - 开放注册不接受自选部门：新用户 department_id=NULL，仅能访问公司公开库，
 *   由系统管理员在用户管理中分配部门后才获得部门知识库权限（防自选部门绕过隔离）。
 * - 登录失败按 IP+账号计数锁定（5 次/5 分钟）；注册按 IP 限流。
 * - 改密同时吊销全部 MCP API Key。
 */
@Service
public class AuthService {
    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
    static final int LOGIN_FAIL_LIMIT = 5;
    static final long LOGIN_FAIL_WINDOW_MS = 5 * 60_000;
    static final int REGISTER_LIMIT_PER_HOUR = 20;

    private final RagRepository repo;
    private final PasswordEncoder encoder;
    private final String jwtSecret;
    private final RateLimiter rateLimiter;
    /** 用户不存在时也跑一次 BCrypt 校验，抹平「账号是否存在」的响应时序差。 */
    private final String dummyHash;

    public AuthService(RagRepository repo, PasswordEncoder encoder, String jwtSecret, RateLimiter rateLimiter) {
        this.repo = repo;
        this.encoder = encoder;
        this.jwtSecret = jwtSecret;
        this.rateLimiter = rateLimiter;
        this.dummyHash = encoder.encode(UUID.randomUUID().toString());
    }

    /**
     * 开放注册：不接受 departmentId（旧请求带该字段也忽略），新用户无部门、仅公开库可见。
     * 密码 8~72 位（72 为 BCrypt 有效长度上限），姓名 1~64 字。
     */
    public Map<String, Object> register(String username, String password, String displayName, String clientIp) {
        if (!rateLimiter.tryAcquire("register:ip:" + clientIp, REGISTER_LIMIT_PER_HOUR, 3_600_000)) {
            throw BizException.tooMany("注册过于频繁，请稍后再试");
        }
        if (username == null || !username.matches("[A-Za-z0-9_]{3,32}")) {
            throw BizException.badRequest("用户名需为 3~32 位字母、数字或下划线");
        }
        if (password == null || password.length() < 8 || password.length() > 72) {
            throw BizException.badRequest("密码需为 8~72 位");
        }
        if (displayName == null || displayName.isBlank()) throw BizException.badRequest("请填写姓名");
        if (displayName.strip().length() > 64) throw BizException.badRequest("姓名过长（上限 64 字）");
        if (repo.findUserByUsername(username) != null) throw BizException.conflict("用户名已存在");
        long id = repo.insertUser(username, encoder.encode(password), displayName.strip(), "EMPLOYEE", null);
        log.info("新用户注册 username={}（无部门，仅公开库，待管理员分配部门）", username);
        return tokenAndUser(repo.findUserById(id));
    }

    public Map<String, Object> login(String username, String password, String clientIp) {
        String name = username == null ? "" : username.strip();
        String failKey = "loginfail:" + clientIp + ":" + name.toLowerCase();
        if (rateLimiter.count(failKey, LOGIN_FAIL_WINDOW_MS) >= LOGIN_FAIL_LIMIT) {
            throw BizException.tooMany("登录失败次数过多，请 5 分钟后再试");
        }
        User user = name.isEmpty() ? null : repo.findUserByUsername(name);
        // 无论用户是否存在都执行一次 BCrypt 校验（不存在时校验 dummy 哈希），防时序枚举
        boolean passwordOk = encoder.matches(password == null ? "" : password,
                user == null ? dummyHash : user.passwordHash());
        // 防账号枚举：用户不存在/密码错误/账号禁用统一文案
        if (user == null || !passwordOk || !user.enabled()) {
            rateLimiter.record(failKey);
            throw BizException.unauthorized("用户名或密码错误");
        }
        rateLimiter.reset(failKey);
        repo.deleteExpiredRevokedTokens(); // 顺手清理过期吊销记录
        return tokenAndUser(user);
    }

    public void logout(JwtUtil.Claims claims) {
        if (claims != null && claims.jti() != null && !claims.jti().isBlank()) {
            repo.revokeToken(claims.jti(), claims.exp());
        }
    }

    public Map<String, Object> changePassword(User user, String oldPassword, String newPassword) {
        if (oldPassword == null || !encoder.matches(oldPassword, user.passwordHash())) {
            throw BizException.badRequest("原密码不正确");
        }
        if (newPassword == null || newPassword.length() < 8 || newPassword.length() > 72) {
            throw BizException.badRequest("新密码需为 8~72 位");
        }
        if (encoder.matches(newPassword, user.passwordHash())) {
            throw BizException.badRequest("新密码不能与原密码相同");
        }
        repo.updatePassword(user.id(), encoder.encode(newPassword)); // tokenVersion+1，旧 token 全部失效
        int revoked = repo.revokeAllApiKeys(user.id());             // 改密吊销全部 MCP API Key
        if (revoked > 0) log.info("用户改密，已吊销其 {} 个 MCP API Key userId={}", revoked, user.id());
        return tokenAndUser(repo.findUserById(user.id()));
    }

    public Map<String, Object> tokenAndUser(User user) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("token", JwtUtil.issue(jwtSecret, user.id(), user.username(), user.role(), user.tokenVersion()));
        m.put("user", userView(user));
        return m;
    }

    public static Map<String, Object> userView(User u) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", u.id());
        m.put("username", u.username());
        m.put("displayName", u.displayName());
        m.put("role", u.role());
        m.put("departmentId", u.departmentId());
        m.put("departmentName", u.departmentName());
        return m;
    }
}
