# GET 开发约定（所有模块必读）

GET 是一个 Chat BI 平台，整体结构对齐 CloudAI：`frontend/`（Vue3）→ `backend/`（Java）→ `executor/`（Python）。

| 服务 | 端口 | 职责 |
|---|---|---|
| 前端 Vite / Nginx | 5673 | 全部页面，代理 `/api` → 后端 |
| 后端 Spring Boot | 8680 | 用户/权限/空间、所有业务 CRUD、调度、执行记录入库（MySQL 库 `get_ai`） |
| Python 执行器 | 8690 | 问数主 Agent、记忆 Agent、评测、MCP 客户端、内置 SQL MCP Server、embedding、Milvus 读写、消息通道 |

执行器不直接访问 MySQL：后端把执行所需的一切（模型、MCP 数据源、Harness 规则、记忆库 id、Skill）放进请求，执行器流式返回事件，后端落库。

## 1. 后端（Java 17 / Spring Boot 3.2 / MyBatis-Plus 3.5.5 / Lombok）

- 包结构：`com.get.{common,auth,config,entity,mapper,service,web}`。
- 实体：`entity/` 下顶层类 `User, Space, SpaceRole, SpaceMember, Agent, ChatSession, ChatTurn, SessionEvent, AgentRun`，以及
  `ModelEntities.{ModelProvider,ModelDef}`、`PluginEntities.{Skill,SkillVersion,ToolPlugin,ToolItem,TableMeta}`、
  `BiEntities.{MetricDef,HarnessRule,Favorite,Report}`、`OpsEntities.{MessageChannel,FileInfo,MemoryStore,MemoryDoc,MemoryRevision}`、
  `EvalEntities.{EvalCase,EvalTask,EvalRun,EvalResult,EvalAnnotation,RsiRun,RsiIteration}`。
- Mapper：`mapper/CoreMappers.{UserMapper,SpaceMapper,SpaceRoleMapper,SpaceMemberMapper}`，其余 `mapper/Mappers.<Entity>Mapper`。
- 表结构：`backend/src/main/resources/db/schema.sql`（启动时 `CREATE TABLE IF NOT EXISTS`）。
- JSON 列在实体里是 `JsonNode`（`JsonNodeTypeHandler`），构造用 `Json.obj()/Json.arr()`。
- 响应统一 `R.ok(data)`；分页 `PageResult.of(page)`；错误 `throw new BizException("中文信息")` / `BizException.notFound("指标")` / `BizException.check(cond, msg)`。
- 当前用户/空间：`UserContext.userId()`、`UserContext.spaceId()`、`UserContext.username()`、`UserContext.has(Perm.X)`。
- 权限：Controller 方法上加 `@RequirePerm(Perm.METRIC_EDIT)`；权限点见 `auth/Perm.java`。
- **空间隔离**：所有查询必须带 `space_id = UserContext.spaceId()`；按 id 取单条后必须校验 `spaceId` 一致，否则 `BizException.notFound`。
- 密钥（模型 Key、数据源密码、通道 Secret）一律 `Crypto.encrypt` 后入库，接口只返回 `Crypto.mask(...)`，前端永不回显原值；更新时“留空 = 不修改”。
- 接口前缀 `/api/...`；时间 `LocalDateTime`（输出 `yyyy-MM-dd HH:mm:ss`）。
- 执行器回调后端的内部接口前缀 `/api/internal/**`（`X-Internal-Token` 校验，`X-Space-Id` 头传空间）。
- 空间创建后发布 `SpaceCreatedEvent(spaceId, ownerId, first)`，各模块用 `@EventListener` 写入自己的默认数据。

### 1.1 核心服务（直接注入使用）

| 服务 | 方法 |
|---|---|
| `SpaceService` | `createSpace(ownerId, name, description, type)`、`userBrief(userId)` → `{id,username,displayName,email,avatar}`、`member(spaceId,userId)`、`memberAttrs(spaceId,userId)` |
| `ModelService` | `resolve(spaceId, "providerKey/modelId")`、`defaultRef(spaceId)`、`toExecutorSpec(resolved)`、`specs(spaceId, refOrNull)` → `[spec]`、`cost(resolved,in,out,cacheRead)` |
| `AgentService` | `main(spaceId)`（问数主 Agent）、`memory(spaceId)`（记忆 Agent） |
| `ExecutorClient` | `call("POST", "/path", body, timeoutSec)` → `JsonNode`；`stream("/run", body, onEvent)` |
| `Storage` | data 目录：`filesDir/memoryDir/skillDir/exportDir/rel/abs/within/safe/guessMime` |
| `McpService` | `get(spaceId,id)`、`executorSpec(plugin)`（含解密后的密钥）、`executorSpecs(spaceId)`、`defaultServer(spaceId)`、`tablesBrief(spaceId)`、`readSecret/writeSecret` |
| `HarnessService` | `payload(spaceId,userId,roleCode,perms)` → 执行器用的规则集 |
| `IndexService` | `indexMetric/deleteMetric`、`indexTable/deleteTable`、`indexSkill/deleteSkill`、`indexMemory/deleteMemory`、`search(spaceId, query, kinds, storeIds, statuses, topK)` |
| `MemoryService` | `defaultStore(spaceId, kind)`、`storeIds(spaceId, kind)`、`store(spaceId,id)`、`createDoc/updateDoc/deleteDoc/setStatus/rollback`、`syncUserToLlm(spaceId)` |
| `MetricService` | `save(spaceId, metric, userId)`、`registerDraft(spaceId, json, source, userId, pluginId)`、`genCode(spaceId,name)`、`delete(metric)` |
| `UsageRecorder` | `record(spaceId, agentId, sessionId, turnId, userId, trigger, purpose, modelRef, usage, durationMs, status, error, detail)` → 写 `agent_run` |
| `RunService` | `createSession(...)`、`ask(...)`（异步）、`askAndWait(...)`、`stop(sessionId)`、`isRunning(sessionId)` |
| `MemoryAgentService` | `reflectAsync(turnId)`、`syncNow(spaceId,userId)`、`propose(spaceId, failures, sourceRef, userId)`、`accept(docIds, ref)`、`reject(docIds, ref)` |
| `SkillService` | `enabledForExecutor(spaceId)`、`incrementCalls(spaceId, names)` |
| `ChannelService` | `defaultChannel(spaceId)`、`get(spaceId,id)`、`send(channel, chatId, title, markdown, link)` |

### 1.2 REST 接口（前端按此调用）

**账号 / 空间**
| 接口 | 说明 |
|---|---|
| `POST /api/auth/register` `{username,email,displayName,password}` | → `{token,user}`；第一个注册用户为系统管理员并获得个人空间 |
| `POST /api/auth/login` `{account,password}` | → `{token,user}` |
| `GET /api/auth/me` / `PUT /api/auth/me` `{displayName?,avatar?,oldPassword?,newPassword?,prefs?}` | 用户信息；`prefs` = 主题设置 `{theme,preset,custom:{main,second},nav,size,font,radius}`；改密码传 `oldPassword` + `newPassword`（界面限 6~64 位、不能和原密码相同），原密码不对时报「原密码错误」，已签发的登录令牌不受影响 |
| `GET /api/auth/users?q=` | 搜索用户（添加成员） |
| `GET /api/spaces` / `POST /api/spaces` `{name,description}` | 我的空间列表 `[{id,name,description,type,roleCode,memberCount}]` / 新建 |
| `GET /api/space` | `{space, perms[], roleCode, isSystemAdmin}` |
| `PUT /api/space` / `DELETE /api/space` | 修改 / 删除空间。删除时清掉库里所有带 `space_id` 列的表里这个空间的行（表清单从 `information_schema` 现查，新加的表不用登记），没有 `space_id` 的子表在 `SpaceController.purge` 里按父表单独删（新加子表要补在那里）；再尽力清理向量、通道长连接、物化视图、CLI 工具家目录，以及 data 目录下 `files` / `memory` / `skills` / `cli` 里这个空间的文件 |
| `GET /api/space/members`、`POST /api/space/members` `{userId,roleCode}`、`PUT /api/space/members/{id}` `{roleCode?,attrs?}`、`DELETE /api/space/members/{id}` | 成员 `[{id,userId,username,displayName,email,avatar,roleCode,attrs,joinedAt}]` |
| `GET /api/space/roles`、`POST /api/space/roles` `{code,name,description,permissions[]}`、`PUT /api/space/roles/{id}` `{name,description,permissions[]}`、`DELETE /api/space/roles/{id}` | 当前空间实际生效的角色 `[{id,code,name,description,permissions[],isSystem,customized,memberCount}]`：在本空间删掉的系统角色不列；系统角色在本空间改过时 `customized=true`，`id` 是覆盖记录的 id（改 / 删时传全局行或覆盖记录的 id 都行） |
| `GET /api/space/roles/hidden` | 在当前空间删掉的系统角色 `[{code,name,description}]`（名称、说明是系统默认值） |
| `POST /api/space/roles/reset` `{code}` | 系统角色恢复默认：删掉本空间的覆盖记录，改过的、删掉的都回到系统默认；自定义角色不能用 |
| `GET /api/space/perms` | 全部权限点 `[{key,group,label}]` |

角色的覆盖规则（`space_role`）：
- 系统角色是 `space_id IS NULL` 的全局行，全平台共用，接口从不直接改它。在某个空间改系统角色时，给这个空间插一行同 `code`、`is_system=1` 的覆盖记录；
  删除时同样插一行（或把已有的覆盖记录改成）`hidden=1`。恢复默认就是删掉这行覆盖记录。一个空间里同一个 `code` 最多一行覆盖记录。
- 取某个空间里的角色（`AuthInterceptor.effectiveRole`）：本空间的行优先于全局行；本空间的行 `hidden=1` 视为角色不存在——不能分配、不能改，只能恢复。
- `owner` 的权限点始终是全部（`Perm.ownerPerms()`），覆盖记录里只有名称和说明起作用；改、恢复 `owner` 只有空间所有者或系统管理员能做；`owner` 不能删。
- 保护：还有成员在用的角色不能删；只能授予自己有的权限点（角色原来就有的可以保留）；不能去掉自己当前角色的 `member:manage`；自定义角色的 `code` 不能和系统角色重名。
- 不是空间成员的提问人（消息通道等入口）、创建人已不是空间成员的阈值定时任务，按本空间生效的 `guest` 角色取权限（`AuthInterceptor.guestPerms`）；`guest` 在本空间删掉了就回到 `Perm.guestPerms()`。

