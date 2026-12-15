# 技术栈与环境要求

这份文档回答一个问题：装 GET 需要哪些技术、什么版本、什么环境。

版本号都取自仓库里的文件，每张表标了出处。文件里查不到的写「未给出」，不做推测。

- 怎么装、怎么配：见 [安装与使用](install-guide.md)。
- 装好之后怎么用：见 [GET 平台实践使用手册](user-guide.md)。
- 设计和实现细节：见 [README](../README.md)，接口约定见 [dev-contracts.md](dev-contracts.md)。

## 结论

- 宿主机只需要 Docker（带 Compose v2 和 BuildKit）。Java、Node、Python 都在镜像里构建和运行，宿主机不用装。
- 默认 5 个容器：`frontend`（Nginx）→ `backend`（Spring Boot）→ `executor`（Python），外加 `mysql` 和自定义 CLI 的沙箱 `cli-sandbox`。只有前端端口对宿主机发布，默认 `127.0.0.1:5673`。
- 要自己准备两样外部依赖：一个大模型网关（Anthropic 协议或 OpenAI 兼容协议），一个能查询的数据源（Doris / StarRocks / MySQL / ClickHouse / Hive，用 JDBC 连的 PostgreSQL / Oracle / SQL Server 等，或任意外部 MCP Server）。
- 首次构建要联网：基础镜像、Maven / npm / PyPI 依赖、BGE 向量模型，以及可选的 lark-cli 发布包。构建完成后，向量模型不再需要外网。

## 1. 整体结构

```
浏览器 ──► frontend  Nginx：静态页面 + /api 反向代理（默认 :5673）
              │
              ▼
           backend   Spring Boot（:8680）──► mysql（元数据库 get_ai）
              │  内部令牌     └──────────► JDBC 数据源（只读；SQL 由执行器经内部接口转来）
              ▼
           executor  FastAPI（:8690）──► 大模型网关 / 数据源（MCP）/ 向量库 / 消息通道
              │  Unix 套接字（共用卷 get-cli-sandbox）
              ▼
           cli-sandbox  自定义 CLI 的沙箱：只读根文件系统、单独的网络、资源上限
```

