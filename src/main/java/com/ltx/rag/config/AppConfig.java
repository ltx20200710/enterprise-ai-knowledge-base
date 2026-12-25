package com.ltx.rag.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 应用级 Bean 与密钥策略：
 * - prod 未注入 JWT_SECRET 直接拒绝启动（fail-fast）；
 * - 非 prod 未注入时生成随机临时密钥并告警（无硬编码兜底密钥，重启后已签发 token 失效）；
 * - 各执行器均为有界线程池 + 有界队列 + 拒绝策略，防突发流量无界堆积线程/任务。
 */
@Configuration
public class AppConfig {
    private static final Logger log = LoggerFactory.getLogger(AppConfig.class);

    @Bean
    public PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(); }

    @Bean
    public TransactionTemplate transactionTemplate(PlatformTransactionManager txManager) {
        return new TransactionTemplate(txManager);
    }

    /** 文档异步流水线（解析→切分→向量化）执行器：有界队列，满时拒绝（调用方转 FAILED/429）。 */
    @Bean(destroyMethod = "shutdown")
    public ExecutorService ingestionExecutor() {
        return boundedPool("ingestion", 2, 4, 100);
    }

    /** SSE 流式推送执行器：有界，防长连接突发占满线程。 */
    @Bean(destroyMethod = "shutdown")
    public ExecutorService sseExecutor() {
        return boundedPool("sse", 4, 16, 100);
    }

    /** Agent/MCP 工具执行器：有界，队列满时由 ToolRegistry 转为「系统繁忙」。 */
    @Bean(destroyMethod = "shutdown")
    public ExecutorService toolExecutor() {
        return boundedPool("tool-exec", 4, 8, 100);
    }

    private ExecutorService boundedPool(String name, int core, int max, int queueCapacity) {
        return new ThreadPoolExecutor(core, max, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                r -> {
                    Thread t = new Thread(r, name);
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    @Bean
    public String jwtSecret(@Value("${rag.jwt-secret:}") String secret, Environment env) {
        boolean prod = Arrays.asList(env.getActiveProfiles()).contains("prod");
        if (secret == null || secret.isBlank()) {
            if (prod) throw new IllegalStateException("prod 环境必须通过环境变量 JWT_SECRET 注入 JWT 密钥");
            byte[] buf = new byte[32];
            new SecureRandom().nextBytes(buf);
            log.warn("未注入 JWT_SECRET，已生成随机临时密钥（仅限本地开发，重启后已签发 token 将失效）；"
                    + "生产环境请务必通过环境变量 JWT_SECRET 注入");
            return Base64.getEncoder().encodeToString(buf);
        }
        if (secret.length() < 32) throw new IllegalStateException("JWT_SECRET 长度至少 32 字符");
        return secret;
    }
}
