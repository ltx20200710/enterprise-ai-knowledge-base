package com.ltx.rag;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 企业级 AI 知识库问答系统后端入口。local profile（默认）使用 H2 + 内存向量库零外部依赖运行；
 *  prod profile 使用 PostgreSQL+pgvector 与 Redis（见 application-prod.yml / docker-compose.yml）。 */
@SpringBootApplication
public class RagApplication {
    public static void main(String[] args) {
        SpringApplication.run(RagApplication.class, args);
    }
}