**模型配置**
| 接口 | 说明 |
|---|---|
| `GET /api/models/providers` | `[{id,providerKey,name,baseUrl,apiType,apiKeyMasked,status,models:[ModelDef]}]` |
| `POST /api/models/providers` `{providerKey,name,baseUrl,apiKey,apiType}`、`PUT /api/models/providers/{id}`、`DELETE /api/models/providers/{id}` | |
| `POST /api/models/providers/{id}/test` `{modelId?}` | 连通性测试 → `{ok,text,durationMs,error}` |
| `POST /api/models/providers/{id}/models` `{modelId,displayName,level,contextWindow,maxTokens,inputPrice,outputPrice,cachePrice,isDefault,extra}`、`PUT /api/models/defs/{id}`、`DELETE /api/models/defs/{id}` | |
| `GET /api/models/options` | `[{providerKey,providerName,models:[{modelId,ref,displayName,level,isDefault}]}]` |
| `GET /api/models/embedding` | 向量模型与 Milvus 状态（执行器 `/health/deep`） |
| `GET /api/agents` | 内置的问数主 Agent（`kind=chatbi`）、记忆 Agent（`kind=memory`）在前，扩展 Agent（`kind=custom`）按添加顺序；扩展 Agent 带 `stats {days:7, runs, rejected, failed}`（近 7 天审核的轮数、打回过的轮数、最后仍没通过的轮数，来自 `agent_run.detail`） |
| `POST /api/agents` `{name,identifier,role,description?,modelRef?,config?:{enabled,prompt,maxRounds,onFail,effort}}` | 添加扩展 Agent（权限 `agent:edit`）。`role` = `sql_review`（生成 SQL 之后、执行之前）/ `answer_review`（写完回答之后、展示之前），定了不能改；`prompt` 审核要点 ≤ 4000 字；`maxRounds` 0~3（0 = 只提示不打回）；`onFail` = `continue` / `stop`；`effort` = low / medium / high。名称 ≤ 40 字、标识 3~40 位小写字母数字连字符，空间内都不能重复；每空间最多 10 个 |
| `PUT /api/agents/{id}` `{name?,description?,modelRef?,config?}` | 内置 Agent 只改模型与配置；扩展 Agent 还能改名称、说明，`config` 按 `AgentService.customConfig` 规整；`modelRef` 传空串 = 跟随空间默认 |
| `DELETE /api/agents/{id}` | 只能删扩展 Agent，内置的报「是内置 Agent，不能删除」；它名下的 `agent_run` 用量记录保留 |

**MCP 配置 / 数据源 / 数据表**
| 接口 | 说明 |
|---|---|
| `GET /api/mcp/servers` | `[{id,pluginKey,name,description,dsType,transport,endpoint,config,hasSecret,enabled,status,statusMessage,lastCheckedAt,toolCount,tableCount,mcpJson}]`，`mcpJson` 为标准 `{"mcpServers":{key:{command,args,env}|{url,headers}}}`（密钥打码） |
| `POST /api/mcp/servers` / `PUT /api/mcp/servers/{id}` `{pluginKey,name,description,dsType,transport,endpoint?,headers?,config:{host,port,user,database,params,command,args,env,toolMap,timeout},secret?:{password?,token?,env?,headers?},enabled}` | `secret` 留空不修改。`dsType=jdbc` 时 `transport` 只能是 `builtin`，`config` 为 `{url,user,database,params,sqlDialect,driverId?,timeout}`：URL 必须 `jdbc:` 开头，不能含密码、`%`、`${`，URL 和 `params` 里不允许加载类 / 读本地文件 / 写日志文件这类参数；`sqlDialect` 留空按 URL 判断 |
| `POST /api/mcp/servers/import` `{mcpJson}` | 粘贴 `mcpServers` JSON 批量导入 |
| `DELETE /api/mcp/servers/{id}` | |
| `POST /api/mcp/servers/{id}/test` | 连接 → 列工具 → 探测查询 → `{ok,serverInfo,tools,probe,error,durationMs,database?}`，并刷新 `tool_item` |
| `GET /api/mcp/servers/{id}/tools`、`POST /api/mcp/servers/{id}/tools/invoke` `{tool,args}` | 工具列表 / 调试 → `{ok,result,durationMs}` |
| `GET /api/jdbc/drivers` | JDBC 驱动清单 `{kinds:[{key,label,prefix,template,dialect,bundled}], bundled:[{className,version}], uploaded:[JdbcDriver]}`（权限 `datasource:view`） |
| `POST /api/jdbc/drivers`（multipart `file`，可带 `name`）、`DELETE /api/jdbc/drivers/{id}` | 上传 / 删除驱动 jar，只有平台管理员能调。jar 里必须有 `META-INF/services/java.sql.Driver`，最大 64 MB，按 SHA-256 去重存到 `data/jdbc-drivers/`；有数据源指定了它时不能删 |
| `POST /api/internal/jdbc/query` `{plugin_id, sql, max_rows, database}`、`POST /api/internal/jdbc/meta` `{plugin_id, op: ping\|databases\|tables\|describe\|sample, database?, table?, column?, limit?}`、`POST /api/internal/jdbc/export` `{plugin_id, sql, path, max_rows, mask[], headers[], database}` | 执行器里的内置 SQL MCP Server 在 JDBC 模式下调用（`X-Internal-Token`）。后端用只读事务执行、执行完回滚；`query` 最多 10 万行、约 1600 万字符，返回 `{columns,rows,row_count,truncated}`；`export` 流式写 CSV（路径须在 `data/files/` 下），最多 200 万行 |
| `POST /api/mcp/servers/{id}/sync-tables` `{database?}` | 同步表结构到 `table_meta` 并向量化 → `{tables,indexed}` |
| `GET /api/mcp/tables?serverId=&q=&page=&size=`、`GET /api/mcp/tables/{id}`、`PUT /api/mcp/tables/{id}` `{tableComment?,timeColumn?,enabled?,columnsJson?}` | 数据表元数据 |
| `GET /api/mcp/presets`、`GET /api/mcp/options` | 各数据源类型预设（默认端口、外部 MCP Server 的 toolMap 示例）/ 下拉选项 |

**CLI 工具**（表 `cli_tool`；查看要 `datasource:view`，其余要 `datasource:edit`）

| 接口 | 说明 |
|---|---|
| `GET /api/cli/presets` | `{presets:[{key,name,command,description,installed,version,examples}], customAllowed:[{command,installed}], feishuChannels:[{id,name,appId}]}` |
| `GET /api/cli/tools`、`POST /api/cli/tools`、`PUT /api/cli/tools/{id}`、`DELETE /api/cli/tools/{id}` | 请求体 `{toolKey, name, description?, preset: lark\|custom, command?, maxRisk: read\|write\|high-risk-write, enabled?, config, secret?}`。`config`：飞书 `{channelId \| appId, brand}`；自定义 `{source: system\|upload\|script, runner?: bash\|sh\|python3\|perl, script?, program?: {sha256,name,size}, baseArgs[], env{}, rules:[{prefix,risk,note}], defaultRisk: ""\|read\|write\|high-risk-write, timeout}`（`script` 来源的程序名就是 `toolKey`）。`secret`：`{appSecret?, env?}`，加密保存，不回显（返回 `secretInfo`） |
| `POST /api/cli/tools/{id}/test` | 只读的连通性检查 → `{result:{ok,installed,version,identity,detail,error}, tool}` |
| `POST /api/cli/tools/{id}/run` `{args: string[], confirm?}` | 执行一条命令 → `{ok, blocked, risk, exit_code, command, stdout, stderr, data, timed_out, truncated, error, duration_ms}`；被策略拦下时 `blocked=true`，没有执行 |
| `POST /api/cli/tools/{id}/help` `{args?}` | 命令帮助 → `{ok, text, risk}` |
| `POST /api/cli/programs`（multipart `file`） | 上传自定义 CLI 的程序文件（最大 32 MB），按 SHA-256 存在 `data/cli/{space}/_programs/` → `{sha256, name, size}`，填进 `config.program` |

**对外 MCP 服务**

| 接口 | 说明 |
|---|---|
| `GET /api/access-tokens`、`POST /api/access-tokens` `{name, days?}`、`DELETE /api/access-tokens/{id}` | 我在当前空间的访问令牌（表 `api_token`，只存 SHA-256）。新建时返回一次明文 `token`（`get_pat_…`） |
| `GET /api/access-tokens/mcp` | `{url, protocolVersions, tools}`：接入地址和当前账号可用的工具 |
| `POST /api/open/mcp`（对外是 `{GET_PUBLIC_URL}/mcp`） | MCP Streamable HTTP：JSON-RPC `initialize` / `ping` / `tools/list` / `tools/call`，直接返回 `application/json`；通知返回 202；GET / DELETE 返回 405。鉴权：`Authorization: Bearer 访问令牌`（身份、空间以令牌登记的为准；访问令牌只能用于 `/api/open/**`），也接受登录态 + `X-Space-Id`。工具实现在 `OpenMcpService` |

**指标元数据**
| 接口 | 说明 |
|---|---|
| `GET /api/metrics?q=&domain=&type=&status=&source=&page=&size=` | 分页 `MetricDef` |
| `GET /api/metrics/{id}`、`POST /api/metrics`、`PUT /api/metrics/{id}`、`DELETE /api/metrics/{id}` | `{name,code?,metricType,unit,period,domain,securityLevel,dimensions[],sourceTables[],dependsOn?:number[],caliber,caliberSql,pluginId?,timeColumn?,synonyms[],status}`；`code` 留空自动生成 `m_xxx`；`dependsOn` 按严格规则校验（见下文「指标血缘」），PUT 不带 `dependsOn` 时沿用原来的依赖 |
| `GET /api/metrics/options?type=` | 选依赖用的轻量列表 → `[{id,code,name,metricType,domain,status}]`（按名称排序，最多 2000 个，不分页） |
| `GET /api/metrics/{id}/lineage` | 血缘 → `{focusId, nodes:[{key:"m:{id}"\|"t:{表名小写}", kind:metric\|table, name, id?, code?, metricType?, status?, unit?, domain?, caliber?, focus?}], edges:[{from,to}]（上游→下游）, upstream, downstream, truncated}` |
| `POST /api/metrics/ai-register` `{sql, pluginId?, hint?}` | AI 读取 SQL → `{metrics:[草稿]}`（不落库）；草稿带 `deps`：`[{ref:"m:{id}", id, code, name, metricType}`（已有指标）`\| {ref:"d:{下标}", index, name}`（同一批草稿）`]`，已按类型规则过滤（派生只留 1 个原子，复合只留派生） |
| `POST /api/metrics/batch` `{metrics:[...], source}` | 批量登记（确认 AI 草稿后调用）。每条可带 `dependsOn`（已有指标 id）和 `dependsOnBatch`（同一批里其他条的下标）；按原子 → 派生 → 复合的顺序保存，`dependsOnBatch` 换成刚登记的 id，被引用的那条登记失败时按它的 `code` 找已有指标；依赖按宽松规则校验。返回 `{saved:[指标+batchIndex], failed:[{name,error,batchIndex}]}`，都按请求顺序 |
| `POST /api/metrics/{id}/verify` | 试跑口径 SQL → `{ok,columns,rows,finalSql,error}` |
| `GET /api/metrics/domains`、`GET /api/metrics/stats`、`POST /api/metrics/reindex` | |

