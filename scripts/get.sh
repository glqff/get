#!/usr/bin/env bash
# GET 平台启停脚本。用法：
#   scripts/get.sh up        构建并启动（首次需要几分钟）
#   scripts/get.sh down      停止并移除容器（数据保留在 data/ 与 get-mysql 卷里）
#   scripts/get.sh restart [服务名]
#   scripts/get.sh logs [服务名]
#   scripts/get.sh ps
#   scripts/get.sh milvus-up 叠加独立 Milvus 启动（服务器）
set -euo pipefail
cd "$(dirname "$0")/.."

# macOS 上 Docker Desktop 的命令行工具不一定在 PATH 里
if [ -d /Applications/Docker.app/Contents/Resources/bin ]; then
  export PATH="/Applications/Docker.app/Contents/Resources/bin:$PATH"
fi
if [ ! -f .env ]; then
  echo "没有找到 .env：请先 cp .env.example .env 并填写密钥" >&2
  exit 1
fi

BASE=(docker compose --env-file .env -f deploy/compose.yml)
MILVUS=(docker compose --env-file .env -f deploy/compose.yml -f deploy/compose.milvus.yml)

cmd="${1:-ps}"
shift || true
case "$cmd" in
  up)        "${BASE[@]}" up -d --build "$@" ;;
  down)      "${BASE[@]}" down "$@" ;;
  restart)   "${BASE[@]}" restart "$@" ;;
  logs)      "${BASE[@]}" logs -f --tail=200 "$@" ;;
  ps)        "${BASE[@]}" ps "$@" ;;
  build)     "${BASE[@]}" build "$@" ;;
  milvus-up) "${MILVUS[@]}" up -d --build "$@" ;;
  milvus-down) "${MILVUS[@]}" down "$@" ;;
  *) echo "未知命令：$cmd（可用：up / down / restart / logs / ps / build / milvus-up / milvus-down）" >&2; exit 1 ;;
esac
