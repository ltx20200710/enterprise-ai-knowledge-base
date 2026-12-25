#!/usr/bin/env bash
# 本地一键启动：前端有变更时重构建 + 打包后端 + 单端口运行（默认 8082）
set -euo pipefail
cd "$(dirname "$0")"

for cmd in node npm mvn java; do
  if ! command -v "$cmd" >/dev/null 2>&1; then
    echo "缺少依赖命令：$cmd，请先安装（Node 20+ / Maven / JDK 17）" >&2
    exit 1
  fi
done

STATIC_INDEX="src/main/resources/static/index.html"
need_build=0
if [ ! -f "$STATIC_INDEX" ]; then
  need_build=1
elif [ -n "$(find frontend/src frontend/public frontend/index.html frontend/package.json \
    frontend/package-lock.json frontend/vite.config.ts -newer "$STATIC_INDEX" -print -quit 2>/dev/null)" ]; then
  need_build=1
fi

if [ "$need_build" -eq 1 ]; then
  echo "前端源码有变更，重新构建…"
  (cd frontend && npm ci --registry=https://registry.npmjs.org && npm run build)
else
  echo "前端产物已是最新，跳过构建（删除 $STATIC_INDEX 可强制重构建）"
fi

mvn -DskipTests package
java -jar target/enterprise-rag-1.0.0.jar