**记忆库 / 向量检索 / Harness / Skills**
| 接口 | 说明 |
|---|---|
| `GET /api/memory-stores` | `[{id,name,description,kind(user/llm),isDefault,status,docCount,activeCount,candidateCount,updatedAt}]` |
| `POST /api/memory-stores` `{name,description,kind}`、`PUT /api/memory-stores/{id}`、`DELETE /api/memory-stores/{id}`、`GET /api/memory-stores/options` | 默认库不可删 |
| `GET /api/memory-stores/{id}/docs?q=&category=&status=&source=&folderId=&deep=&page=&size=` | 分页 `MemoryDoc`（不含 content）。`folderId` 只看这个文件夹（0 = 根目录），`deep=true` 连子文件夹一起 |
| `GET /api/memory-stores/{id}/folders` | 用户记忆库的文件夹（平铺）`[{id,storeId,parentId,name,path,docCount}]`，前端拼成树 |
| `POST /api/memory-stores/{id}/folders` `{name, parentId}`、`PUT /api/memory-folders/{folderId}` `{name?, parentId?}`、`DELETE /api/memory-folders/{folderId}` | 新建、改名或挪动、删除文件夹。最多 6 层，名称 1~64 字、不含 `/` `\`、同层不重名；改名或挪动后里面条目的 `path` 跟着变；删除时条目和子文件夹挪到上一层 → `{docs, folders, parentId}`。大模型记忆库不能建文件夹 |
| `POST /api/memory-stores/{id}/docs/move` `{ids[], folderId}` | 把条目移到某个文件夹（0 = 根目录），一次最多 500 条 → `{moved}` |
| `POST /api/memory-stores/{id}/docs` `{title,path?,content,category,tags[],scopeUserId?,folderId?}`、`GET /api/memory-docs/{docId}`、`PUT /api/memory-docs/{docId}`、`DELETE /api/memory-docs/{docId}` | 大模型记忆库只读（只能由记忆 Agent 写），接口对其写操作返回错误，仅允许 `rollback`/归档 |
| `POST /api/memory-stores/{id}/upload`（multipart `files`，可带 `category`、`folderId`） | 上传 .md/.txt/.csv/.xlsx/.json 生成条目 |
| `POST /api/memory-stores/{id}/reindex` | 整库重建向量索引（权限 `memory:edit`）→ `{count, indexed, skipped, failed}`；页面上是记忆库详情页右上角的「重建索引」 |
| `GET /api/memory-docs/{docId}/revisions`、`POST /api/memory-docs/{docId}/rollback` `{version}`、`POST /api/memory-docs/{docId}/reindex`、`PUT /api/memory-docs/{docId}/status` `{status}` | 版本 / 回滚 / 重建索引 / 归档 |
| `POST /api/memory/sync` | 触发记忆 Agent：把用户记忆库拷贝/合并到大模型记忆库 → `{copied,refreshed,merged}` |
| `POST /api/memory/reflect` `{sessionId?}` | 手动触发记忆 Agent 对最近回合做反思 |
| `GET /api/memory/agent-runs?page=&size=` | 记忆 Agent 执行记录（`agent_run`，含 ops） |
| `POST /api/memory/search` `{query,kinds?,storeIds?,statuses?,topK}` | 向量检索 → `{model,dim,results:[{kind,owner,storeId,storeName,refId,title,path,text,score,status}]}` |
| `GET /api/harness/rules`、`POST /api/harness/rules`、`PUT /api/harness/rules/{id}`、`DELETE /api/harness/rules/{id}` | `{name,description,ruleType,scopeType,scopeRef,tablePattern,config,priority,enabled}` |
| `POST /api/harness/check` `{sql,pluginId}` | SQL 预检 → `{ok,finalSql,applied[],violations[]}` |
| `GET /api/skills`、`GET /api/skills/{id}`、`POST /api/skills` `{name,description,category,tags,triggerWords,content}`、`PUT /api/skills/{id}`、`DELETE /api/skills/{id}`、`PUT /api/skills/{id}/enabled` `{enabled}`、`POST /api/skills/upload`（multipart `file`：.md/.zip） | Skill；修改 `content` 生成新版本 |

**问数会话**
| 接口 | 说明 |
|---|---|
| `GET /api/sessions?q=&mine=1&page=&size=` | 分页 `{id,title,source,status,creator,turnCount,createdAt,updatedAt,lastEventAt}` |
| `POST /api/sessions` `{title?}`、`GET /api/sessions/{id}`、`PUT /api/sessions/{id}` `{title}`、`DELETE /api/sessions/{id}` | |
| `GET /api/sessions/{id}/turns` | `ChatTurn[]`（含 `result`） |
| `POST /api/sessions/{id}/messages` `{content, overrides?}` | 异步执行 → `{turnId, runId}`；`overrides={timeRange?,filters?,chartType?}` 为用户干预 |
| `POST /api/sessions/{id}/stop` | 停止 |
| `GET /api/sessions/{id}/events?turnId=` | `SessionEvent[]`（执行轨迹） |
| `GET /api/sessions/{id}/stream?token=&spaceId=` | SSE：`event`（SessionEvent）、`delta`（`{turnId,block:answer/insight,text}`）、`turn`（ChatTurn）、`session`（ChatSession） |
| `POST /api/sessions/{id}/summary` | 基于当前上下文生成总结 → 新增一条 `intent=summary` 的回合并返回（界面上是「总结对话 → 总结报告」） |
| `POST /api/sessions/{id}/report` `{title, turnIds?, withTables?, withInsights?, withSummary?}` | 把会话拼成一张报表草稿（`ChatReportService`，权限 `favorite:use`）：不调用模型、不重新查数；选中的回合（不传 = 全部成功、有结果的回合，最多 30 个）的图表 / 明细表先存成收藏，放进「对话报表」文件夹，再按 [总结报告] → 每个问题一个章节（关键数字 → 图表 → 明细表 → 回答与分析建议）排版；章节加组件最多 60 个，放不下的问题跳过 → `{reportId, turns, favorites, widgets, omitted}` |
| `POST /api/turns/{turnId}/feedback` `{rating: 1/-1/0, feedback?}` | 点赞/点踩 |
| `POST /api/turns/{turnId}/push` `{channelId?, chatId?}` | 推送到消息通道（默认通道） |
| `GET /api/turns/{turnId}/edit?stepId=` | 二次编辑：拆出这一步的查询条件 → `{editable, reason?, mode: table \| subquery \| result, source_label, table, fields:[{name,type,kind,label}], spec, limits:{preview_rows,max_days}, aggs, grains, ops, edited?, tableSource}`；编辑过的返回编辑后的 `spec` |
| `POST /api/turns/{turnId}/edit` `{stepId, chartId?, spec}` | 按改过的条件重新查询（执行器 `/query/edit/run`，不经过大模型），结果写回回合，返回更新后的回合；只能编辑自己的回合 |
| `DELETE /api/turns/{turnId}/edit?stepId=` | 恢复 AI 原来的结果（`result.edits[stepId].original`） |
| `GET /api/turns/{turnId}/edit/values?stepId=&field=&keyword=` | 过滤取值的候选（出现次数最多的前 50 个，经过 Harness） |
| `GET /api/sessions/{id}/annotations` | 会话里各回合的打标 → `{canAnnotate, items:{turnId:{mine, others:[{…, annotator:{id,displayName}}]}}}`，只列有打标的回合；`mine` 是自己在问答页打的那条（`mode=turn`），别人的需要 `eval:view` 才返回 |
| `GET /api/turns/{turnId}/annotation` | 一个回合的打标 → `{canAnnotate, mine, others}` |
| `PUT /api/turns/{turnId}/annotation` `{label?, tags?, comment?, correctedReply?, correctedSql?, marks?, toMemory?, toCase?}` | 保存自己对这个回合的打标（`eval:annotate`；每人每回合一条，没有就新建；只认执行成功的回合）。没出现的字段保持原值；全部清空时删除这条并返回 `null` |
| `DELETE /api/turns/{turnId}/annotation` | 清除自己的打标（已沉淀的记忆、已加入的评测用例不删） |
| `GET /api/chat/suggestions` | 空状态的示例问题 |

**收藏夹 / 报表**
| 接口 | 说明 |
|---|---|
| `GET /api/favorites?type=&q=&folder=`、`POST /api/favorites` `{turnId,itemType,title,payload,folder?,tags?}`、`PUT /api/favorites/{id}`、`DELETE /api/favorites/{id}` | `payload` 由前端从回合结果中截取（见 §3.3） |
| `POST /api/favorites/{id}/refresh` `{shiftDays? \| endDate?}` | 用保存的 SQL 重新取数，更新快照（调用执行器 `/snapshot/refresh`）。`shiftDays` 把时间范围整体平移，`endDate` 把结束日期对齐到某一天（天数不变）。提示信息写在 `payload.refresh_notes` |
| `GET /api/favorites/folders` | 文件夹列表 |
| `GET /api/reports?scope=mine`（只要自己的；不传 scope 时是自己的 + 空间内已发布的。`scope=mine` 时每项多一个 `widgetNames`：各组件显示的名字——组件自己的标题优先，没有就用收藏的标题 / 文本的第一行 / 指标图表里的指标名，最多 60 个，「我的报表」页按组件名搜索用）、`POST /api/reports` `{title,description}`、`GET /api/reports/{id}`（`{report, items}`：`items` 是 layout 的每一项带上引用的 `favorite`；`report.mine` 表示是不是自己的；`report.canDelete` 表示能不能删；`report.viewCount` / `report.lastViewedAt` 是累计打开次数和最近一次打开时间；`report.owner` 不带邮箱；`report.config` 见下面「报表 `config`」）、`PUT /api/reports/{id}` `{title,description,layout,status,style?,config?}`、`DELETE /api/reports/{id}` | `style`：一键美化，`{preset: card/business/compact, at, sig, before: {layout, style}}`，传 `null` 回到默认样式，不传不动；`before.layout` 里引用的收藏不是本人的会被丢掉。`config` 同样：传 `null` 清空，不传不动。`DELETE`：报表作者或有 `SPACE_EDIT` 的人（看得到的报表才能删：别人的草稿 404，没有权限 403），不能恢复，引用的收藏不删 |
| 打开记录 | `GET /api/reports/{id}`、对外 MCP 的 `get_report`、`POST /api/reports/{id}/push` 都调 `ReportMapper.touchView`：`last_viewed_at` 记成现在，`view_count` 加 1——同一个人 30 分钟内（只比最近一个打开的人）不重复加；不改 `updated_at`。上线时（DataSeeder 加列）把已有报表的 `last_viewed_at` 记成上线时间。治理推送的「低频报表」按 `COALESCE(last_viewed_at, created_at)` 判断 |
| `GET /api/reports/plaza?q=&who=mine/others&folder=` | 报表广场：空间内已发布的报表（最近 500 张）。`q` 空格拆词，每个词都要命中标题、描述、作者、组件标题 / 文本（含章节标题）、AI 总结之一，按匹配程度排序。`folder` 传文件夹 id 时只看这个文件夹；不传时是广场首页，只列不在文件夹里的报表，但有 `q` 或 `who` 时文件夹里的也一起找。返回 `{items:[{id,title,description,owner,mine,canMove,canDelete,viewCount,lastViewedAt,itemCount,composition,widgetTitles,hasSummary,summaryPreview,stylePreset,matched,folder:{id,name}\|null,createdAt,updatedAt}], total, authors:[{id,displayName,count,mine}], scope:{total,mine}, rootCount, canManage, folders:[{id,name,count,mine,canEdit,creator}], folder}`（`folder` 是当前文件夹或 `null`；不存在的文件夹 404） |
| `POST /api/reports/folders` `{name}`、`PUT /api/reports/folders/{fid}` `{name}`、`DELETE /api/reports/folders/{fid}` | 报表广场的文件夹：空间内共享、只有一层，名字 1~40 个字（首尾空白去掉、连续空白压成一个），同一空间不重名，最多 200 个。新建：能用报表的人都可以；改名、删除：建的人或有空间设置权限（`SPACE_EDIT`）的人。删除返回 `{moved}`：里面的报表（包括草稿）回到广场首页，报表本身不删 |
| `PUT /api/reports/{id}/folder` `{folderId}` | 把报表放进文件夹，`folderId: null` 移出。报表作者或有 `SPACE_EDIT` 的人可以移动；不改 `updated_at`。返回 `{id, folder:{id,name}\|null}` |
| `POST /api/reports/{id}/summary`、`POST /api/reports/{id}/push` `{channelId?}` | AI 总结报表 / 推送 |
| `GET /api/report-metrics/fields` | 指标图表的指标库 → `{metrics:[{id,code,name,type,unit,domain,status,caliber,data,dataLabel,dims:[{field,label}],usable,reason?}], dateDim:{field:"__date",label:"日期"}}`。`data` 是「数据源 + 来源表集合」的键，相同才算同一份数据；`usable=false` 时 `reason` 写原因（原子指标、草稿、没有口径 SQL、口径 SQL 里没有 `{time_filter}`、没有时间字段、没有来源表、数据源不可用）。需要 `FAVORITE_USE` |
| `POST /api/report-metrics/query` `{metrics:[{id}], dims:[field\|"__date"], filters?:[{field,op,values}], range:{mode:"recent",days,end:"yesterday"\|"today"}\|{mode:"fixed",start,end}, levels?:[[维度下标]], maxRows?}` | 以当前用户身份取数（经过数据过滤 Harness）。按规范校验：最多 6 个指标、3 个维度；只能是已生效的派生 / 复合指标；同一份数据；维度必须所有指标都有；`fixed` 的开始不能晚于结束、最长一年（`recent` 的 `days` 限在 1~366）。不合规返回 400 和中文原因。`levels` 最多 8 层。返回 `{metrics:[{id,key:"m{id}",name,unit,type}], dims:[{field,label}], levels:[{dims:[下标], rows:[[维度值…, m1…mn]], truncated}], range:{start,end}, dataLabel, sqls, errors:[{metric,error}], notes, masked}`。`levels` 不传时只查全部维度这一层；交叉表传要的汇总层（小计、总计各是一层，分别查，比率和去重计数不相加）。查询会顺带给指标记一次使用（每个指标一小时最多一次） |

**评测 / 人工打标 / RSI**
| 接口 | 说明 |
|---|---|
| `GET /api/evals/tasks`、`POST /api/evals/tasks`、`GET /api/evals/tasks/{id}`、`PUT /api/evals/tasks/{id}`、`DELETE /api/evals/tasks/{id}` | `{name,description,mode,judgeModelRef,filters,criteria,passScore,skipEvaluated,triggerMode,cron,enabled}` |
| `POST /api/evals/tasks/{id}/run` → `{runId}`、`POST /api/evals/runs/{id}/stop`、`GET /api/evals/tasks/{id}/runs`、`GET /api/evals/runs/{id}/results?passed=&page=&size=`、`GET /api/evals/results/{id}`（含回合） | |
| `GET /api/evals/cases?q=&tag=&page=&size=`、`POST /api/evals/cases`、`PUT /api/evals/cases/{id}`、`DELETE /api/evals/cases/{id}`、`POST /api/evals/cases/from-turn` `{turnId}` | 评测集 |
| `GET /api/annotations?mode=&label=&q=&agent=&page=&size=`、`GET /api/annotations/candidates?source=eval/turn&q=&agent=&sampleId=&page=&size=`、`POST /api/annotations` `{mode,evalResultId?,turnId,score,label,tags,agreeWithModel,comment,correctedReply,correctedSql,toMemory,toCase}`、`PUT /api/annotations/{id}`、`DELETE /api/annotations/{id}`、`GET /api/annotations/export`、`GET /api/annotations/stats` | `toMemory`：把修正沉淀到用户记忆库（有片段标注时附「回复里被指出的问题」）；`toCase`：加入评测集。返回的标注带 `marks`（片段标注，见下）；`PUT` 不传 `marks` 时保持原值；导出多一列「片段标注」；`stats` 多 `withMarksCount`、`markCount`。`q` 按问题模糊搜索（空格分隔多个词都要出现）；`agent` 按参与的 Agent 的名称 / 标识 / 类型模糊匹配（`AgentLinkService`，关联来自 `agent_run`）；列表每行带 `agents[]` |
| `GET /api/annotations/agents` | 空间里的 Agent（抽样时选）：`[{id, name, kind, identifier}]` |
| `GET /api/annotations/samples`、`GET /api/annotations/samples/preview?source=&agentId=&days=`、`POST /api/annotations/samples` `{source, agentId?, days, percent, limit, name?}`、`DELETE /api/annotations/samples/{id}` | 按比例抽样（表 `annotation_sample`）：从符合条件、还没有人工标注的记录里（最新的最多 20000 条）随机抽 `round(池子 × percent%)` 条，至少 1 条、不超过 `limit`（1~1000）；`percent` 0.1~100，`days` 0 = 不限。批次列表最近 50 个；删批次不删已做的标注。`candidates?sampleId=` 只看这一批 |
| `GET /api/rsi/runs`、`POST /api/rsi/runs` `{name,evalTaskId,maxRounds,targetScore}`、`GET /api/rsi/runs/{id}`（含 `iterations`）、`POST /api/rsi/runs/{id}/stop` | RSI 自迭代 |
| `GET /api/rsi/schedule`、`PUT /api/rsi/schedule` `{enabled,runTime(HH:mm),evalTaskId,maxRounds(1-8),targetScore?}` | RSI 每日定时（每个空间一份，存 `rsi_schedule`）；返回里带 `nextRunAt`、`lastRunAt`、`lastMessage`、`lastRun`。定时发起的运行 `rsi_run.trigger_type = schedule` |

片段标注 `eval_annotation.marks`（问答页上在回复内容上划词打标，`AnnotationService` 校验规整，最多 100 处）：
`[{id, target: answer|insight, kind: good|wrong|number|caliber|baseless|unclear|note, quote, prefix, suffix, start, end, comment?, correction?, at}]`。
`quote` 是选中的原文（最多 1000 字），`prefix` / `suffix` 是前后各至多 32 个字（服务端最多保留 64），`start` / `end` 是在渲染后纯文本（所有文字节点按顺序拼接）里的位置；
前端先按位置核对原文，对不上再按原文 + 前后文重新定位（`frontend/src/components/chat/annotate.ts`）。`good` 以外的类型算「指出问题」，会写进记忆和评测用例的期望要点。

**消息通道 / 文件中心 / 用量**
| 接口 | 说明 |
|---|---|
| `GET /api/channels/types` | 通道适配器描述（可插拔，表单按它渲染） |
| `GET /api/channels`、`POST /api/channels` `{type,name,appId?,appSecret?,settings,isDefault}`、`PUT /api/channels/{id}`、`DELETE /api/channels/{id}`、`GET /api/channels/options` | |
| `POST /api/channels/{id}/test`（只校验凭据，不发消息）、`POST /api/channels/{id}/send` `{title?,text,chatId?}`、`POST /api/channels/{id}/start`、`POST /api/channels/{id}/stop`、`GET /api/channels/status` | |
| `POST /api/internal/channels/{id}/message`（执行器回调）、`POST /api/webhooks/{channelId}/{token}`（通用/钉钉入站） | |
| `GET /api/files?category=&q=&page=&size=`、`POST /api/files`（multipart `file`）、`GET /api/files/{id}/download?token=&spaceId=&inline=1`、`GET /api/files/{id}/text`、`DELETE /api/files/{id}` | |
| `GET /api/usage/summary?days=30&userId=&agentId=&modelRef=&trigger=` | `{totals,byDay[],byAgent[],byModel[],byUser[],byTrigger[],byIntent[],facets:{users[],agents[],models[],triggers[]}}`。四个过滤条件都可以不传；`userId=none` 是没有登录用户的调用（系统 / 消息通道），`modelRef=none` 是没记下模型的调用。`facets` 是这段时间里出现过的取值和次数，给过滤器下拉用 |
| `GET /api/usage/runs?days=&userId=&agentId=&modelRef=&trigger=&purpose=&status=&page=&size=` | 分页 `AgentRun`，过滤条件和 `summary` 一样 |

**指标治理（自动解析 / 治理推送 / 阈值定时任务）**：表 `metric_auto_config`（每空间一行，没有时按默认值）、`metric_parse_run` / `metric_candidate`（解析批次与每个口径的结论）、`metric_task`（`kind` = governance | alert）/ `metric_task_run`；`chat_turn.asker` 记录提问人（`u:用户id`，通道里是 `通道类型:发送人`，启动时由 DataSeeder 补列）。服务：`MetricAutoParseService`（每分钟检查，到点解析前一天；问数时 `metric_draft` 事件在开启自动解析时不再登记，见 `MetricService.autoParseEnabled`）、`MetricTaskService`（每分钟扫到期任务；卡片组装在这里）、`ChannelService.sendCard / renderCard`。

| 接口 | 说明 |
|---|---|
| `GET/PUT /api/metric-auto/config` | `{enabled, runTime, windowDays, uvGt, countGt, singleGt, publishStatus, lastBizDate, running, nextRunAt}` |
| `POST /api/metric-auto/run` `{bizDate}` | 手动解析某一天（默认昨天），返回 `{runId}`；异步执行，一个空间同时只跑一批 |
| `GET /api/metric-auto/runs`、`GET /api/metric-auto/runs/{id}` | 批次列表；批次详情 `{run, candidates[]}`，候选的 `decision` = created / same_exists / below / failed |
| `GET /api/metric-tasks?kind=`、`POST`、`PUT /{id}`、`DELETE /{id}` | 任务增删改；改别人的任务需要「修改空间基础信息」权限。治理推送的 `config`：`{sections, reportIdleDays}`，`sections` 里 `reports` 是低频报表（超过 `reportIdleDays` 天没人打开的已发布报表，7~365，默认 30；按域时只看用到本域指标的报表），只提醒不删除 |
| `POST /api/metric-tasks/preview` | 取数、判断、组卡片并渲染出所选通道的消息体，不发送；带 `id` 预览已保存的任务 |
| `POST /api/metric-tasks/{id}/run`、`GET /api/metric-tasks/{id}/runs` | 立即执行并推送（会真的发消息）；执行记录 |
| `GET /api/public/charts/{name}.png` | 推送用的图表图片（不需要登录，30 天后清理），只在 `GET_PUBLIC_URL` 是公网地址时生成 |

卡片（后端组装，执行器渲染）：`{title, level: alert|warn|ok|info, summary(Markdown), tables:[{title, columns:[{key,label,type:text|number|tag,precision}], rows}], chart:{type:line|bar, title, unit, categories, series, threshold, threshold_label}, link, footer, image_url?}`，tag 单元格为 `{text, color}`。

**指标物化加速**：表 `metric_mv_config`（每空间一行，没有时按默认值：自动建、每小时刷新、最多 4 个维度、基数上限 200）、`metric_mv`（每个指标一行：数据源、视图名 / 库、底表、维度、方案、建视图语句、状态、行数、最近刷新、最近一次验证、口径指纹）。服务 `MetricMvService`：监听 `MetricChangedEvent`（`MetricService.save / delete` 发布），按口径指纹（数据源 + 口径 SQL + 时间字段 + 维度 + 手选维度）决定建 / 重建 / 删；所有建删和查状态都在单线程队列 `metric-mv` 里排队；每分钟查 `building` 的视图，每 10 分钟查其余视图并对账全部指标；视图第一次变成 `ready` 时自动验证一次。数据源删除前调 `dropForPlugin`，空间删除前调 `dropAllForSpace`。

状态：`na`（非 OLAP）/ `nosource` / `inactive`（指标未启用）/ `unsupported`（ClickHouse、外接 MCP、口径不支持等，`message` 写原因）/ `none`（还没建）/ `pending` / `building` / `ready` / `stale`（待刷新）/ `failed` / `skipped`（收益低未自动建）/ `off`（手动关闭，不再自动重建）。前四种和 `none` 不落表，列表接口现算。

| 接口 | 说明 |
|---|---|
| `GET /api/metric-mv` | `{config, items:[{metricId, pluginId, pluginName, engine, olap, defaultSource, status, message, mvName, rowsCount, baseRows, lastRefreshAt, hit, allHit, mvMs, baseMs, same}]}`，指标列表的数据源列和加速列用它 |
| `PUT /api/metric-mv/config` | `{autoCreate, refresh: hourly \| daily@HH:mm \| manual, maxDims, ndvLimit, skipLowGain}`；打开自动建时把空间里的指标排队对账 |
| `GET /api/metric-mv/{metricId}?live=` | 详情 `{metricName, pluginName, engine, olap, canBuild, gate, gateMessage, defaultRefresh, mv: MetricMv}`；`live=true` 顺带查一次视图实时状态 |
| `POST /api/metric-mv/{metricId}/plan` `{dims?, refresh?}` | 预览方案，不建 |
| `POST /api/metric-mv/{metricId}/build` `{dims?, refresh?}` | 建 / 重建（`dims` 不传沿用之前的选择，空数组改回自动挑选），返回详情 |
| `POST /api/metric-mv/{metricId}/refresh?complete=`、`POST /{metricId}/verify` | 立即刷新（Doris 默认 `AUTO` 只算有变化的分区）；验证 |
| `DELETE /api/metric-mv/{metricId}` | 关闭加速：删视图，记 `off` |
| `POST /api/metric-mv/build-all` | 给所有能加速、还没有视图的指标排队建（`off` 的除外）→ `{queued}` |

`GET /api/metrics` 新增参数 `pluginId`：按实际使用的数据源筛（选的是默认数据源时，没指定数据源的指标也算）。

**低频指标自动清理**：`metric_def` 新增 `last_used_at`（真人问数命中 / 试跑 / 定时任务取数 / 自动解析发现同口径）、`last_maintained_at`（修改指标、点「还要用」）、`keep_forever`（指标白名单，原「长期保留」）、`whitelist_reason` / `whitelisted_by` / `whitelisted_at`（白名单的原因、加入人、时间）、`cleanup_at`（待清理的日期），由 DataSeeder 补列；启动时从 `chat_turn.metric_codes` 回填 `last_used_at`（只算 `MetricService.PEOPLE_SOURCES` 来源的会话）。表 `metric_cleanup_config`（每空间一行，默认开启、360 / 30 / 30 天、03:00）、`metric_recycle`（快照 `snapshot` 是指标的完整 JSON，`purge_at` 到期彻底删除）、`metric_cleanup_log`（action = flagged / unflagged / kept / pinned（加入白名单）/ unpinned（移出白名单）/ recycled / restored / purged / rule（指标域设置））、`metric_cleanup_domain`（按指标域的单独设置：`(space_id, domain)` 唯一，`domain` 用 `utf8mb4_bin`、空串 = 未分域；`enabled`，`idle_days` / `grace_days` / `retention_days` 为 NULL 时跟默认；没有这一行的指标域跟默认）。

服务 `MetricCleanupService`：每分钟检查是否到点（每天一次）；最近活跃 = max(created_at, last_used_at, last_maintained_at)；每个指标按所在指标域的规则（`MetricCleanupService.Policy`）算闲置、宽限和回收站保留；白名单、所在指标域不参与、被启用中的阈值任务引用、被其他指标依赖的不清理，也不能手动清理；移进回收站走 `MetricService.delete`（向量、物化视图随 `MetricChangedEvent` 清理）；恢复走 `MetricService.save`，再补回 `use_count / last_used_at / created_by`，并把 `metric_task.metric_id` 改指向新 id。`MetricService.touch(spaceId, codes, people)` / `markUsed(id)` 记使用时间，都显式写回 `updated_at`（问数命中不再刷新「更新时间」）；被标记的指标用过或改过之后发 `MetricChangedEvent`，监听器当场取消标记并记一条清理记录。治理推送的「待治理」里多了「即将自动清理」；白名单指标不进「待治理」，指标域概览写「其中白名单 N 个不参与治理」。自动解析不给白名单指标追加同义词。

| 接口 | 说明 |
|---|---|
| `GET /api/metric-cleanup?domain=` | `{config, nextRunAt, scope, scopePolicy, domains[], stats:{total, idle, flagged, pinned, whitelisted, exempt, neverUsed, recycle}, flagged[], idle[]（按闲置天数倒序，前 50）, whitelist[], recycle[], logs[]（最近 50 条，不分指标域，带 operatorName）}`。不传 `domain` = 全部指标域；`domain=`（空串）= 未分域。`domains[]` 是每个指标域的汇总：`{domain, label, metrics, idle, flagged, whitelisted, exempt, recycle, policy, rule}`。指标行带 `whitelisted`、`whitelistReason`、`idleLimit`、`graceDays`、`ownRule`、`daysToFlag`、`exemptKind`（whitelist / domain / task / lineage）、`exemptReason` |
| `PUT /api/metric-cleanup/config` | 默认设置 `{enabled, idleDays(30~3650), graceDays(0~180), retentionDays(1~365), runTime}`；关掉时取消全部标记，调大闲置天数时取消不再满足条件的标记 |
| `PUT /api/metric-cleanup/domain-rules` `{domain, enabled, idleDays?, graceDays?, retentionDays?}`、`DELETE /api/metric-cleanup/domain-rules?domain=` | 指标域的单独设置（天数为 null = 跟默认，取值范围同上）；`domain` 必须是已有的指标域或空串。保存 / 删除后立刻取消不再满足条件的标记，并记一条 `rule` 清理记录 |
| `POST /api/metric-cleanup/run?dryRun=&domain=` | 立即检查：`dryRun=true` 只预览 → `{dryRun, scope, stats, flag[], unflag[], recycle[], purge[]}`；带 `domain` 时只检查这个指标域，不更新当天的检查日期 |
| `POST /api/metric-cleanup/whitelist` `{metricIds[], reason?}`、`DELETE /api/metric-cleanup/whitelist/{id}` | 加入（一次最多 200 个，原因 ≤ 200 字，正在待清理的同时取消标记）→ `{added, skipped}`；移出（不在白名单里时报错） |
| `POST /api/metric-cleanup/metrics/{id}/keep`、`/pin {on, reason?}`、`/recycle` | 还要用（重新计时）；加入 / 移出白名单（旧接口，保留兼容）；立即移进回收站（白名单、所在指标域不参与、被启用任务监控、被依赖的不行） |
| `POST /api/metric-cleanup/recycle/{id}/restore`、`DELETE /api/metric-cleanup/recycle/{id}` | 恢复（返回新的指标）；彻底删除 |

**指标血缘**：`metric_def.depends_on`（JSON 数组，存指标 id），由 DataSeeder 补列。规则在 `MetricService.checkDepends(spaceId, selfId, type, raw, strict)`：原子指标一律清空；派生指标只能基于原子指标、最多 1 个；复合指标只能依赖派生指标、最多 20 个，`strict=true` 时至少 1 个。类型这样约束后依赖天然是「原子 → 派生 → 复合」的有向无环图，不需要查环。
- `strict=true`：页面上的 `POST /api/metrics`、`PUT /api/metrics/{id}`，不存在、类型不对、数量不对都报 400。
- `strict=false`：`/batch`、AI 自动生成（`registerDraft`）、回收站恢复，不存在或类型不对的依赖直接丢掉，派生指标只留第一个。
- `MetricService.dependents(spaceId, id)` 用 `JSON_CONTAINS(depends_on, id)` 找下游。`delete` 和改 `metricType` 时有下游就报 400（提示被哪些指标依赖）；`MetricCleanupService.exemptions` 把被依赖的指标列为「被指标「x」依赖」，不清理。
- `lineage(spaceId, id)`：从当前指标往上走 `depends_on`、往下走反向依赖（BFS，合计最多 60 个指标，超出时 `truncated=true`）；上游链路里没有依赖的指标再连到它的 `source_tables`（表名按小写去重，显示第一次出现的写法）。
- 治理推送的「待治理」：没有依赖的复合指标（停用的除外）列「缺少依赖」。
- AI 匹配依赖（只匹配，不新造指标）：
  - AI 读取 SQL 登记：`existing` 带 `metric_type`（按使用次数取前 400）；执行器让模型输出 `depends_on`（编码数组），`agents/misc.py:link_depends` 换成 `{code}`（已有指标，编码撞了时先认已有）或 `{index}`（同一批其他指标），后端 `MetricController.draftDeps` 再按类型过滤成草稿的 `deps`。
  - 自动解析：`existing` 带 `metric_type`；`metric_ops._dep_pool` 把原子 / 派生已有指标（最多 300 个）列给模型，模型可以填已有编码或本批其他候选的 key（`c2`）；`link_candidate_depends` 换成 `{code}`（已有，或判成同口径的那个已有指标）/ `{fp}`（本批新登记的候选的口径指纹）。`MetricAutoParseService.execute` 先把 `created` 的候选按原子 → 派生 → 复合登记（`byFp` 记指纹 → 新 id），`register` 解析引用后走宽松校验，再按原顺序写候选记录。

## 2. Python 执行器接口（`executor/`，头 `X-Internal-Token`）

| 接口 | 说明 |
|---|---|
| `GET /health`、`GET /health/deep` | `{ok, embedding:{provider,model,dim,loaded}, milvus:{ok,uri,collection,rows}}` |
| `POST /run`（SSE） | 问数主 Agent，见 §3 |
| `POST /runs/{runId}/cancel` | 停止 |
| `POST /llm/complete` `{model:spec, system?, messages:[{role,content}], max_tokens?, effort?}` | `{text, usage:{input_tokens,output_tokens,cache_read,cache_write}, duration_ms}` |
| `POST /mcp/test` `{server}` | `{ok, server_info, tools:[{name,description,input_schema}], probe:{ok,rows,error}, error, duration_ms}` |
| `POST /mcp/call` `{server, tool, args}` | `{ok, result, data, duration_ms}` |
| `POST /datasource/tables` `{server, database?}` | `{tables:[{database,name,comment,row_count}]}` |
| `POST /datasource/describe` `{server, database, table}` | `{database,table,comment,columns:[{name,type,comment,key}],time_column}` |
| `POST /datasource/query` `{server, sql, max_rows, harness?, time_range?}` | 经 Harness 校验后的只读查询 → `{ok,columns:[{name,type}],rows,row_count,truncated,final_sql,applied,violations,masked,error,duration_ms}` |
| `POST /harness/check` `{sql, ds_type, harness, time_range?}` | `{ok, final_sql, applied, violations, tables}` |
| `POST /embed/index` `{space_id,kind,store_id,owner,ref_id,title,path,text,status?,meta?}` | 切块 → BGE embedding → Milvus；返回 `{chunks,keywords}` |
| `POST /embed/delete` `{kind, store_id?, ref_id?}` | `{deleted}` |
| `POST /embed/search` `{space_id,query,kinds?,store_ids?,statuses?,top_k}` | `{model,dim,results:[{kind,store_id,owner,ref_id,title,path,chunk_index,text,score,status,meta}]}` |
| `POST /docs/convert` `{file_path}` | xlsx/csv → Markdown 表格文本 `{text}` |
| `POST /metrics/extract` `{model, sql, ds_type, hint?, tables?, existing?:[{code,name,metric_type}]}` | AI 读取 SQL 登记指标 → `{metrics:[{..., depends_on:[{code}\|{index}]}], usage}` |
| `POST /metrics/auto-parse` `{model, ds_type, thresholds, occurrences:[{turn_id, asker, question, created_at, metric}], existing:[{..., metric_type}], domains}` | 按提问频次自动解析：口径指纹归并 + 阈值 + 同口径识别 + 模型区分命名 + 依赖匹配 → `{candidates, stats, usage, errors}`；`created` 候选的 `metric.depends_on` 是 `[{code}\|{fp}]`（`metric_ops.py`） |
| `POST /metrics/series` `{server, metric:{caliber_sql, time_column, source_tables}, start, end, dimension?, custom_sql?, harness, user}` | 口径 SQL 改写成按天（再按一个维度）汇总并执行 → `{ok, columns:[dt, dim?, value], rows, final_sql, dim_label}` |
| `POST /metrics/breakdown` `{server, metrics:[{key, name, caliber_sql, time_column, source_tables}], dims:[字段\|"__date"], filters, start, end, time_kind?, levels?:[[dims 下标]], harness, user, max_rows}` | 报表指标图表取数：每个指标的口径 SQL 按每一层的维度改写成分组汇总，经过 Harness 后执行（同时最多 3 条），各指标的结果按维度值对齐 → `{ok, levels:[{dims, rows:[[维度值…, 各指标值…]], truncated}], sqls, errors:[{metric, error}], notes, masked, error?}`；日期统一成 `yyyy-mm-dd`，有日期维度时按日期升序，否则按第一个指标降序（`metric_ops.py`） |
| `POST /metrics/mv/plan` `{server, metric:{id, code, name, caliber_sql, time_column, dimensions}, options:{dims?, max_dims, ndv_limit, combo_limit, refresh}}` | 分析口径、算维度基数、生成建视图语句（不执行）→ `{supported, reason, engine, mv_name, mv_database, base_table, time_column, time_kind, partitioned, dims, candidates, distinct, aggs, conds, definition, ddl, est_rows_30d, base_rows_30d, notes}`（`metric_mv.py`） |
| `POST /metrics/mv/create` `{…plan 的参数, plan?, replace, drop_first?}` | 建视图（经内置 SQL 服务的 `manage_mv`）→ plan 的字段 + `{created, error?}` |
| `POST /metrics/mv/drop`、`/metrics/mv/refresh` `{server, mv_database, mv_name, complete?}` | `{ok, error?}` |
| `POST /metrics/mv/status` `{server, mv_database, mv_name, base_table}` | `{exists, state: building \| ready \| stale \| failed \| missing \| unknown, refresh_state, last_refresh_ago_s, error, rows, base_rows}`（Doris 读 `mv_infos()` / `tasks()`，StarRocks 读 `information_schema.materialized_views`） |
| `POST /metrics/mv/verify` `{server, metric, mv:{mv_name, time_kind, dims}}` | 三类典型查询：EXPLAIN 看是否命中，开 / 关改写各跑两次比耗时（Doris 上关掉 `enable_sql_cache`），核对结果 → `{hit, all_hit, same, mv_ms, base_ms, queries:[{label, sql, hit, mv_ms, base_ms, same, rows, error}]}` |
| `POST /charts/render` `{chart}` | 图表画成 PNG（matplotlib + 文泉驿微米黑）→ `{png_base64}` |
| `POST /channels/send-card` `{channel, chat_id, card}`、`POST /channels/render-card` `{type, card}` | 推送卡片 / 只渲染不发送（预览），各通道的格式见 `channels/cards.py` |
| `POST /memory/reflect` `{models, space_id, turns, user_store_ids, llm_store_ids, agent_config}` | 记忆 Agent 反思 → `{ops:[{op,target_id,title,category,content,tags,confidence,reason}], usage, duration_ms}` |
| `POST /memory/merge` `{models, human:{title,content}, llm:{title,content}}` | `{title,content,reason,usage}` |
| `POST /memory/propose` `{models, space_id, failures, user_store_ids, llm_store_ids}` | RSI 候选记忆 → `{ops:[...], usage}` |
| `POST /eval/judge` `{model, criteria?, pass_score, turn, expected?, server?, harness?}` | `{score,passed,result_match,dimensions,summary,issues,suggestions,improved_reply,usage,duration_ms}` |
| `POST /summary` `{models, turns, title?, kind?}` | 上下文总结 → `{title, summary, usage}`；`kind: "report"` 用报表导读的提示词（短，不逐个组件复述数据） |
| `POST /query/edit/parse` `{server, sql（AI 原始 SQL）, step, columns?, label_chart?, harness, user}` | 把 SQL 拆成查询条件（`query_edit.py`）：单表 → `table`；外层查子查询 → `subquery`（字段是子查询的输出列，子查询里的时间可改）；其他 → `result`（在结果上选列 / 过滤 / 排序 / TopN）。Harness 的行级条件、窗口函数派生列上的条件归为锁定的 `fixed` |
| `POST /query/edit/run` `{…parse 的参数, spec, chart?, table?, today}` | 用原始 SQL 重新拆解、校验 spec（字段必须存在，复杂计算和原样条件只能删不能加，取值转义），生成 SQL，经 Harness 执行（时间跨度超限自动收窄），重建图表 / 明细表 → `{ok, sql, final_sql, applied, masked, columns, rows, row_count, chart?, table?, step_patch, spec, notes}` |
| `POST /query/edit/values` `{…parse 的参数, field, keyword?, today}` | 取值候选 → `{values:[{value, count}]}` |
| `POST /snapshot/refresh` `{payload, item_type, servers:{数据源键: spec, "": 默认}, harness, user, shift_days?, today}` | 收藏快照重新取数 → `{ok, payload, shift_days, notes}` 或 `{ok:false, error}`。按 `run_steps`（没有则 `sql_steps`）原顺序重跑，仍然经过 Harness；带 `template` 的步骤重新绑定上一步的键；`shift_days ≠ 0` 时平移 SQL 里的日期字面量；最后用 `charts.build_view` / `build_chart` 重建图表、明细表、关键数字。请求里带 `title`（收藏标题）时，标题、图表标题、步骤标题里写着的日期（`2026-11-24`）会跟着一起平移，新标题在响应的 `title` 里 |
| `GET /cli/presets`、`POST /cli/test` `{tool}`、`POST /cli/run` `{tool, args, confirm?}`、`POST /cli/help` `{tool, args?}`、`POST /cli/forget` `{tool}` | CLI 工具（`app/cli_tools.py`）：`tool` = `CliService.spec` 给出的 `{id, space_id, key, preset, command, max_risk, config, secret}`。判级、放行都在这里。飞书 CLI 在执行器里运行，目录在 `data/cli/{space}/{id}/`；自定义 CLI 经共用卷里的 Unix 套接字（`GET_CLI_SANDBOX_SOCK`）交给 `cli-sandbox` 容器（`app/cli_sandbox.py`）运行，每个工具用自己的 uid 和家目录 `/sandbox/home/t{id}` |
| `GET /channels/types`、`POST /channels/test` `{channel}`、`POST /channels/send` `{channel, chat_id?, title?, text, link?}`、`POST /channels/start` / `stop`、`GET /channels/status` | 消息通道适配器（飞书 / 企业微信 / 钉钉 / Webhook） |

`usage` 统一为 `{input_tokens, output_tokens, cache_read, cache_write, model_calls}`。

**模型 spec**（`ModelService.toExecutorSpec`）：`{ref, provider, model, base_url, api_key, api_type, max_tokens, level, extra}`。

**MCP 数据源 spec**（`McpService.executorSpec`）：
```json
{"id": 3, "key": "doris-ecom", "name": "Doris 商家数仓", "ds_type": "doris",
 "transport": "builtin | stdio | streamable-http | sse",
 "endpoint": "http://host:port/mcp", "headers": {},
 "command": "python", "args": ["-m", "app.mcp_servers.sql_server"],
 "env": {"GET_DS_DIALECT": "doris", "GET_DS_HOST": "...", "GET_DS_PORT": "9030", "GET_DS_USER": "root", "GET_DS_PASSWORD": "...", "GET_DS_DATABASE": "ecom_dw"},
 "database": "ecom_dw", "timeout": 120,
 "tool_map": {"query": {"tool": "run_query", "sql_arg": "sql", "max_rows_arg": "max_rows", "args": {}},
              "list_tables": {"tool": "list_tables", "db_arg": "database"},
              "describe_table": {"tool": "describe_table", "db_arg": "database", "table_arg": "table"},
              "export_csv": {"tool": "export_csv"}}}
