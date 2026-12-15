# 安装与使用

这份文档讲怎么从零把 GET 跑起来，一直到问出第一个问题。之后是升级、备份、服务器部署、排查和卸载。

- 需要什么环境、什么版本：见 [技术栈与环境要求](tech-stack.md)。
- 跑起来之后各个模块怎么用：见 [GET 平台实践使用手册](user-guide.md)。
- 文中的命令都来自 README、`scripts/get.sh` 和 `deploy/compose.yml`，在项目根目录执行。README 没有给出命令的地方，这里只说明要做什么，不另编命令。

## 最短路径

```bash
cp .env.example .env
```

填好 `.env` 里的三个密钥（`GET_SECRET`、`GET_INTERNAL_TOKEN`、`GET_DB_PASSWORD`）、默认大模型和默认数据源，然后：

```bash
scripts/get.sh up
```

首次构建要几分钟。起来之后打开 <http://localhost:5673>，登录或注册第一个账号，在「数据源 · MCP」里测试连接、同步表结构，就可以到「智能问数」提问了。

下面是每一步的细节。

## 1. 准备环境

开始前确认这几样：

| 要准备的 | 说明 |
|---|---|
| Docker | Docker Desktop，或 Docker Engine + Compose v2。宿主机不需要装 Java、Node、Python |
| 网络 | 首次构建要拉镜像、依赖和向量模型。清单和换源办法见[技术栈文档 3.4](tech-stack.md#34-需要联网拉取的东西) |
| 大模型网关 | 一个地址和密钥，Anthropic 协议或 OpenAI 兼容协议都行 |
| 数据源 | 类型、主机、端口、账号、默认数据库。支持的类型见[技术栈文档 4.2](tech-stack.md#42-数据源必需) |
| 端口 | 宿主机的 5673 没被占用。被占用就改 `GET_PORT` |

内存和磁盘的最低要求仓库里没有给出，能查到的配置见[技术栈文档 3.2](tech-stack.md#32-cpu内存磁盘)。

## 2. 配置 `.env`

先复制模板：

```bash
cp .env.example .env
```

`.env` 里有密钥，不要提交到代码仓库。`.gitignore` 和 `.dockerignore` 已经把它排除了。

下面按 `.env.example` 的顺序逐项说明。「默认值」一列写的是模板里的值；模板里留空的写「空」。

### 2.1 默认大模型

这一组只在第一个空间创建时读取一次，之后在界面「空间配置 → 模型管理」里维护。之后再改 `.env` 不会生效。

| 变量 | 做什么 | 默认值 | 什么时候要改 |
|---|---|---|---|
| `GET_LLM_BASE_URL` | 模型网关地址 | `https://api.anthropic.com` | 用兼容网关或别的厂商时改。Anthropic 协议填到域名为止，不带 `/v1`；OpenAI 兼容填到 `/v1` |
| `GET_LLM_API_KEY` | 模型网关的密钥 | 空 | 想让第一个空间自带模型就填 |
| `GET_LLM_MODEL` | 默认模型的 ID | `claude-opus-5-5` | 网关上的模型名不一样时改 |
| `GET_LLM_API_TYPE` | 接口协议 | `anthropic` | 可选 `anthropic`、`openai-completions`、`openai-responses` |

地址和密钥只要有一个是空的，第一个空间就不会自动创建模型，要进界面手动添加（见 4.2）。

### 2.2 默认消息通道（飞书）

整组可以留空，之后在界面「消息通道」里配飞书、企业微信、钉钉或 Webhook。同样只在第一个空间创建时读取一次。

| 变量 | 做什么 | 默认值 | 什么时候要改 |
|---|---|---|---|
| `FEISHU_APP_ID` | 飞书自建应用的 App ID | 空 | 想让第一个空间自带飞书通道就填。留空则不创建 |
| `FEISHU_APP_SECRET` | 飞书自建应用的 App Secret | 空 | 同上 |
| `FEISHU_DEFAULT_CHAT_ID` | 默认群的 chat_id | 空 | 推送时没指定会话就发到这个群 |

### 2.3 平台密钥（必填）

三个都没有默认值。缺任何一个，Compose 会直接报错不启动，例如「请先在 .env 中设置 GET_SECRET」。

| 变量 | 做什么 | 默认值 | 什么时候要改 |
|---|---|---|---|
| `GET_SECRET` | 签发登录令牌；加密界面里保存的数据源、模型、通道密钥 | 空 | 首次部署时填一个随机串。之后不要改：改了以后，已保存的密钥需要重新填写 |
| `GET_INTERNAL_TOKEN` | 后端和执行器互相调用时用的内部令牌 | 空 | 首次部署时填一个随机串 |
| `GET_DB_PASSWORD` | 元数据库（MySQL `get_ai`）的 root 密码 | 空 | 首次部署时填 |

模板建议用随机串：

```bash
openssl rand -hex 24
```

### 2.4 初始管理员（可选）

| 变量 | 做什么 | 默认值 | 什么时候要改 |
|---|---|---|---|
| `GET_ADMIN_USERNAME` | 初始管理员的用户名 | 空 | 想在启动时就建好管理员时填。要求 3~32 位、字母开头 |
| `GET_ADMIN_PASSWORD` | 初始管理员的密码 | 空 | 同上。至少 6 位 |
| `GET_ADMIN_NAME` | 初始管理员的显示名 | `管理员` | 想换显示名时改 |

规则：

- 库里还没有任何用户、并且用户名和密码都填了，启动时才会创建。用户名或密码不符合要求时跳过，后端日志里有一条警告。
- 两项留空时，第一个在页面上注册的用户成为系统管理员。
- 管理员创建后，这里的值不再起作用。

初始密码写在 `.env` 里，第一次登录后到导航栏底部的头像菜单 →「修改密码」改掉（新密码 6~64 位）。改完以后 `.env` 里的值不再起作用，可以清掉。

### 2.5 访问地址

| 变量 | 做什么 | 默认值 | 什么时候要改 |
|---|---|---|---|
| `GET_BIND` | 前端端口绑定到宿主机的哪个地址 | `127.0.0.1` | 默认只有本机能访问。服务器上对外提供服务时改成 `0.0.0.0` |
| `GET_PORT` | 前端端口 | `5673` | 端口被占用时改 |
| `GET_PUBLIC_URL` | 平台对外的访问地址 | `http://localhost:5673` | 推送消息里的链接、对外 MCP 服务的地址都用它。别人要能点开，就改成对方能访问到的地址 |

### 2.6 默认数据源

这一组也只在第一个空间创建时读取一次，之后在界面「数据源 · MCP」里维护。

| 变量 | 做什么 | 默认值 | 什么时候要改 |
|---|---|---|---|
| `GET_SEED_DS_TYPE` | 数据源类型 | `doris` | 可选 `doris`、`starrocks`、`mysql`、`clickhouse`、`hive` |
| `GET_SEED_DS_NAME` | 数据源在界面上的名称 | 空 | 留空时名称是类型名大写加「数据源」，例如「DORIS 数据源」 |
| `GET_SEED_DS_HOST` | 主机 | 空 | 留空则不创建默认数据源。数据源在宿主机上时填 `host.docker.internal` |
| `GET_SEED_DS_PORT` | 端口 | `9030` | 按数据源类型改 |
| `GET_SEED_DS_USER` | 账号 | `root` | 按实际账号改 |
| `GET_SEED_DS_PASSWORD` | 密码 | 空 | 按实际密码填 |
| `GET_SEED_DS_DATABASE` | 默认数据库 | 空 | 填要问数的库 |

默认数据源是直连的（界面上的接入方式是「直连数据库」，由内置 SQL MCP Server 连库）。要通过外部 MCP Server 接入，启动后在界面里添加。

### 2.7 向量库

| 变量 | 做什么 | 默认值 | 什么时候要改 |
|---|---|---|---|
| `GET_MILVUS_URI` | 向量库地址 | 空 | 留空用 Milvus Lite（`data/milvus/get.db`）。接自己已有的独立 Milvus 时填 `http://host:19530`。用 `scripts/get.sh milvus-up` 时不用填，会自动设置 |
| `GET_MILVUS_TOKEN` | 独立 Milvus 的访问令牌 | 空 | Milvus 开了鉴权时填 |
| `GET_EMBEDDING_PROVIDER` | 向量模型 | `bge` | `bge` 是镜像内置的 `BAAI/bge-small-zh-v1.5`（512 维，不需要外网）。`openai` 是 OpenAI 兼容的 embeddings 接口 |
| `GET_EMBEDDING_BASE_URL`、`GET_EMBEDDING_API_KEY` | `openai` 向量接口的地址和密钥 | 空 | 用 `openai` 时填 |
| `GET_EMBEDDING_MODEL` | 向量模型名 | `BAAI/bge-small-zh-v1.5` | 用 `openai` 时填接口那边的模型名 |
| `GET_EMBEDDING_DIM` | 向量维度 | `512` | 必须和模型实际输出的维度一致 |
| `GET_MILVUS_COLLECTION` | 向量库里的集合名 | `get_knowledge` | 换了模型或维度时一起换一个新名字（旧集合的维度已经定死） |

这几项在 `.env.example` 里是注释掉的，用到时去掉注释再填。换向量模型的顺序：改 `.env` 里的模型、维度和集合名 → `scripts/get.sh up` 重建执行器 → 「空间配置 → 模型管理」底部看向量模型和维度对不对 → 按 [7.1](#71-独立-milvus) 末尾的办法重建全部索引。

### 2.8 资源

| 变量 | 做什么 | 默认值 | 什么时候要改 |
|---|---|---|---|
| `GET_JAVA_OPTS` | 后端的 JVM 参数 | `-Xms128m -Xmx384m -XX:+UseSerialGC` | 后端内存不够时调高 `-Xmx` |
| `GET_MYSQL_BUFFER` | 元数据库的 InnoDB 缓冲池大小 | `96M` | 数据量大了再调高 |

### 2.9 构建镜像时的镜像源

模板里这三行是注释掉的。国内网络取消注释即可，只影响构建。

| 变量 | 做什么 | 不设时 | 模板里的值 |
|---|---|---|---|
| `NPM_REGISTRY` | 前端依赖的 npm 源 | `https://registry.npmjs.org` | `https://registry.npmmirror.com` |
| `PIP_INDEX_URL` | 执行器依赖的 PyPI 源 | `https://pypi.org/simple` | `https://pypi.tuna.tsinghua.edu.cn/simple` |
| `HF_ENDPOINT` | 下载 BGE 向量模型的 Hugging Face 源 | `https://huggingface.co` | `https://hf-mirror.com` |

后端的 Maven 依赖固定走阿里云镜像，写在 `backend/.mvn-settings.xml` 里，不通过 `.env` 配。

### 2.10 时区

| 变量 | 做什么 | 默认值 | 什么时候要改 |
|---|---|---|---|
| `GET_TIMEZONE` | 平台时区 | `Asia/Shanghai` | 使用者不在这个时区时改 |

它决定「今天」「最近 N 天」怎么算，以及界面上显示的时间。四个容器（mysql、executor、cli-sandbox、backend）的 `TZ` 也由它设置，所以各类定时都按这个时区的时钟触发。详见使用手册的[「平台里的时间」](user-guide.md#12-平台里的时间)。

### 2.11 CLI 工具

| 变量 | 做什么 | 默认值 | 什么时候要改 |
|---|---|---|---|
| `GET_CLI_CUSTOM` | 允不允许登记自定义 CLI（在线写的脚本、上传的程序、镜像里已有的程序） | `on` | 不想让使用者登记自己的程序时设成 `off`，只留飞书 CLI |
| `GET_CLI_ALLOW` | 「镜像里已有的程序」能选哪些。写程序名，逗号分隔 | 注释掉（不限） | 想限定只能用某几个程序时填。在线写的脚本和上传的程序不受它限制 |
| `GET_CLI_SANDBOX_MEM` | 沙箱容器的内存上限 | `512m` | 自定义 CLI 跑的任务大、内存不够时调高 |
| `GET_CLI_SANDBOX_CPUS` | 沙箱容器能用几个 CPU | `1` | 同上 |
| `GET_CLI_SANDBOX_PARALLEL` | 沙箱里同时最多跑几条命令 | `4` | 调用多、要排队时调高 |
| `GET_CLI_SANDBOX_PROC_MEM_MB` | 单个进程的虚拟内存上限（MB） | `2048` | 程序一启动就报内存不足（比如 Java 程序）时调高 |

自定义 CLI 在单独的 `cli-sandbox` 容器里运行。它和执行器用同一个镜像，不用额外构建。这个容器的根文件系统只读，去掉了大部分 Linux 权限，接在单独的 `cli` 网络上：能访问外网和宿主机，访问不到后端、MySQL 和执行器。执行器通过两者共用的 Docker 卷 `get_get-cli-sandbox` 里的 Unix 套接字把命令交给它；每个工具的家目录也在这个卷里。上传的程序文件先存在 `data/cli/<空间>/_programs/`，第一次运行时转交给沙箱。

### 2.12 模板里没有、但 Compose 会读的变量

下面这些在 `deploy/compose.yml` 或 `deploy/compose.milvus.yml` 里有，`.env.example` 没有列。需要时自己加到 `.env`。

| 变量 | 做什么 | 不设时 | 出处 |
|---|---|---|---|
| `GET_ADMIN_EMAIL` | 初始管理员的邮箱 | 空，这时用「用户名@get.local」 | `deploy/compose.yml`、后端 `AdminSeeder` |
| `MILVUS_VERSION` | 独立 Milvus 的镜像版本 | `v3.0.6` | `deploy/compose.milvus.yml` |
| `MILVUS_MINIO_ACCESS_KEY`、`MILVUS_MINIO_SECRET_KEY` | 独立 Milvus 用的 MinIO 账号和密钥 | MinIO 的出厂默认值 | `deploy/compose.milvus.yml` |

## 3. 启动

```bash
scripts/get.sh up
```

它等价于 `docker compose --env-file .env -f deploy/compose.yml up -d --build`。首次构建要几分钟：后端下载 Maven 依赖，执行器镜像里要下载 BGE 向量模型。

启动顺序是 `mysql`、`executor`、`cli-sandbox` 先起，`mysql` 和 `executor` 都通过健康检查后 `backend` 才启动，最后是 `frontend`。`cli-sandbox` 是自定义 CLI 的沙箱，和执行器用同一个镜像。

看状态：

```bash
scripts/get.sh ps
```

看日志（服务名可以是 `backend`、`executor`、`cli-sandbox`、`frontend`、`mysql`）：

```bash
scripts/get.sh logs backend
```

停止：

```bash
scripts/get.sh down
```

`down` 只移除容器。数据在 `data/` 目录和 Docker 卷 `get_get-mysql`、`get_get-cli-sandbox` 里，不会被删除。

`scripts/get.sh` 的全部命令：

| 命令 | 做什么 |
|---|---|
| `scripts/get.sh up` | 构建并启动 |
| `scripts/get.sh down` | 停止并移除容器，数据保留 |
| `scripts/get.sh restart [服务名]` | 重启全部或某个服务 |
| `scripts/get.sh logs [服务名]` | 跟随输出日志，从最后 200 行开始 |
| `scripts/get.sh ps` | 看容器状态。不带参数时默认就是它 |
| `scripts/get.sh build` | 只构建镜像，不启动 |
| `scripts/get.sh milvus-up` | 叠加独立 Milvus 一起启动 |
| `scripts/get.sh milvus-down` | 停止叠加了独立 Milvus 的那一套 |

`build`、`milvus-down` 两条 README 没有提到，脚本里有。没有 `.env` 时脚本会提示「没有找到 .env：请先 cp .env.example .env 并填写密钥」。

## 4. 首次使用

打开 <http://localhost:5673>（改过 `GET_PORT` 就用新的端口）。

### 4.1 登录或注册第一个账号

- `.env` 里配了 `GET_ADMIN_USERNAME` / `GET_ADMIN_PASSWORD`：在「登录 GET」页用它登录。
- 没配：点「注册」，填用户名（字母开头，3-32 位）、邮箱、显示名、密码（至少 6 位），点「注册并进入」。第一个注册的账号会成为系统管理员，并获得一个个人空间。

输密码时可以点密码框右边的「显示密码」按钮核对；开着大写锁定时，「密码」两个字的右边会有提示。

管理员的空间是整个平台的第一个空间。`.env` 里的默认模型、默认数据源、飞书通道会写进这个空间。

登录后先到首页。如果首页提示当前空间还没有可用的数据源，说明默认数据源没有写进来，按 4.3 手动添加。

### 4.2 配模型

点导航栏里的「空间配置」（左右导航时在侧栏底部），进「模型管理」页签。

- `.env` 里填了地址和密钥：能看到一个叫「默认模型网关」的 Provider，下面有一个标了默认的模型。点「测试连接」，显示「连接成功」就可以了。
- 没填：点「添加 Provider」，填 Provider 标识、名称、接口协议、Base URL、API Key，保存。再点这个 Provider 上的「添加模型」，填模型 ID，打开「设为空间默认模型」，保存。

Base URL 的填法界面上有提示：Anthropic 协议填到域名为止，OpenAI 兼容填到 `/v1`。API Key 加密保存，之后不再回显。

### 4.3 接数据源

进「数据源 · MCP」，默认在「MCP 服务」页签。

- `.env` 里填了默认数据源：能看到它的卡片，状态是「未检测」。点「测试连接」，变成「连接正常」。
- 没填：点右上角「添加数据源」，选数据源类型和接入方式，填名称、键名、主机、端口、用户名、密码、默认数据库，保存后再「测试连接」。
- Doris、StarRocks、ClickHouse、MySQL、Hive 以外的数据库（PostgreSQL、Oracle、SQL Server、达梦等）：类型选「JDBC 连接」，填 JDBC URL、用户名、密码。PostgreSQL、Oracle、SQL Server、MySQL 的驱动已经内置；其他数据库要平台管理员先在同一个表单里上传驱动 jar（见使用手册 [9.1](user-guide.md#91-数据源和数据表)）。

数据源跑在宿主机上时，主机填 `host.docker.internal`，不要填 `127.0.0.1`（JDBC URL 里也一样）。容器里的 `127.0.0.1` 是容器自己。

### 4.4 同步表结构

在数据源卡片上点「同步表结构」。弹窗里「数据库」留空就同步默认库，点「开始同步」。

同步完切到「数据表」页签检查三样：

- 「表注释」：一句话说清这张表存什么。写得越清楚，问数时选表越准。
- 「时间字段」：用于时间过滤。时间范围超过 1 天的指标会按这个字段按天汇总。
- 「允许问数使用」：关掉的表问数时不会用到。

表注释和字段注释会被向量化，用来检索。再次同步会保留你手动改过的表注释、时间字段和启停状态。

### 4.5 问第一个问题

进「智能问数」，在输入框里写问题，按 Enter 发送。比如「最近 7 天的工单量是多少」。

你会看到一条进度，走完 9 个步骤后出结果：回答、关键数字、图表、指标口径、分析建议和猜你想问。

指标库是空的也没关系。没登记过的指标由 AI 根据表结构临时给出口径，结果里标「AI 生成」。同一个口径被问得够多，第二天会自动解析登记到「指标管理」。

### 4.6 接下来

- 把业务口径、枚举含义写进「记忆库」的用户记忆库。
- 在「指标管理」里登记或修正指标。
- 在「数据过滤 Harness」里按需要加行级过滤、脱敏、禁查字段。
- 让同事注册账号，然后在「空间配置 → 成员管理」里把他们加进这个空间。

每一项怎么做，见 [GET 平台实践使用手册](user-guide.md)。

注意：每个注册的用户都会得到一个自己的个人空间，但 `.env` 里的默认模型、数据源、通道只写进第一个空间。同事注册后自己的空间里是空的，要用现成的数据，就由管理员把他加进已有的空间，他再在左上角切换过去。

## 5. 升级和重新部署

更新代码后，在项目根目录再执行一次：

```bash
scripts/get.sh up
```

它会按变更重新构建对应的镜像。后端的 Maven 依赖在 BuildKit 缓存里，第二次起很快。用了独立 Milvus 的部署改用 `scripts/get.sh milvus-up`。

几点说明：

- **数据不受影响**。`data/` 和 Docker 卷都留着。
- **表结构自动补**。后端每次启动都会执行建表脚本（只建不存在的表），已有表上新增的列也在启动时补上。没有单独的迁移命令。
- **改了 `.env`** 也用 `scripts/get.sh up` 让它生效。只 `restart` 不会带上新的环境变量（这是 Docker Compose 的通用行为，README 没有专门写）。
- **只读一次的变量改了也没用**。`GET_LLM_*`、`GET_SEED_DS_*`、`FEISHU_*` 只在第一个空间创建时读取；`GET_ADMIN_*` 只在库里没有用户时读取。之后都在界面里改。
- **不要改 `GET_SECRET`**。改了以后，界面里保存过的数据源、模型、通道密钥都要重新填。
- **升级前先备份**，见下一节。

重新部署后浏览器可能白屏。原因是前端每次构建的脚本文件名都会变：

- 还开着的旧页面去加载已经不存在的文件时，会自动刷新一次。
- 页面 10 秒内还没加载出来，会提示按 ⌥⌘R（Windows 按 Ctrl+F5）强制刷新。

只想重启某个服务、不重新构建时：

```bash
scripts/get.sh restart backend
```

## 6. 备份与恢复

README 只说明了数据放在哪，没有给备份命令，仓库里也没有备份脚本。这一节说清楚要备份什么、恢复时要注意什么，具体用什么工具按你们的运维规范来。

### 6.1 要备份什么

| 内容 | 位置 | 里面有什么 | 丢了会怎样 |
|---|---|---|---|
| 元数据库 | Docker 卷 `get_get-mysql`（MySQL 库 `get_ai`） | 用户、空间、会话、指标、报表、规则、评测、记忆条目，以及加密后的各种密钥 | 平台回到空白 |
| 运行时文件 | 项目根目录下的 `data/` | `files/`（上传文件和 CSV 产物）、`milvus/`（Milvus Lite 的 `get.db`）、`cli/`（飞书 CLI 的目录和自定义 CLI 上传的程序）、`jdbc-drivers/`（平台管理员上传的 JDBC 驱动），以及记忆文档、Skill 等按类型分开的子目录 | 文件下载失效，向量要重建 |
| 配置 | 项目根目录下的 `.env` | 三个密钥和各项配置 | 没有原来的 `GET_SECRET`，库里加密保存的密钥解不开，要全部重新填 |
| 自定义 CLI 的家目录 | Docker 卷 `get_get-cli-sandbox` | 脚本运行时在自己家目录里写下的文件，以及沙箱里的程序副本 | 只丢脚本自己存的文件。脚本内容在元数据库里、上传的程序在 `data/` 里，下次运行时会重新放进去 |
| 独立 Milvus 的卷（用了才有） | `deploy/compose.milvus.yml` 里声明的 `get-milvus`、`get-milvus-etcd`、`get-milvus-minio` | 向量数据 | 向量要重建 |

最要紧的是前三样，而且要一起备份：元数据库里的密钥是用 `.env` 的 `GET_SECRET` 加密的。

### 6.2 怎么备份

- 最稳的办法是先 `scripts/get.sh down` 停下来，再备份。`down` 之后卷和 `data/` 都还在。
- `data/` 和 `.env` 是普通文件，直接拷贝。
- 元数据库在 Docker 卷里。可以用 MySQL 自带的导出工具导出 `get_ai` 库，也可以按 Docker 的办法备份整个卷。这两种做法在本项目里都没有实测过，README 也没有给出命令。
- `mysql` 容器的端口没有对宿主机发布。要从宿主机直接连它，得进容器里操作或临时改 Compose 文件。

### 6.3 怎么恢复

1. 把 `.env` 和 `data/` 放回项目根目录，目录结构保持不变。后端和执行器都把它挂成 `/data`，文件按绝对路径互相引用。
2. 把元数据库恢复到卷 `get_get-mysql` 里。
3. 确认 `.env` 里的 `GET_SECRET`、`GET_DB_PASSWORD` 和备份时一致。
4. `scripts/get.sh up`。

向量丢了可以重建，不必恢复：在「指标管理」点「重建索引」，在「数据源 · MCP」对数据源点「同步表结构」，在「记忆库」里对每个库点详情页右上角的「重建索引」（整库重建）。Skill 的向量 README 没有列重建办法；向量缺失时，已启用的 Skill 仍会按触发词匹配。

整套恢复流程没有实测过。正式使用前，建议自己在一台空机器上演练一遍。

## 7. 服务器部署

在服务器上对外提供服务，要改这几处：

| 要做的 | 怎么做 | 出处 |
|---|---|---|
| 让别的机器能访问 | `.env` 里把 `GET_BIND` 设为 `0.0.0.0` | README「服务器部署」 |
| 对外地址 | `.env` 里把 `GET_PUBLIC_URL` 设为别人能访问到的地址 | README「服务器部署」 |
| HTTPS | 前面再加一层 HTTPS 网关。仓库里没有带，要自己准备 | README「服务器部署」 |
| 独立 Milvus | `scripts/get.sh milvus-up` | README「服务器部署」 |

### 7.1 独立 Milvus

```bash
scripts/get.sh milvus-up
```

它在默认 5 个容器之外再起 etcd、MinIO 和 Milvus standalone，并让执行器改连 `http://milvus:19530`。

- 资源：Milvus standalone 建议至少 4 核 8G 内存。
- 切换向量库或向量模型后要重建索引：指标管理「重建索引」、数据源「同步表结构」、每个记忆库详情页右上角的「重建索引」（整库重建）。
- 用了这一套之后，停止要用 `scripts/get.sh milvus-down`，升级要用 `scripts/get.sh milvus-up`。
- MinIO 的账号和密钥默认是出厂值，可以用 `MILVUS_MINIO_ACCESS_KEY`、`MILVUS_MINIO_SECRET_KEY` 改掉。MinIO 的端口没有对宿主机发布，Milvus 的 19530 只绑定在 `127.0.0.1`。
- 这套编排取自 Milvus 官方定义，配置校验通过，但 README 写明没有实际拉起过。上线前先自己验证。

### 7.2 对外开放前要想清楚的事

这几条是从代码和配置里读出来的，README 没有单独强调：

- **注册是开放的**。能打开页面的人都能注册账号，代码里没有找到关闭注册的开关。新注册的人只进自己的个人空间，看不到别的空间的数据，但会占用平台资源。要限制，就在网络层控制谁能访问。
- **先配初始管理员再启动**。没配的话，第一个注册的人就是系统管理员。服务器上建议在首次启动前填好 `GET_ADMIN_USERNAME` / `GET_ADMIN_PASSWORD`。
- **网关不要缓冲事件流**。问数进度走的是 `/api/sessions/{id}/stream`，是一条长连接。内置的 Nginx 对它关了缓冲、超时放到 3600 秒，其他接口超时 600 秒，请求体上限 120MB。前面再加网关时，这几项要对齐，否则问数进度会卡住或者长请求被掐断。
- **对外 MCP 服务也走同一个端口**。地址是 `{GET_PUBLIC_URL}/mcp`，靠访问令牌认证，没有 OAuth。
- **飞书收消息不需要公网地址**。执行器用长连接主动连出去。
- **钉钉推送里的图表图片需要公网地址**。只有 `GET_PUBLIC_URL` 是公网地址时才附图，因为钉钉只能按地址拉图片。

### 7.3 其他可调的

- 内存紧张或数据量大时，调 `GET_JAVA_OPTS` 和 `GET_MYSQL_BUFFER`。
- 使用者不在东八区时，调 `GET_TIMEZONE`。
- 数据源是 Doris 时，`deploy/doris/` 下有给表加索引的脚本。字段清单在 `indexes.spec` 里，要按自己的表来写，见 README 的[「给 Doris 表加索引」](../README.md#给-doris-表加索引)。

## 8. 常见问题排查

先看两处：

- 页面上每一轮问数右下角的「执行过程」，能看到 9 个步骤的详情、每次模型调用的 token 与耗时、每次 MCP 工具调用的参数与结果。
- 容器日志：`scripts/get.sh logs backend`，服务名换成 `executor`、`cli-sandbox`、`frontend`、`mysql` 看其他的。

### 8.1 启动阶段

| 现象 | 原因 | 怎么办 |
|---|---|---|
| 提示「没有找到 .env」 | 还没复制模板 | `cp .env.example .env` 后填写 |
| 提示「请先在 .env 中设置 GET_SECRET」（或 `GET_INTERNAL_TOKEN`、`GET_DB_PASSWORD`） | 三个必填密钥有空的 | 填上再启动 |
| 构建卡在下载依赖或模型 | 访问不了默认的源 | 取消 `.env` 里 `NPM_REGISTRY`、`PIP_INDEX_URL`、`HF_ENDPOINT` 三行的注释 |
| 构建日志里出现「lark-cli: 下载失败，未安装」 | 构建机访问不了 GitHub | 不影响使用。只是「CLI 工具」里的飞书 CLI 用不了，页面上显示「执行器里没有安装」 |
| `backend` 一直不启动 | 它要等 `mysql` 和 `executor` 都健康 | `scripts/get.sh ps` 看哪个没好，再看那个服务的日志 |
| `cli-sandbox` 一直不健康 | 沙箱进程没起来；常见是改过 Compose 里它的安全设置，或 Docker 不支持只读根文件系统 | `scripts/get.sh logs cli-sandbox` 看原因。它不健康只影响自定义 CLI，问数和飞书 CLI 照常用 |
| 浏览器打不开页面 | 端口被占用，或从别的机器访问 | 改 `GET_PORT`；别的机器要访问就把 `GET_BIND` 设成 `0.0.0.0` |

改过 `GET_DB_PASSWORD` 之后后端连不上数据库：MySQL 官方镜像只在数据卷为空、第一次初始化时设置 root 密码，之后改环境变量不会改已有的密码。这是镜像的通用行为，本项目文件里没有写，未在本项目核实。

### 8.2 使用阶段

| 现象 | 原因 | 怎么办 |
|---|---|---|
| 首页提示当前空间还没有可用的数据源 | 默认数据源没写进来，或者你在一个新空间里 | 在「数据源 · MCP」里「添加数据源」；或者切换到已经配好的空间 |
| 新同事注册后什么都没有 | 默认配置只写进第一个空间，他在自己的个人空间里 | 管理员在「空间配置 → 成员管理」里「添加成员」，他再切换空间 |
| 数据源「测试连接」失败 | 主机、端口、账号不对；或数据源在宿主机上却填了 `127.0.0.1` | 数据源在宿主机上时主机填 `host.docker.internal` |
| JDBC 数据源提示「没有能处理这个 JDBC URL 的驱动」 | 这种数据库的驱动没内置，也还没上传 | 请平台管理员在「添加数据源 → JDBC 连接」里上传厂商的驱动 jar |
| 自定义 CLI「检查」提示沙箱里没有找到程序 | 选了「镜像里已有的程序」，但镜像里没装 | 改用「上传程序文件」或「在线写脚本」 |
| 上传的程序运行报格式错误（exec format error） | 程序的 CPU 架构和服务器不一致 | 上传对应架构的版本；表单里写着沙箱是什么架构 |
| 提问后等很久 | 一轮问数有 3 次模型调用，网关慢 | 进度条会显示当前步骤已经等了多久，点「停止」立即生效 |
| 报「模型接口超时」 | 单次调用 240 秒没有响应（已经自动重试过一次） | 在「空间配置 → 模型管理」里「测试连接」，或添加备用模型；在「空间配置 → Agent 配置」里调低推理强度换速度 |
| 问数选不到表、选错表 | 表结构没同步，或表注释太少 | 「同步表结构」，补表注释，确认「允许问数使用」开着 |
| 改了 `.env` 的模型或数据源没生效 | 这些变量只在第一个空间创建时读一次 | 在界面里改 |
| 数据源、模型、通道突然全部报错 | `GET_SECRET` 变了，已保存的密钥解不开 | 把 `GET_SECRET` 改回去；改不回去就在界面里把密钥重新填一遍 |
| 重新部署后白屏 | 旧页面在加载已经不存在的脚本文件 | 等它自动刷新；10 秒没好就按 ⌥⌘R（Windows 按 Ctrl+F5） |
| 切换向量库后检索不到东西 | 新库里还没有向量 | 按 7.1 重建索引 |
| 「今天」算得不对，定时任务触发的钟点不对 | 平台时区和使用者不一致 | 改 `GET_TIMEZONE` 后 `scripts/get.sh up` |

### 8.3 消息通道

| 现象 | 原因 | 怎么办 |
|---|---|---|
| 「校验凭据」提示机器人还不在默认群里 | 机器人没被拉进群 | 把机器人拉进群。不在群里既发不了消息，也收不到 @ |
| 飞书机器人时回时不回 | 同一个应用还有别的程序也在用长连接收事件，飞书只把每条消息推给其中一个连接 | 给 GET 单独建一个应用，或停掉别的连接 |
| 飞书回复里没有「在 GET 中查看」按钮 | `GET_PUBLIC_URL` 是本机地址 | 改成别人能访问到的地址 |
| 飞书卡片里表格或图表显示不出来 | 客户端版本太旧 | 表格组件要 7.4 及以上，图表组件要 7.1 及以上 |

### 8.4 没有模型网关时怎么联调

`scripts/dev/mock_llm.py` 是一个替身模型，按固定模板回放意图、查询计划、话术、评测的输出，SQL 仍然真实下发到数据源，同时支持 Anthropic 与 OpenAI 两种协议。它只认识示例库的几类问题，用来在没有模型网关时验证链路，不要用在正式环境。README 没有给出它的启动命令。

更多排查说明见 README 的[「开发与排错」](../README.md#开发与排错)。

## 9. 卸载

按要删到什么程度，分三档。

**只停下来，数据都留着：**

```bash
scripts/get.sh down
```

**连元数据库一起删：**

```bash
scripts/get.sh down -v
```

`down -v` 会把 Docker 卷也删掉（元数据库 `get_get-mysql` 和 CLI 沙箱的 `get_get-cli-sandbox`），元数据库就没了。再清空 `data/` 目录，就回到全新状态。这一步不能撤销，先确认备份。

**用了独立 Milvus 的：** 把上面的 `down` 换成 `milvus-down`。脚本会把后面的参数原样传给 `docker compose down`，所以 `-v` 的用法相同。README 没有单独写这一条，这是按脚本的写法推出来的。

还有几样东西 `down` 不会动，需要的话用 Docker 自己的命令清理，README 没有给出命令：

- 三个应用镜像 `get-frontend:local`、`get-backend:local`、`get-executor:local`（`cli-sandbox` 也用 `get-executor:local`）。
- 拉下来的基础镜像。
- BuildKit 的构建缓存（里面有 Maven 本地仓库）。

最后：

- `.env` 里有密钥，删项目目录时一并处理。
- 模型网关的密钥、数据源账号、飞书应用都是平台外面的资源，卸载 GET 不会动它们。不再使用的话，到各自的平台上停用。
- 读 OLAP 表的指标可能在你的数据源里建过物化视图（名字以 `get_mv_` 开头）。在平台里删除指标、数据源或空间时会先删掉这些视图；直接 `down -v` 只删容器和卷，不会去数据源里删视图，需要自己清理。