后端不直接访问模型，执行器不直接访问 MySQL。数据源一般由执行器访问；JDBC 数据源例外：执行器里的内置 SQL MCP Server 把 SQL 转给后端，由后端用 Java 的 JDBC 驱动执行。后端把一次问数需要的上下文放进请求，执行器流式返回事件，后端落库并推给浏览器。详见 README 的[「架构」](../README.md#架构)。

## 2. 各层技术与版本

### 2.1 总览

下表是每一层用的技术和版本。带 `:` 的是镜像名和标签。

| 层 | 技术 | 版本 | 出处 |
|---|---|---|---|
| 前端 | Vue 3 + Vite + TypeScript + Pinia + ECharts | 见 2.2 | `frontend/package.json` |
| 前端构建 | Node.js | `node:22-alpine` | `deploy/Dockerfile` |
| 反向代理 | Nginx | `nginx:1.28-alpine` | `deploy/Dockerfile`、`deploy/nginx.conf` |
| 后端 | Java + Spring Boot + MyBatis-Plus | Java 17，Spring Boot 3.2.5，MyBatis-Plus 3.5.5 | `backend/pom.xml` |
| 后端构建 | Maven | `maven:3.9-eclipse-temurin-17` | `deploy/Dockerfile` |
| 后端运行 | JRE | `eclipse-temurin:17-jre` | `deploy/Dockerfile` |
| 执行器 | Python + FastAPI + Uvicorn | `python:3.12-slim`，依赖见 2.4 | `deploy/Dockerfile`、`executor/requirements.txt` |
| 元数据库 | MySQL | `mysql:8.4` | `deploy/compose.yml` |
| 向量库（默认） | Milvus Lite（本地文件） | `milvus-lite>=2.4` | `executor/requirements.txt` |
| 向量库（可选） | 独立 Milvus（etcd + MinIO + standalone） | `milvusdb/milvus:v3.0.6` | `deploy/compose.milvus.yml` |
| 向量模型 | BGE `BAAI/bge-small-zh-v1.5`，512 维 | 构建时下载进执行器镜像 | `deploy/Dockerfile`、`.env.example` |
| 容器编排 | Docker Compose | 项目名 `get` | `deploy/compose.yml` |

三个应用镜像由同一个多阶段 `deploy/Dockerfile` 构建，镜像名是 `get-frontend:local`、`get-backend:local`、`get-executor:local`。

### 2.2 前端

前端是单页应用，构建产物是静态文件，由 Nginx 托管。

| 依赖 | 版本范围 | 用途 |
|---|---|---|
| `vue` | `^3.4.29` | 界面框架 |
| `vue-router` | `^4.3.3` | 路由 |
| `pinia` | `^2.1.7` | 状态管理 |
| `echarts` | `^5.5.0` | 图表 |
| `marked` | `^12.0.2` | Markdown 渲染 |
| `dompurify` | `^3.1.5` | 渲染前清洗 HTML |
| `lucide-vue-next` | `^0.400.0` | 图标 |
| `vite`（开发依赖） | `^5.3.1` | 构建工具 |
| `@vitejs/plugin-vue`（开发依赖） | `^5.0.5` | Vite 的 Vue 插件 |
| `typescript`（开发依赖） | `^5.4.5` | 类型 |
| `@types/dompurify`（开发依赖） | `^3.0.5` | 类型声明 |

注意两点：

- 版本写的是 `^` 范围。仓库里没有锁文件，Dockerfile 只拷贝 `package.json` 后执行 `npm install`，所以实际装到的版本在构建时才确定。
- 构建命令是 `npm run build`（即 `vite build`），在 `node:22-alpine` 里执行。

### 2.3 后端

后端是一个 Spring Boot 应用，打成 `get-backend.jar`，在 `eclipse-temurin:17-jre` 里运行。

| 项 | 值 | 出处 |
|---|---|---|
| Java | 17 | `backend/pom.xml` 的 `java.version` |
| Spring Boot | 3.2.5（`spring-boot-starter-parent`） | `backend/pom.xml` |
| Spring 模块 | `spring-boot-starter-web`、`-validation`、`-jdbc` | `backend/pom.xml` |
| MyBatis-Plus | 3.5.5（`mybatis-plus-spring-boot3-starter`） | `backend/pom.xml` |
| MySQL 驱动 | `mysql-connector-j`（运行时依赖，版本随 Spring Boot） | `backend/pom.xml` |
| JDBC 数据源驱动 | 内置 `postgresql` 42.6、`ojdbc11` 21.9、`mssql-jdbc` 12.4，加上面的 MySQL 驱动（版本都随 Spring Boot）。其他数据库的驱动由平台管理员上传到 `data/jdbc-drivers/`，每个驱动用单独的类加载器加载 | `backend/pom.xml`、`JdbcService.java` |
| 其他 | `spring-security-crypto`、`lombok` | `backend/pom.xml` |
| 服务端口 | 8680 | `backend/src/main/resources/application.yml` |
| 建表 | 每次启动执行 `db/schema.sql`（`spring.sql.init.mode: always`） | `application.yml` |
| 数据库连接池 | Hikari，最多 12 个连接 | `application.yml` |
| 上传限制 | 单个文件 100MB，单次请求 120MB | `application.yml` |
| JVM 参数 | 默认 `-Xms128m -Xmx384m -XX:+UseSerialGC`，由 `GET_JAVA_OPTS` 调整 | `deploy/Dockerfile`、`deploy/compose.yml` |
| Maven 依赖源 | 阿里云镜像 `https://maven.aliyun.com/repository/public` | `backend/.mvn-settings.xml` |

`schema.sql` 里有 50 条 `CREATE TABLE IF NOT EXISTS`，和 README 架构图写的 50 张表一致。

### 2.4 执行器

执行器是一个 FastAPI 应用，启动命令是 `python -m uvicorn app.main:app --host 0.0.0.0 --port 8690`。

`executor/requirements.txt` 里写的都是版本下限，不是锁定版本，实际版本在构建时确定。

| 依赖 | 版本要求 | 用途 |
|---|---|---|
| `fastapi` | `>=0.115` | Web 框架 |
| `uvicorn[standard]` | `>=0.30` | ASGI 服务 |
| `httpx` | `>=0.27` | HTTP 客户端，OpenAI 兼容协议的模型调用走它 |
| `pydantic` | `>=2.6` | 数据校验 |
| `anthropic` | `>=1.0` | Anthropic 官方 SDK，支持自定义地址的兼容网关 |
| `pymilvus` | `>=2.5` | 向量库客户端，独立 Milvus 和 Milvus Lite 共用 |
| `milvus-lite` | `>=2.4` | 本地文件形式的向量库 |
| `fastembed` | `>=0.5` | 本地 BGE 向量模型（ONNX，不需要 PyTorch） |
| `numpy` | 未限定 | 数值计算 |
| `jieba` | `>=0.42.1` | 中文分词 |
| `sqlglot` | `>=25` | SQL 解析、校验、改写（数据过滤 Harness） |
| `mcp` | `>=1.9` | MCP 客户端和内置 SQL MCP Server |
| `pymysql`、`cryptography` | `>=1.1`、`>=42` | Doris / StarRocks / MySQL 驱动（MySQL 协议） |
| `clickhouse-connect` | `>=0.7` | ClickHouse 驱动 |
| `pyhive`、`thrift`、`thrift_sasl`、`pure-sasl` | `>=0.7`、`>=0.16`、`>=0.4.3`、`>=0.6.2` | Hive 驱动 |
| `openpyxl`、`xlrd` | `>=3.1`、`>=2.0.1` | Excel 转 Markdown |
| `lark-oapi` | `>=1.3.0` | 飞书长连接收消息 |

下面这些不在 `requirements.txt` 里，由 `deploy/Dockerfile` 单独安装：

| 组件 | 版本 | 用途 |
|---|---|---|
| `libgomp1`、`curl` | 系统包，未限定 | 运行依赖和健康检查 |
| `matplotlib` | `>=3.8,<4` | 推送卡片里的图表图片（企业微信、钉钉用） |
| `fonts-wqy-microhei` | 系统包，未限定 | 图表图片里的中文字体 |
| BGE 模型 `BAAI/bge-small-zh-v1.5` | 构建时下载到 `/opt/models` | 向量模型 |
| `lark-cli` | 1.0.100，按架构核对 SHA-256 | 飞书官方命令行工具（可选，见 4.3） |

### 2.5 数据库和向量库

平台自己的数据分两处：元数据在 MySQL，向量在 Milvus。业务数据不进平台，留在你的数据源里。

| 组件 | 版本 | 存什么 | 数据落在哪 | 出处 |
|---|---|---|---|---|
| MySQL | `mysql:8.4` | 元数据库 `get_ai`：用户、空间、会话、指标、报表、规则、评测等 | Docker 卷 `get-mysql`（带项目名前缀后是 `get_get-mysql`） | `deploy/compose.yml` |
| Milvus Lite | `milvus-lite>=2.4` | 指标、数据表、Skill、记忆条目的向量，都在同一个集合里 | `data/milvus/get.db` | `.env.example`、`executor/app/config.py` |
| 独立 Milvus | `milvusdb/milvus:v3.0.6` | 同上 | Docker 卷 `get-milvus` | `deploy/compose.milvus.yml` |
| etcd（独立 Milvus 用） | `quay.io/coreos/etcd:v3.5.25` | Milvus 的元数据 | Docker 卷 `get-milvus-etcd` | `deploy/compose.milvus.yml` |
| MinIO（独立 Milvus 用） | `milvusdb/minio:RELEASE.2024-12-18T13-15-44Z` | Milvus 的对象存储 | Docker 卷 `get-milvus-minio` | `deploy/compose.milvus.yml` |

MySQL 的启动参数是按低内存配的：字符集 `utf8mb4`，排序规则 `utf8mb4_0900_ai_ci`，`innodb-buffer-pool-size` 默认 `96M`（`GET_MYSQL_BUFFER`），关闭 `performance-schema` 和 binlog，最多 80 个连接。数据量大了再调高缓冲池。

独立 Milvus 的版本可以用 `MILVUS_VERSION` 覆盖。这套编排取自 Milvus 官方定义，README 的[「已知边界」](../README.md#已知边界)写明配置校验通过，但没有实际拉起过。

### 2.6 反向代理

Nginx 同时做两件事：托管前端静态文件，把 `/api/` 转给后端。配置在 `deploy/nginx.conf`。

| 路径 | 去向 | 超时 | 说明 |
|---|---|---|---|
| `/api/sessions/{id}/stream` | `backend:8680` | 3600 秒 | 问数的事件流（SSE），关闭缓冲 |
| `/mcp`（请求头 `Accept` 含 `text/html`） | 前端页面 | — | 浏览器打开时是「数据源 · MCP」页面 |
| `/mcp`（其他请求） | `backend:8680/api/open/mcp` | 600 秒 | 对外 MCP 服务，关闭缓冲 |
| `/api/` | `backend:8680` | 600 秒 | 普通接口。总结、AI 登记指标、评测这类同步接口可能要 1~5 分钟 |
| `/assets/` | 静态文件 | — | 缓存 30 天 |
| `/` | 静态文件，找不到时回到 `index.html` | — | `Cache-Control: no-cache` |

其他设置：监听 80 端口，请求体上限 `120m`，开启 gzip，用 Docker 内置 DNS（`127.0.0.11`）解析后端地址。

### 2.7 容器编排

默认部署是 `deploy/compose.yml` 里的 5 个服务，重启策略都是 `unless-stopped`。

| 服务 | 镜像 | 容器内端口 | 对宿主机发布 | 挂载 | 健康检查 | 启动依赖 |
|---|---|---|---|---|---|---|
| `mysql` | `mysql:8.4` | 3306 | 不发布 | 卷 `get-mysql` | `mysqladmin ping` | — |
| `executor` | `get-executor:local` | 8690 | 不发布 | `data/` → `/data`；卷 `get-cli-sandbox` → `/cli-sandbox` | `curl http://127.0.0.1:8690/health` | — |
| `cli-sandbox` | `get-executor:local`（同一个镜像，启动命令不同） | 无（只听 Unix 套接字） | 不发布 | 卷 `get-cli-sandbox` → `/sandbox` | `curl --unix-socket /sandbox/run/cli.sock` | — |
| `backend` | `get-backend:local` | 8680 | 不发布 | `data/` → `/data` | 无 | `mysql`、`executor` 都健康后才启动 |
| `frontend` | `get-frontend:local` | 80 | `${GET_BIND:-127.0.0.1}:${GET_PORT:-5673}` | 无 | 无 | `backend` |

要点：

- 后端和执行器必须把 `data/` 挂到同一个路径（都是 `/data`）。CSV 产物和上传文件按绝对路径互相引用。
- 执行器和后端都配了 `host.docker.internal:host-gateway`（JDBC 数据源由后端连接）。数据源跑在宿主机上时，主机名填 `host.docker.internal`。
- `cli-sandbox` 根文件系统只读，`/tmp` 是 64MB 的 tmpfs；只保留 `CHOWN`、`DAC_OVERRIDE`、`FOWNER`、`KILL`、`SETGID`、`SETUID` 几项权限，开了 `no-new-privileges`；接在单独的 `cli` 网络上，能访问外网和宿主机，访问不到其他服务。每个自定义 CLI 用自己的 uid 运行。
- `GET_SECRET`、`GET_INTERNAL_TOKEN`、`GET_DB_PASSWORD` 三个变量没填时，Compose 直接报错不启动。

叠加 `deploy/compose.milvus.yml` 后多出 4 个服务：`milvus`、`milvus-etcd`、`milvus-minio`，以及只跑一次的 `milvus-volume-init`（把数据卷的属主改成 milvus 用户）。同时执行器的 `GET_MILVUS_URI` 被设成 `http://milvus:19530`，并等 Milvus 健康后才启动。

## 3. 运行环境要求

### 3.1 Docker

README 的要求是「Docker Desktop 或 Docker Engine + Compose v2」，没有给出最低版本号。从文件里能看出用到了这些特性，旧版本可能不支持：

| 用到的特性 | 在哪 | 意味着什么 |
|---|---|---|
| `docker compose` 子命令 | `scripts/get.sh` | 需要 Compose v2，不是旧的 `docker-compose` |
| `# syntax=docker/dockerfile:1`、`RUN --mount=type=cache` | `deploy/Dockerfile` | 需要 BuildKit |
| `host.docker.internal:host-gateway` | `deploy/compose.yml` | 需要支持 `host-gateway` 的 Docker Engine（最低版本文件里未给出，未核实） |
| `depends_on` 带 `condition`（`service_healthy`、`service_completed_successfully`） | 两个 Compose 文件 | 按 Compose 规范解析，用 Compose v2 |
| 顶层 `name: get` | `deploy/compose.yml` | 项目名固定为 `get`，所以卷名带 `get_` 前缀 |

`scripts/get.sh` 在 macOS 上会自动把 Docker Desktop 的命令行目录加进 `PATH`。

### 3.2 CPU、内存、磁盘

仓库里没有给出整机的最低内存和磁盘数字。下面只列文件里能查到的配置，方便自己估算。

| 项 | 文件里的值 | 出处 |
|---|---|---|
| 后端 JVM 堆 | 初始 128MB，上限 384MB（`GET_JAVA_OPTS`） | `.env.example`、`deploy/compose.yml` |
| MySQL 缓冲池 | 96MB（`GET_MYSQL_BUFFER`） | `.env.example`、`deploy/compose.yml` |
| 执行器 | 没有设内存上限；BGE 向量模型在进程内加载 | `deploy/compose.yml`、`executor/requirements.txt` |
| 容器资源限制 | `cli-sandbox` 限 512MB 内存（`GET_CLI_SANDBOX_MEM`）、1 核 CPU（`GET_CLI_SANDBOX_CPUS`）、256 个进程，单个进程虚拟内存 2048MB；其余 4 个服务没有设上限 | `deploy/compose.yml` |
| 独立 Milvus | 建议至少 4 核 8G 内存 | `deploy/compose.milvus.yml` 注释 |
| CPU 架构 | lark-cli 只有 `amd64`、`arm64` 两种包，其他架构跳过不装 | `deploy/Dockerfile` |
| 整机最低内存 | 未给出 | — |
| 磁盘 | 未给出 | — |

磁盘会被这几样东西占用：

- 镜像：6 个基础镜像，加上构建出的三个应用镜像（执行器镜像里带 BGE 模型和 Python 依赖）。
- 构建缓存：Maven 本地仓库放在 BuildKit 缓存里。
- Docker 卷 `get_get-mysql`：元数据库。
- Docker 卷 `get_get-cli-sandbox`：自定义 CLI 的家目录和程序副本。
- `data/` 目录：上传文件、CSV 产物、Milvus Lite、记忆文档、Skill、CLI 工具目录、上传的 JDBC 驱动。

### 3.3 端口

默认部署只对宿主机发布一个端口。

| 端口 | 谁在用 | 对宿主机 | 说明 |
|---|---|---|---|
| `GET_PORT`，默认 5673 | `frontend`（容器内 80） | 发布，绑定地址是 `GET_BIND`，默认 `127.0.0.1` | 浏览器入口，也是对外 MCP 服务 `/mcp` 的入口 |
| 8680 | `backend` | 不发布 | 只在 Compose 网络里访问 |
| 8690 | `executor` | 不发布 | 只在 Compose 网络里访问 |
| 3306 | `mysql` | 不发布 | 只在 Compose 网络里访问 |
| 19530 | `milvus`（可选） | 发布到 `127.0.0.1:19530` | 只有本机能访问 |
| 2379、9000、9001、9091 | etcd、MinIO、Milvus 健康检查（可选） | 不发布 | 只在 Compose 网络里访问 |

执行器要能主动连出去：大模型网关、数据源、消息通道的服务端。飞书收消息用的是长连接，由执行器主动发起，不需要公网入站地址。

### 3.4 需要联网拉取的东西

首次构建时要下载下表这些内容。「能否换源」一列写的是文件里已经留好的开关。

| 内容 | 默认来源 | 能否换源 | 失败的后果 |
|---|---|---|---|
| 基础镜像：`mysql:8.4`、`maven:3.9-eclipse-temurin-17`、`eclipse-temurin:17-jre`、`node:22-alpine`、`nginx:1.28-alpine`、`python:3.12-slim` | Docker 的默认镜像仓库 | 文件里没有开关，靠 Docker 自己的镜像加速配置 | 构建失败 |
| Dockerfile 语法前端 `docker/dockerfile:1` | Docker 的默认镜像仓库 | 同上 | 构建失败 |
| Maven 依赖 | 阿里云镜像（写在 `backend/.mvn-settings.xml`） | 改这个文件 | 后端构建失败 |
| npm 依赖 | `https://registry.npmjs.org` | `.env` 里设 `NPM_REGISTRY` | 前端构建失败 |
| Python 依赖 | `https://pypi.org/simple` | `.env` 里设 `PIP_INDEX_URL` | 执行器构建失败 |
| 系统包（`libgomp1`、`curl`、`fonts-wqy-microhei`） | `python:3.12-slim` 镜像自带的软件源 | 文件里没有开关 | 执行器构建失败 |
| BGE 向量模型 `BAAI/bge-small-zh-v1.5` | `https://huggingface.co` | `.env` 里设 `HF_ENDPOINT` | 执行器构建失败 |
| lark-cli 1.0.100 发布包 | `https://github.com/larksuite/cli/releases/download` | 构建参数 `LARK_CLI_BASE`；`LARK_CLI_VERSION` 设为空则不装 | 不影响构建，只是不安装，「CLI 工具」页显示「执行器里没有安装」 |
| 独立 Milvus 的三个镜像（可选） | Docker 的默认镜像仓库和 `quay.io` | `MILVUS_VERSION` 可改 Milvus 版本 | `milvus-up` 失败 |

`.env.example` 里给了三个国内镜像源的注释行，取消注释即可：`NPM_REGISTRY`、`PIP_INDEX_URL`、`HF_ENDPOINT`。

`LARK_CLI_BASE`、`LARK_CLI_VERSION` 是 Dockerfile 的构建参数，`deploy/compose.yml` 没有把它们从 `.env` 传进去。要改它们，得自己改 Compose 文件或直接用 `docker build --build-arg`，仓库里没有现成写法。

运行时要联网的只有外部依赖（见下一节）。向量模型已经在镜像里，默认配置下不需要外网。

## 4. 外部依赖

### 4.1 大模型网关（必需）

平台自己不带模型，要接一个模型网关。支持三种接口协议，对应 `.env` 的 `GET_LLM_API_TYPE` 和界面上「空间配置 → 模型管理」里的「接口协议」。

| `GET_LLM_API_TYPE` | 界面上的名字 | 协议 | 执行器怎么调 | Base URL 怎么填 |
|---|---|---|---|---|
| `anthropic` | Anthropic | Anthropic Messages（官方或兼容网关） | 官方 SDK，自己拼 `/v1/messages` | 填到域名为止，不带 `/v1` |
| `openai-completions` | OpenAI 兼容 | Chat Completions | `POST {base_url}/chat/completions` | 填到 `/v1` |
| `openai-responses` | OpenAI Responses | Responses | `POST {base_url}/responses` | 填到 `/v1` |

出处：`executor/app/llm.py`、`frontend/src/components/settings/ModelsSettings.vue`、`.env.example`。

对网关的要求，README 里能查到的有这些：

- 一轮问数有 3 次模型调用（意图识别、生成查询计划、分析建议）。
- 单次调用 240 秒没有响应会报「模型接口超时」，自动重试一次。
- 「结构化输出」和「拒答回退」是可选开关。前者要网关支持接口级 JSON Schema，后者只有 Anthropic 官方接口支持。不开也能用。

`.env` 里的默认模型只在第一个空间创建时读一次，之后在界面里维护。一个空间可以配多个 Provider、多个模型。

### 4.2 数据源（必需）

数据源在平台里就是 MCP Server。界面上的接入方式分两级：常见数据库选「直连数据库」，由 GET 自带的内置 SQL MCP Server 连库（填主机端口，或填 JDBC URL），不用另外部署；其他的选「通过 MCP Server 接入」，接外部 MCP Server。

| 数据源 | 接入方式 | 默认端口（界面预填） | 实测情况 |
|---|---|---|---|
| Apache Doris | 直连：内置 SQL MCP Server，MySQL 协议（`pymysql`） | 9030 | 已实测 |
| StarRocks | 直连：内置 SQL MCP Server，MySQL 协议（`pymysql`） | 9030 | 驱动和方言就位，未实测 |
| MySQL | 直连：内置 SQL MCP Server，MySQL 协议（`pymysql`） | 3306 | 驱动和方言就位，未实测 |
| ClickHouse | 直连：内置 SQL MCP Server（`clickhouse-connect`） | 8123 | 驱动和方言就位，未实测 |
| Hive | 直连：内置 SQL MCP Server（`pyhive`） | 10000 | 驱动和方言就位，未实测 |
| PostgreSQL、Oracle、SQL Server、MySQL 及兼容库 | 直连 · JDBC 连接：后端用内置的 JDBC 驱动连库，执行器里的内置 SQL MCP Server 经内部接口转发 SQL | 写在 JDBC URL 里 | PostgreSQL 16 已实测，其余未实测 |
| 达梦、人大金仓、IBM Db2、Trino 等 | 同上，驱动由平台管理员上传 | 写在 JDBC URL 里 | 未实测 |
| 其他 | 通过 MCP Server 接入：`stdio` / `streamable-http` / `sse`，用 `toolMap` 映射工具名和参数名 | — | — |

「实测情况」取自 README[「已知边界」](../README.md#已知边界)：五种数据库都通过内置 Server 接入，但只在 Doris 上做过实测；JDBC 方式只连 PostgreSQL 16 实测过。

补充几点：

- 内置 Server 的工具是 `list_databases`、`list_tables`、`describe_table`、`run_query`、`export_csv`、`sample_values`，本身只读。
- Doris / StarRocks 另有一个 `manage_mv`，只给「指标物化加速」用，只能管理名字以 `get_mv_` 开头的物化视图。要用物化加速，数据源账号需要有建物化视图的权限。
- 外部 MCP Server 如果没有导出工具，明细 CSV 由执行器取回后写出，上限 5000 行。
- JDBC 数据源的 SQL 在后端执行：只读事务、每次执行完回滚；只放行单条 SELECT / WITH / SHOW / DESCRIBE / EXPLAIN，写操作关键词和危险函数（如 `pg_read_file`、`xp_cmdshell`）直接拦下；URL 和连接属性里不允许写密码，也不允许加载类、读本地文件、写日志文件这类参数。连接按数据源缓存，最多 2 个空闲连接，空闲 5 分钟关掉。一次查询最多 10 万行、约 1600 万字符；导出走流式写 CSV，最多 200 万行。不提供 `manage_mv`。
- 数据源账号的权限决定平台能查到什么。平台自己还有一层数据过滤 Harness，见使用手册的[「数据过滤 Harness」](user-guide.md#63-数据过滤-harness)。

### 4.3 可选组件

下面这些不装也能问数，按需要再加。

| 组件 | 作用 | 怎么开 | 要准备什么 |
|---|---|---|---|
| 独立 Milvus | 替换本地文件形式的 Milvus Lite | `scripts/get.sh milvus-up` | 更多内存（建议至少 4 核 8G）；切换后要重建向量索引 |
| OpenAI 兼容的向量接口 | 替换镜像内置的 BGE 模型 | `GET_EMBEDDING_PROVIDER=openai`，再配 `GET_EMBEDDING_BASE_URL`、`GET_EMBEDDING_API_KEY` | 一个 embeddings 接口。后两个变量在 `deploy/compose.yml` 里有，`.env.example` 里没有列 |
| 飞书消息通道 | 推送结论和报表；在群里 @机器人 问数 | `.env` 的 `FEISHU_*`，或界面「消息通道」 | 飞书自建应用：开启机器人能力，事件订阅选长连接，开通发消息和收消息的权限 |
| 企业微信 / 钉钉 / Webhook 通道 | 推送结论、报表和指标卡片 | 界面「消息通道」 | 群机器人的 Webhook 地址（钉钉可加签） |
| 飞书 CLI（lark-cli） | 让外部 AI 通过对外 MCP 服务调用飞书命令 | 构建时自动下载；界面「数据源 · MCP → CLI 工具」登记 | 构建机能访问 GitHub，或另给下载地址 |
| 自定义 CLI | 在线写脚本、上传程序文件，或者用镜像里已有的程序 | 界面「数据源 · MCP → CLI 工具」登记；`.env` 的 `GET_CLI_CUSTOM` 是总开关，`GET_CLI_ALLOW` 限定能选哪些已有程序 | 都在 `cli-sandbox` 容器里运行，资源上限见 3.2 |
| 对外 MCP 服务 | 让别的 AI 调用 GET | 默认就有，地址是 `{GET_PUBLIC_URL}/mcp` | 在界面里建访问令牌；`GET_PUBLIC_URL` 配成对方能访问到的地址 |
| HTTPS 网关 | 对外提供服务时加在前面 | 自己准备 | 仓库里没有带 |

飞书开放平台一侧的具体配置（事件、权限名）见 README 的[「在飞书里问数」](../README.md#在飞书里问数)。推送卡片对客户端版本的要求见[「已知边界」](../README.md#已知边界)。

用长连接收群消息的只有飞书。后端另有一个免登录的入站 Webhook 接口（`/api/webhooks/{通道 id}/{令牌}`，地址里的令牌就是凭证）：外部系统 POST `{"text": "问题"}` 就能向这个空间提问，查完把结果推送到这个通道的群里。完整地址只发给能管理消息通道的人，通道卡片上只露出令牌前 4 位，旁边的按钮复制完整地址；地址前半段按 `GET_PUBLIC_URL` 拼。

## 5. 没有核实或文件里没写的

- 整机最低内存、磁盘大小：仓库里没有数字。
- Docker Engine、Compose 的最低版本号：只写了「Compose v2」。
- 独立 Milvus（`v3.0.6`）没有实际拉起过，README 已说明。
- 使用 `openai` 向量模型：`GET_EMBEDDING_MODEL`、`GET_EMBEDDING_DIM`、`GET_MILVUS_COLLECTION` 已经由 `deploy/compose.yml` 传进执行器，`.env.example` 和[安装文档 2.7](install-guide.md#27-向量库) 有说明；但没有接真实的 OpenAI 兼容向量接口实测过。
- StarRocks、MySQL、ClickHouse、Hive 四种数据源没有实测，README 已说明。