```
`transport=builtin` 时由执行器用自身 Python 以 stdio 拉起内置 SQL MCP Server；外部 MCP Server 通过 `tool_map` 适配工具名与参数名。界面上 builtin 叫「直连数据库」（卡片标签「直连」），其余三种归在「通过 MCP Server 接入」下（标签「MCP · stdio」「MCP · streamable-http」「MCP · sse」）。

## 3. 问数主 Agent 协议

### 3.1 `/run` 请求
```json
{"run_id": 12, "turn_id": 34, "session_id": "...", "space_id": "...", "trigger": "web",
 "question": "最近7天咨询工单量", "overrides": null,
 "history": [{"turn_id": 30, "question": "...", "rewritten": "...", "intent": "metric", "answer": "...",
              "metrics": [{"code": "m_x", "name": "..."}], "time_range": {}, "filters": [], "sql": ["..."]}],
 "user": {"id": 1, "username": "a", "display_name": "A", "role": "owner", "attrs": {}},
 "models": [{"...模型 spec": ""}], "agent": {"id": "...", "config": {}},
 "servers": [{"...MCP 数据源 spec": ""}],
 "tables": [{"plugin_id": 3, "server_key": "doris-ecom", "database": "ecom_dw", "table": "t", "comment": "", "time_column": "pt"}],
 "memory": {"user_store_ids": [], "llm_store_ids": [], "statuses": ["active"], "top_k": 8, "min_score": 0.45},
 "skills": [{"id": "", "name": "", "description": "", "trigger_words": [], "content": ""}],
 "harness": {"rules": [{"id": 1, "name": "", "rule_type": "", "table_pattern": "", "config": {}}], "sensitive": false, "export": true},
 "options": {"preview_rows": 200, "export_rows": 100000, "export_dir": "/abs/data/files/<space>/artifact/<session>"},
 "today": "2026-11-30", "now": "2026-11-30 14:30:00", "timezone": "Asia/Shanghai", "timeout_seconds": 600}
