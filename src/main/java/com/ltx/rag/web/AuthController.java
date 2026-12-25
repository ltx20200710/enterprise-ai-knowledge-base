package com.ltx.rag.web;

import com.ltx.rag.config.AuthInterceptor;
import com.ltx.rag.domain.Models.User;
import com.ltx.rag.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 认证接口：注册/登录/登出（jti 吊销）/当前用户/改密（旧 token 与 MCP Key 失效）。 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService auth;
    public AuthController(AuthService auth) { this.auth = auth; }

    /**
     * departmentId 为旧前端兼容字段：后端忽略（开放注册不自选部门，新用户仅公开库，
     * 由管理员分配部门），前端注册页改造后可移除。
     */
    public record RegisterReq(String username, String password, String displayName, Long departmentId) {}
    public record LoginReq(String username, String password) {}
    public record ChangePasswordReq(String oldPassword, String newPassword) {}

    @PostMapping("/register")
    public Api.Response<Map<String, Object>> register(HttpServletRequest http, @RequestBody RegisterReq req) {
        return Api.ok(auth.register(req.username(), req.password(), req.displayName(), clientIp(http)));
    }

    @PostMapping("/login")
    public Api.Response<Map<String, Object>> login(HttpServletRequest http, @RequestBody LoginReq req) {
        return Api.ok(auth.login(req.username(), req.password(), clientIp(http)));
    }

    @PostMapping("/logout")
    public Api.Response<Map<String, Object>> logout(HttpServletRequest req) {
        auth.logout(AuthInterceptor.claims(req));
        return Api.ok(Map.of("loggedOut", true));
    }

    @GetMapping("/me")
    public Api.Response<Map<String, Object>> me(HttpServletRequest req) {
        return Api.ok(AuthService.userView(AuthInterceptor.currentUser(req)));
    }

    @PostMapping("/change-password")
    public Api.Response<Map<String, Object>> changePassword(HttpServletRequest req, @RequestBody ChangePasswordReq body) {
        User user = AuthInterceptor.currentUser(req);
        return Api.ok(auth.changePassword(user, body.oldPassword(), body.newPassword()));
    }

    /** 客户端 IP 只取连接远端地址，不信任可伪造的 X-Forwarded-For。 */
    private String clientIp(HttpServletRequest req) {
        String ip = req.getRemoteAddr();
        return ip == null ? "unknown" : ip;
    }
}
