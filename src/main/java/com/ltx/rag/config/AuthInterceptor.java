package com.ltx.rag.config;

import com.ltx.rag.common.JwtUtil;
import com.ltx.rag.domain.Models;
import com.ltx.rag.repo.RagRepository;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;

/**
 * JWT 鉴权拦截器：校验签名/过期、jti 黑名单（登出吊销）、tokenVersion（改密/禁用失效）、账号启用状态。
 * 通过后把当前用户放入 request attribute，控制器经 {@link #currentUser} 取用。
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {
    public static final String ATTR_USER = "currentUser";
    public static final String ATTR_CLAIMS = "jwtClaims";

    private final RagRepository repo;
    private final String jwtSecret;

    public AuthInterceptor(RagRepository repo, String jwtSecret) {
        this.repo = repo;
        this.jwtSecret = jwtSecret;
    }

    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse resp, Object handler) throws IOException {
        String path = req.getRequestURI();
        if (path.equals("/api/auth/login") || path.equals("/api/auth/register") || path.equals("/api/health")
                || path.equals("/api/departments")) {
            return true;
        }
        String auth = req.getHeader("Authorization");
        JwtUtil.Claims claims = (auth != null && auth.startsWith("Bearer "))
                ? JwtUtil.parse(jwtSecret, auth.substring(7).trim()) : null;
        Models.User user = claims == null ? null : repo.findUserById(claims.userId());
        if (claims == null || user == null || !user.enabled()
                || user.tokenVersion() != claims.tokenVersion()
                || repo.isTokenRevoked(claims.jti())) {
            resp.setStatus(401);
            resp.setContentType("application/json;charset=UTF-8");
            resp.getWriter().write("{\"code\":401,\"message\":\"登录已失效，请重新登录\",\"data\":null}");
            return false;
        }
        req.setAttribute(ATTR_USER, user);
        req.setAttribute(ATTR_CLAIMS, claims);
        return true;
    }

    public static Models.User currentUser(HttpServletRequest req) {
        return (Models.User) req.getAttribute(ATTR_USER);
    }
    public static JwtUtil.Claims claims(HttpServletRequest req) {
        return (JwtUtil.Claims) req.getAttribute(ATTR_CLAIMS);
    }
}