```

### 3.2 事件（SSE `data:` 一行一个 JSON）
| type | 字段 | 后端处理 |
|---|---|---|
| `step` | `key,title,status(running/ok/error),detail?,duration_ms?` | 落 `session_event`（type=step，name=key），同 key 的后续状态更新同一条 |
| `model` | `name,purpose,input_tokens,output_tokens,cache_read,cache_write,duration_ms` | 落 `session_event`（type=model），累计用量 |
| `tool_start` / `tool_end` | `call_id,name,args` / `call_id,name,result,status,duration_ms` | 落 `session_event`（type=tool） |
| `delta` | `block(answer/insight),text` | 不落库，转发给前端 |
| `metric_draft` | `metric` | `MetricService.registerDraft(..., "ai_generated", ...)` |
| `artifact` | `name,path,mime,rows` | 登记 `file_info`（category=artifact），回填 `result.table.csv.file_id` |
| `result` | `payload` | 写入 `chat_turn.result` |
| `done` | `status(success/failed/stopped),final_text,error` | 收尾：更新 `chat_turn`/`agent_run`/`chat_session`，异步触发记忆 Agent |

步骤 key 依次为：`embedding`（问题向量化）→ `retrieve`（检索指标/表/记忆/Skill）→ `intent`（意图识别）→ `metadata`（读取指标元数据，缺失则 AI 生成）→ `harness`（数据过滤）→ `plan`（生成查询计划与 SQL）→ `query`（分段执行，含 SQL 校验）→ `render`（整理图表与表格）→ `insight`（分析建议与话术）。

### 3.3 结果 payload（`chat_turn.result`）
```json
{"version": 1, "intent": "metric | detail | analysis | chat | summary",
 "question": "", "rewritten": "", "answer": "Markdown 话术",
 "time_range": {"label": "最近7天", "start": "2026-11-24", "end": "2026-11-30", "grain": "day", "days": 7},
 "filters": [{"table": "", "column": "", "op": "=", "value": "", "label": "", "source": "user | harness | memory | default"}],
 "metrics": [{"id": 12, "code": "m_x", "name": "", "unit": "", "metric_type": "atomic", "period": "day", "domain": "",
              "caliber": "", "caliber_sql": "", "dimensions": [], "source_tables": [], "security_level": "L1",
              "source": "manual | ai_generated | sql_import", "is_new": false}],
 "kpis": [{"key": "total | compare | peak | trough | 步骤id:列名", "label": "合计", "value": 123, "unit": "单", "sub": "日均 17.6", "trend": "up | down | flat"}],
 "charts": [{"id": "c1", "type": "line", "alt_types": ["line", "bar"], "title": "", "x_label": "", "unit": "",
             "categories": [], "series": [{"name": "", "data": []}], "extra_series": [], "source_step": "s1"}],
 "sql_steps": [{"id": "s1", "purpose": "trend | breakdown | total | compare | detail | lookup", "title": "", "server": "",
                "database": "", "sql": "最终执行的 SQL", "explain": "自然语言翻译", "rows": 7, "duration_ms": 35, "applied": [],
                "template": null, "x": "pt", "y": ["cnt"], "y_labels": ["工单量"], "x_label": "日期", "unit": "单"}],
 "combine": null, "kpi_meta": {"name": "工单量", "unit": "单", "additive": true},
 "table": {"title": "", "columns": [{"name": "", "label": "", "type": ""}], "rows": [[]], "total": 1234, "shown": 200,
           "truncated": true, "masked": [], "csv": {"file_id": "", "name": "", "rows": 1234, "capped": false}},
 "insight": {"text": "Markdown 分析建议"}, "guess": ["", "", ""],
 "skills_used": [], "memory_used": [{"owner": "user | llm", "ref_id": "", "title": "", "score": 0.7}],
 "notes": [], "usage": {"input_tokens": 0, "output_tokens": 0, "model_calls": 3, "tool_calls": 4, "duration_ms": 0}}
