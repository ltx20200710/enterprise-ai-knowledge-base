# 多阶段构建：Node 构建前端 → Maven 打包（含前端静态资源）→ JRE 运行（非 root 用户）
# 前端产物由 vite 输出到 ../src/main/resources/static（相对 frontend/），与本地构建一致。
FROM node:20-alpine AS frontend
WORKDIR /build/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci --registry=https://registry.npmjs.org
COPY frontend/index.html frontend/vite.config.ts frontend/vitest.config.ts frontend/eslint.config.js ./
COPY frontend/tsconfig.json frontend/tsconfig.app.json frontend/tsconfig.node.json ./
COPY frontend/public ./public
COPY frontend/src ./src
RUN npm run build

FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline -DskipTests || true
COPY src ./src
COPY --from=frontend /build/src/main/resources/static ./src/main/resources/static
RUN mvn -B -q -DskipTests package

FROM eclipse-temurin:17-jre
WORKDIR /app
RUN useradd -r -u 10001 rag
COPY --from=build /build/target/enterprise-rag-1.0.0.jar app.jar
USER rag
EXPOSE 8082
ENV SPRING_PROFILES_ACTIVE=prod SERVER_PORT=8082
ENTRYPOINT ["java", "-jar", "app.jar"]
