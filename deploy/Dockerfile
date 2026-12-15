# syntax=docker/dockerfile:1
# GET 平台镜像（多阶段）：backend（Java）/ frontend（Nginx）/ executor（Python）
# 构建：docker compose --env-file .env -f deploy/compose.yml build

# ---------------------------------------------------------------- 后端
FROM maven:3.9-eclipse-temurin-17 AS backend-build
WORKDIR /build
COPY backend/pom.xml backend/.mvn-settings.xml ./
COPY backend/src ./src
# Maven 本地仓库放在 BuildKit 缓存里：第一次构建下载依赖，之后改代码重新构建不用再下
RUN --mount=type=cache,target=/root/.m2 mvn -B -ntp -q -s .mvn-settings.xml -DskipTests package

FROM eclipse-temurin:17-jre AS backend
WORKDIR /app
COPY --from=backend-build /build/target/get-backend.jar ./backend.jar
EXPOSE 8680
# 内存受限的机器也能跑：堆上限由 GET_JAVA_OPTS 调整
ENV GET_JAVA_OPTS="-Xms128m -Xmx384m -XX:+UseSerialGC"
ENTRYPOINT ["sh", "-c", "exec java $GET_JAVA_OPTS -jar backend.jar"]

# ---------------------------------------------------------------- 前端
FROM node:22-alpine AS frontend-build
WORKDIR /build
ARG NPM_REGISTRY=https://registry.npmjs.org
COPY frontend/package.json ./
RUN npm install --no-audit --no-fund --registry "$NPM_REGISTRY"
COPY frontend/ ./
RUN npm run build

FROM nginx:1.28-alpine AS frontend
COPY deploy/nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=frontend-build /build/dist /usr/share/nginx/html
EXPOSE 80

# ---------------------------------------------------------------- 执行器
FROM python:3.12-slim AS executor-deps
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1 PIP_DISABLE_PIP_VERSION_CHECK=1
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends libgomp1 curl \
    && rm -rf /var/lib/apt/lists/*
ARG PIP_INDEX_URL=https://pypi.org/simple
COPY executor/requirements.txt ./requirements.txt
RUN pip install --no-cache-dir -i "$PIP_INDEX_URL" -r requirements.txt
# 把 BGE 向量模型打进镜像，运行时不依赖外网（国内可传 --build-arg HF_ENDPOINT=https://hf-mirror.com）
ARG HF_ENDPOINT=https://huggingface.co
ENV GET_MODEL_DIR=/opt/models
RUN HF_ENDPOINT="$HF_ENDPOINT" python -c "from fastembed import TextEmbedding; m = TextEmbedding('BAAI/bge-small-zh-v1.5', cache_dir='/opt/models'); print(len(list(m.embed(['测试']))[0]))"

FROM executor-deps AS executor
# Milvus Lite 内嵌服务的 gRPC keepalive 日志（too_many_pings）没有实际影响，关掉免得刷屏
ENV GRPC_VERBOSITY=NONE
# 飞书官方命令行工具 lark-cli（「数据源 · MCP → CLI 工具」里的预置项）。版本固定，下载后核对 SHA-256（取自官方发布页的 checksums.txt）。
# 下载不到（构建机访问不了 GitHub）或校验不过都不会让构建失败，只是不安装，界面上显示「未安装」。
# 换下载地址：--build-arg LARK_CLI_BASE=…；不装：--build-arg LARK_CLI_VERSION=
ARG LARK_CLI_VERSION=1.0.100
ARG LARK_CLI_BASE=https://github.com/larksuite/cli/releases/download
ARG LARK_CLI_SHA256_AMD64=cd7363f731c9e5dd2becd909837922cffea8aad229d581a84eb13c6aa0ce6808
ARG LARK_CLI_SHA256_ARM64=166e95ffaec34f82123f50316480250329884c09e71a6f92313047e2c5c3fa5d
RUN set -eu; \
    if [ -z "$LARK_CLI_VERSION" ]; then echo "lark-cli: 未指定版本，跳过"; exit 0; fi; \
    arch="$(dpkg --print-architecture)"; \
    case "$arch" in amd64) sum="$LARK_CLI_SHA256_AMD64" ;; arm64) sum="$LARK_CLI_SHA256_ARM64" ;; *) echo "lark-cli: 不支持的架构 $arch，跳过"; exit 0 ;; esac; \
    f="lark-cli-${LARK_CLI_VERSION}-linux-${arch}.tar.gz"; \
    if curl -fsSL --retry 2 -m 300 -o "/tmp/$f" "${LARK_CLI_BASE}/v${LARK_CLI_VERSION}/$f"; then \
      if echo "$sum  /tmp/$f" | sha256sum -c -; then \
        tar -xzf "/tmp/$f" -C /usr/local/bin lark-cli; chmod 755 /usr/local/bin/lark-cli; lark-cli --version; \
      else echo "lark-cli: 校验和不符，未安装"; fi; \
    else echo "lark-cli: 下载失败，未安装"; fi; \
    rm -f "/tmp/$f"
# 推送卡片里的图表图片（企业微信 / 钉钉没有原生图表组件，只能发 PNG）：matplotlib + 文泉驿微米黑中文字体。
# 单独一层放在模型下载之后，改这里不会让前面的依赖和向量模型重新下载。
ARG PIP_INDEX_URL=https://pypi.org/simple
ENV MPLCONFIGDIR=/opt/mplconfig
RUN apt-get update && apt-get install -y --no-install-recommends fonts-wqy-microhei \
    && rm -rf /var/lib/apt/lists/* \
    && pip install --no-cache-dir -i "$PIP_INDEX_URL" "matplotlib>=3.8,<4" \
    && python -c "import matplotlib; matplotlib.use('Agg'); from matplotlib import font_manager as fm; print('cjk font:', [f.name for f in fm.fontManager.ttflist if 'WenQuanYi' in f.name][:1])"
COPY executor/app ./app
EXPOSE 8690
CMD ["python", "-m", "uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8690"]