```
页面布局：**指标/分析** → 左上① 图表（趋势/柱状/饼图/折线/帕累托可切换）、左上② 指标口径、右上① 指标分析建议、右上② 猜你想问（3 条）；
**明细** → 左上① 本次查询 SQL 翻译、右上① 建议、右上② 猜你想问，下方 Excel 式表格（前 200 条）+ 完整 CSV 下载。

`sql_steps[].template`：按键关联的步骤在代入上一步结果之前的 SQL（带 `{{s1.col}}`），只有这类步骤才有；被模型修复过的步骤不保存。`x / y / y_labels / x_label / unit` 是规划时给图表定的类目、系列和名称。这几项都是给收藏「重新取数」用的。

`edits`：二次编辑过的步骤，`{步骤 id: {spec, edited_at, edited_by, count, notes, original: {step, charts, table?}}}`。编辑后 `sql_steps` 里那一步的 `sql / applied / rows / explain / x / y / y_labels / x_label` 换成编辑后的（`edited: true`），对应的图表（同 id）、明细表一起替换；`original` 是第一次编辑前 AI 的版本，恢复时整体换回。编辑后的图表多了 `raw {columns, rows}`（完整结果，表格视图和数据总结用）、`measures_meta [{label, agg}]`，两个分组时有 `pivot {x, by, measure, agg}`，画图时的说明在 `note`。

`combine`：只有跨表分段查询才有，`{left, right, on:[[左键, 右键]], how, title, rows, explain, purpose, x, y, y_labels, x_label}`——说明 `sql_steps` 里的两步结果是怎样在内存里合并的。合并结果没有单条 SQL，重新取数时两步各自重跑后再合并。

`kpi_meta`：关键数字的指标名、单位，以及数量能不能相加（决定合计能不能用趋势求和、要不要给日均）。

**Harness 规则 `config`**：`row_limit {preview, export}`；`time_filter {defaultDays, maxDays, exemptTables:["dim_*"]}`（`exemptTables` 里的维表不按问题的时间范围过滤）；`join_policy {mode: segmented|allow}`；`column_mask {patterns[], exemptPerm}`；`column_deny {patterns[]}`；`row_filter {column, op, value, onMissing}`（`value` 支持 `{{user.attrs.x}}`）；`memory_filter {minScore, topK, maxChars, humanFirst}`。

**收藏 `payload`**：`{itemType, question, rewritten?, turn_intent?, chart?, chart_type?, table?, text?, sql_steps?, run_steps?, combine?, kpi_meta?, kpis?, metrics?, time_range?, filters?, server_key?, refreshed_at?, refresh_notes?}`——从回合结果里截取对应片段。
`sql_steps` 是展示用的（这条收藏自己的那一步；合并结果是参与合并的两步），`run_steps` 是重新取数用的（那一轮的全部步骤：关键数字要靠合计 / 上一周期那几步重算）。没有 `run_steps` 的是旧收藏，只重跑 `sql_steps`，算不出来的关键数字会被去掉。

**报表 `layout`**（12 列栅格，数组顺序就是摆放顺序）：
```json
[{"id": "w3f9…", "type": "favorite | kpi | text | section | metric", "favoriteId": 12, "tab": "tabA", "span": 6, "height": 300,
  "title": "", "desc": "", "chartType": "bar | line | pie | … | trend | funnel | rank", "hideHeader": false,
  "options": {"hiddenSeries": [], "sort": "desc | asc | name", "topN": 5, "foldOther": true, "labels": "on | off",
              "extremes": true, "filters": [{"field": "工单量", "op": ">", "value": "100"}],
              "columns": ["列名"], "rows": 20, "kpis": ["total", "peak"], "text": "Markdown", "level": 1}}]
```
`span` 1~12，`height` 80~900（px）。`options` 只影响这张报表里的展示，由前端在渲染时套到快照上（`api/report.ts` 的 `applyChartOptions` / `applyTableOptions`），不改收藏。
- `tab`：所在 Tab 页的 id（`[A-Za-z0-9_-]`，最多 40 个字符）；不在 `config.tabs` 里的按第一页处理，前端下次保存时归到第一页。没有 Tab 页时不带。
- `chartType` 里 `trend`（指标趋势卡）/ `funnel`（漏斗图）/ `rank`（排行榜）是报表专用的展示形式，用的还是收藏里的 `chart`，由前端组件画（不走 ECharts）。
- `options.filters`：最多 10 条，`op` 是 `> >= < <= = != contains notcontains in null notnull`；`in` 的 `value` 用逗号（中英文都行）、顿号、分号分隔；
  `null` / `notnull` 不带 `value`，其余 `value` 为空的条件保存时丢掉。字段是图表的维度名（`x_label`，没有时叫「维度」）和系列名，或表格的列名；对不上的条件不生效。
- `options.extremes`：折线 / 柱状图标出每个系列的最高、最低值。
- `section`（章节）：没有 `favoriteId`，`title` / `desc` 是章节标题和说明，`options.level` 1 = 一级章节、2 = 二级小节；高度由内容决定，`height` 只占位。
- `metric`（指标图表）：没有 `favoriteId`，数据不是快照，打开时用 `POST /api/report-metrics/query` 以查看人身份现查。`chartType` 是 `bar | line | pie | detail | pivot`（别的值存成 `bar`）。
  `options.query` = `{metrics:[{id, code?, name?, unit?, type?}], dims:[{field, label?}], colDims?:[{field, label?}], range:{mode:"recent", days, end:"yesterday"|"today"} | {mode:"fixed", start, end}, totals?}`：
  指标最多 6 个（按 id 去重），`dims` 最多 3 个、`colDims` 最多 1 个且不和 `dims` 重复，字段名是 `__date` 或标识符（转小写），`recent.days` 限在 1~366。
  保存时只规整结构，合不合规范在取数时校验（见 `/api/report-metrics/query`）。各展示形式怎么用这些字段在前端 `api/report.ts` 的 `metricDims`：
  柱状 / 折线 `dims[0]` 是类别轴，只有 1 个指标时 `colDims[0]` 拆系列；饼图 `dims[0]` + 第一个指标；明细表 `dims` + `colDims` 前 3 个；交叉表 `dims` 前 2 个是行、`colDims[0]` 是列，`totals` 默认开（小计、总计）。
  `options.filters` 的 `field` 写维度名称或指标名称：落在维度上的转成查询条件（`metricServerFilters`），落在指标上的在结果上过滤；`sort / topN / labels / extremes / rows` 同其他图表。
  AI 总结和对外 MCP 的 `get_report` 读到这类组件时同样现查一次，给出前 30 行。

**报表 `config`**（整张报表的设置，`report.config`，JSON，可以为 `null`）：
```json
{"tabs": [{"id": "tabA", "title": "总览"}, {"id": "tabB", "title": "渠道", "filters": [{"field": "渠道", "op": "notcontains", "value": "线下"}]}],
 "tabStyle": "underline | divider | block | capsule", "toc": {"show": true},
 "filters": [{"id": "f1", "title": "渠道", "type": "text", "bind": [{"w": "w2", "field": "渠道"}, {"w": "w4", "field": "渠道"}], "def": {"op": "in", "values": ["抖音", "淘宝"]}},
             {"id": "f2", "title": "日期", "type": "date", "bind": [{"w": "w1", "field": "日期"}, {"w": "m1", "field": "__date"}], "def": {"mode": "recent", "days": 7, "end": "yesterday"}}]}
```
`tabs` 最多 20 页，`id` 同 `layout[].tab` 的规则，`title` 最多 30 个字（空的叫「Tab N」）；少于 2 页时前端不显示 Tab 栏，保存时也不带 `tabs`。
`tabs[].filters` 同 `options.filters`，对这一页里含有该字段的组件生效（和组件自己的过滤条件是「并且」）。`toc.show` 默认显示报表层级目录（有章节时）。
AI 总结和对外 MCP 的 `get_report` 给出的组件说明里会带上组件和所在页的过滤条件、展示形式（趋势卡 / 漏斗 / 排行榜），避免拿全量数据说事。

`filters` 是**报表筛选器**（查询控件，显示在报表顶部的筛选栏），后端规整在 `ReportFilters.sanitize`，前端对应 `api/report.ts` 的 `normReportFilters`：
- 最多 20 个（超过整次保存报错）；`id` 同 `tabs[].id` 的规则，重复的丢掉；`title` 最多 30 个字（空的叫「筛选器 N」）；`type` 是 `date | number | text`，别的值整条丢掉。
- `bind` 每个组件最多一条、最多 60 条：`w` 是组件 id，只能指向 `favorite` / `metric` 组件（保存时按这次的 `layout` 去掉指向别的类型或已删除组件的绑定）；
  `field` 是用这个组件的哪个字段（最多 128 字）：收藏的图表是维度名或系列名、表格是列名；指标图表是 `__date`（数据时间）、指标名称或维度名称。
- `def` 默认值，可选；不完整、不合法时丢掉（= 看全部）：
  - date：`{mode:"recent", days:1~366, end:"yesterday"|"today"}` | `{mode:"month", offset:0 本月 / -1 上月 … -24}`（本月截至今天）| `{mode:"fixed", start, end}`（`yyyy-MM-dd`，start ≤ end）；
  - number：`{op:"between"|">="|">"|"<="|"<"|"="|"!=", a?, b?}`，`between` 可以只填一头（= 大于等于 / 小于等于），其余只用 `a`；整数、小数都行，千分位逗号保存时去掉；
  - text：`{op:"in"|"notin"|"contains"|"notcontains", values:[...]}`，`in` / `notin` 最多 200 个值（去重），`contains` / `notcontains` 只用第一个。
- 查看报表的人在筛选栏改的值只在自己的页面上生效、不保存，「恢复默认」回到 `def`；作者搭建时可以在筛选栏里「设为默认值」。

筛选器怎么落到组件上（前端 `filterEffect`，后端 `ReportFilters.cond / metricRange` 与之一致）：变成组件的附加过滤条件，和组件自己、所在 Tab 页的条件是「并且」。
- 日期 → `{op:"daterange", value:"start~end"}`：单元格能认成日期 / 日期时间 / 周 / 月 / 季度 / 年的，和区间有重叠就保留，认不出的筛掉；
  数值 → `{op:"between", value:"a~b"}`（可以只有一头）或比较运算；文本 → `in` / `notin`（带 `values` 数组，值里有逗号也不会拆错）或 `contains` / `notcontains`。
  `daterange`、`between`、`notin` 只在运行时出现，不会存进 `options.filters` / `tabs[].filters`。
- 收藏的图表、表格只在快照里筛，日期筛选只能缩小到快照里已有的日期；组件标题栏的时间范围显示快照范围和筛选范围的重叠部分。
  收藏数据里没写年份的日期（问数的趋势图同一年内只存 `11-24`；也认 `11/24`、`11月24日`，不认 `11.24`，免得把小数当日期）
  按收藏的时间范围推断年份（`yearRef`：有 `time_range` 用它，没有时用 `refreshed_at` 或收藏时间往前一年；跨年的范围里 `12-28` 归上一年、`01-02` 归下一年）。
  前端给收藏组件的 `daterange` 条件带上 `ref:"起~止"` 做年份参照，同样只在运行时出现。
- 指标图表绑定 `__date` 时不加条件，而是用筛选的日期替换组件自己的时间范围（最近 N 天仍按日期滚动，其余换成固定起止，最长一年）；
  文本条件落在维度上进查询（`metricServerFilters`），数值条件落在指标上在结果上过滤。
- AI 总结和对外 MCP 的 `get_report` 按各筛选器的**默认值**读数：组件说明里写「报表筛选器「X」默认：字段 …」，指标图表按默认值现查并过滤；大纲（outline）里列出筛选器的名称、类型、默认值和绑定的组件数。
`text` 组件没有 `favoriteId`；`kpi` 组件取收藏里的 `kpis`，`options.kpis` 按关键数字的 `key` 挑选（数据刷新后某一项没有了也不会错位；早期保存的是下标，仍然兼容）。后端保存时会校验类型、范围和收藏的归属，缺失或重复的 `id` 会重新生成。

## 4. 记忆体系

- 两类库：`memory_store.kind = user`（用户记忆库，人工维护）/ `llm`（大模型记忆库）。
- 两类 Agent：问数主 Agent **只读**两类库；**只有记忆 Agent 能写大模型记忆库**，与主链路完全分开（独立接口、独立线程池、独立 `agent_run`）。
- 大模型记忆库先拷贝用户记忆库（`source=copied`，记录 `origin_doc_id/origin_version`），再由记忆 Agent 在每轮问数后反思、在 RSI 中依据评测失败用例自迭代；每次改动写 `memory_revision`，可回滚。
- 每次读知识库都同时检索人工库与大模型库；冲突时以人工库为准（同源未改动的拷贝会去重）。
- Milvus 单集合 `get_knowledge`：`kind = memory | metric | table | skill`，`owner = user | llm | system`，`status = active | candidate`。

## 5. 前端（Vue 3 + Vite + TS + Pinia + lucide-vue-next + ECharts）

- 设计系统：`src/styles/base.css`，颜色只用 CSS 变量；主题由 `src/stores/ui.ts` 管理：`theme`（system/light/dark）× `preset`（六组预置配色的键，或 `custom`）× `custom {main, second}`（自选的两个颜色）× `layout`（side = 左右导航 / top = 上下导航）× `nav`（color = 导航栏主色铺底 / light = 浅底）× `size`（default/large）× `font`（auto/sans/serif）× `radius`，保存到 `PUT /api/auth/me {prefs}`。配色由 `src/theme/palette.ts` 的 `deriveTokens(两个颜色, 明暗, 导航栏样式)` 推导出 `--primary / --accent / --n-* / --text* / --side-*（导航栏）/ --poster-*（海报）/ --logo-*`，写到 `<html>` 的行内样式；其余写成 `data-theme / data-layout / data-nav / data-size / data-font / data-radius`。头像用 `UserAvatar`（`tone="nav"` 用在导航栏里）。组件里只用变量，不写死颜色、不用渐变。
- 导航在 `src/layouts/MainLayout.vue`，两种布局共用脚本顶部的 `nav` 数组（分组 / 路径 / 名称 / 一句话说明 `desc` / 图标 / 权限点），加菜单只改这一处；`desc` 只在上下导航的下拉里显示。按 `prefs.layout` 渲染左边的 `aside.sidebar`（左右导航）或内容区上方的 `header.topnav`（上下导航），内容区 `section.content` 在两种布局里是同一个节点，切换布局不会重新挂载页面。上下导航：分组标签条 `.tn-tabs` 里的 `.tn-glide` 由 `placeTabGlide()` 定位；下拉 `.tn-menu` 挂在顶栏上（不放进可横向滚动的标签条），`menu.by` 区分悬停打开（移开即收）和点开 / 键盘打开（点别处或 Esc 才收）；`.shell.top` 把 `--topbar-h` 改成顶栏高度 `--topnav-h`，页面里按顶栏高度算尺寸的地方跟着变。左右导航的侧栏菜单：选中高亮是一块绝对定位的 `.nav-glide`，位置由 `placeGlide()` 量当前项得到，`ResizeObserver` 在分组展开 / 收起时让它跟着走；分组收起状态存 `localStorage` 的 `get.nav.closed`。菜单里的半透明色（小圆、容器、悬停）都用 `color-mix` 从 `--side-strong` 透出来，换配色不用另外调。导航栏的收起状态是 `stores/ui.ts` 的 `sidebarCollapsed`（`localStorage` 的 `get.sidebar`）：宽屏下对应 `.shell.rail`（收成图标栏，宽度 `--rail-w`），760px 及以下对应 `.shell.collapsed`（整个藏起来）；图标栏里的名字提示是一个 `position: fixed` 的 `.rail-tip`，由 `showTip()` 定位；图标栏里分组一律按展开渲染（`isClosed()` 里判断），记下来的分组收起状态不动。`BrandMark` / `UserAvatar` 这类子组件的根节点会吃到父组件的 scoped 样式，根节点类名不要和布局里的类名（如 `.nav`）重名。
- 通用类：`.page .page-head .page-title .page-sub .page-actions .toolbar .btn .btn-primary .btn-sm .btn-ghost .btn-soft .btn-danger-ghost .icon-btn .input .textarea .field .form-row .form-row-3 .tag .tag-green/blue/orange/red/purple/cyan .table-wrap .table .segmented .tabs .card .card-pad .card-head .empty .empty-box .notice .md .code-block .code-soft`。
- 组件 `src/components/ui/`：`Modal`（open,title,subtitle,width；slots default/footer）、`Drawer`（open,title,width）、`Select`（v-model, options `{label,value,sub?}`, placeholder, searchable, size）、`Switch`（v-model）、`Pagination`（page,size,total；emit change）、`SearchInput`（v-model）、`Empty`（title, description, icon）、`MarkdownView`（source, compact）、`TagsInput`（v-model: string[]）、`JsonEditor`（v-model: string, rows）、`toast.ts`（`toast.success/error/warning`、`await confirm({title,message,danger})`）。
- 图表：`src/components/chart/ChartView.vue`（props: `chart`，`type?` 覆盖类型，`height`），表格：`src/components/chart/DataTable.vue`（props: `columns, rows, maxHeight`）。
- HTTP：`import { http, authedUrl, openStream } from '@/api/http'`；每个模块写自己的 `src/api/<module>.ts`。
- 权限：`const auth = useAuth()`，`auth.can('metric:edit')` 控制按钮。
- 格式化：`@/utils/format`（`fmtTime, fmtDate, ago, bytes, kfmt, thousands, duration, shortId, copyText`）。
- 页面根元素 `<div class="page">`；中文界面；所有交互真实调用后端，不写死假数据。
