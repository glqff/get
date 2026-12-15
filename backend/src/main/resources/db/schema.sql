-- GET（Chat BI 平台）MySQL schema，数据库：get_ai
-- 库表参考 CloudAI：所有业务表带 space_id 做空间隔离；时间统一 DATETIME(3)；JSON 字段用 JSON 类型。
-- 与 CloudAI 同名的表保持同样的语义（sys_user/space/space_role/space_member/model_provider/model_def/agent/
-- chat_session/session_event/agent_run/skill/skill_version/tool_plugin/tool_item/message_channel/file_info/
-- memory_store/memory_doc/eval_task/eval_run/eval_result/eval_annotation），在此基础上增加 Chat BI 专属表
-- （chat_turn/table_meta/metric_def/harness_rule/memory_revision/favorite/report/eval_case/rsi_run/rsi_iteration）。

-- ------------------------------------------------------------------ 用户 / 空间 / 权限

CREATE TABLE IF NOT EXISTS sys_user (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  username      VARCHAR(64)  NOT NULL UNIQUE COMMENT '登录用户名',
  email         VARCHAR(128) NOT NULL UNIQUE COMMENT '注册邮箱',
  display_name  VARCHAR(64)  NOT NULL COMMENT '显示名',
  password_hash VARCHAR(128) NOT NULL,
  avatar        VARCHAR(512) NULL,
  is_admin      TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '平台系统管理员',
  status        VARCHAR(16)  NOT NULL DEFAULT 'active',
  prefs         JSON         NULL COMMENT '个人偏好：{theme, preset, font, radius}',
  last_login_at DATETIME(3)  NULL,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) COMMENT '用户表';

CREATE TABLE IF NOT EXISTS space (
  id          VARCHAR(36)  PRIMARY KEY,
  name        VARCHAR(64)  NOT NULL,
  description VARCHAR(512) NULL,
  type        VARCHAR(16)  NOT NULL DEFAULT 'team' COMMENT 'team/personal',
  owner_id    BIGINT       NOT NULL,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) COMMENT '空间表';

CREATE TABLE IF NOT EXISTS space_role (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id    VARCHAR(36)  NULL COMMENT 'NULL 表示系统内置角色（全平台共用）；系统角色在某个空间里改过 / 删过时，这个空间有一行同标识的覆盖记录',
  code        VARCHAR(64)  NOT NULL,
  name        VARCHAR(64)  NOT NULL,
  description VARCHAR(256) NULL,
  permissions JSON         NOT NULL COMMENT '权限点数组',
  is_system   TINYINT(1)   NOT NULL DEFAULT 0,
  hidden      TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '空间里删掉的系统角色：只在这个空间不显示、不能再分配，可以恢复',
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_space_code (space_id, code)
) COMMENT '空间角色（含自定义角色）';

CREATE TABLE IF NOT EXISTS space_member (
  id        BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id  VARCHAR(36) NOT NULL,
  user_id   BIGINT      NOT NULL,
  role_code VARCHAR(64) NOT NULL,
  attrs     JSON        NULL COMMENT '成员数据属性，如 {"seller_id":"10023"}，供 Harness 行级过滤模板引用',
  joined_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_space_user (space_id, user_id),
  KEY idx_user (user_id)
) COMMENT '空间成员';

-- ------------------------------------------------------------------ 模型配置

CREATE TABLE IF NOT EXISTS model_provider (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id       VARCHAR(36)  NOT NULL,
  provider_key   VARCHAR(64)  NOT NULL,
  name           VARCHAR(128) NOT NULL,
  base_url       VARCHAR(512) NOT NULL,
  api_key_enc    TEXT         NULL COMMENT 'AES 加密',
  api_type       VARCHAR(32)  NOT NULL DEFAULT 'anthropic' COMMENT 'anthropic/openai-completions/openai-responses',
  status         VARCHAR(16)  NOT NULL DEFAULT 'available',
  created_by     BIGINT       NULL,
  created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_space_key (space_id, provider_key)
) COMMENT '模型 Provider';

CREATE TABLE IF NOT EXISTS model_def (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  provider_id    BIGINT       NOT NULL,
  model_id       VARCHAR(128) NOT NULL,
  display_name   VARCHAR(128) NULL,
  level          VARCHAR(16)  NOT NULL DEFAULT 'medium' COMMENT '推理强度 low/medium/high/xhigh/max',
  context_window INT          NOT NULL DEFAULT 200000,
  max_tokens     INT          NOT NULL DEFAULT 16000,
  input_price    DECIMAL(12,6) NULL COMMENT '元/百万 token',
  output_price   DECIMAL(12,6) NULL,
  cache_price    DECIMAL(12,6) NULL,
  is_default     TINYINT(1)   NOT NULL DEFAULT 0,
  extra          JSON         NULL COMMENT '{structuredOutput, fallbacks, ...}',
  created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_provider (provider_id)
) COMMENT '模型';

-- ------------------------------------------------------------------ Agent（每个空间两类：问数主 Agent / 记忆 Agent）

CREATE TABLE IF NOT EXISTS agent (
  id          VARCHAR(36)  PRIMARY KEY,
  space_id    VARCHAR(36)  NOT NULL,
  name        VARCHAR(128) NOT NULL,
  identifier  VARCHAR(64)  NOT NULL COMMENT '英文标识：chatbi / memory-curator，扩展 Agent 由用户自己起',
  kind        VARCHAR(16)  NOT NULL COMMENT 'chatbi=问数主 Agent（只读记忆） / memory=记忆 Agent（唯一可写大模型记忆库） / custom=扩展 Agent（挂载环节在 config.role）',
  description VARCHAR(1024) NULL,
  status      VARCHAR(16)  NOT NULL DEFAULT 'available',
  version     INT          NOT NULL DEFAULT 1,
  model_ref   VARCHAR(256) NULL COMMENT 'providerKey/modelId，空=空间默认模型',
  config      JSON         NOT NULL COMMENT '编排配置（提示词补充/开关/阈值）',
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_space_identifier (space_id, identifier)
) COMMENT 'Agent 信息表';

-- ------------------------------------------------------------------ 会话 / 问数回合 / 执行步骤 / 执行数据

CREATE TABLE IF NOT EXISTS chat_session (
  id            VARCHAR(36)  PRIMARY KEY,
  space_id      VARCHAR(36)  NOT NULL,
  agent_id      VARCHAR(36)  NOT NULL,
  title         VARCHAR(256) NOT NULL,
  source        VARCHAR(16)  NOT NULL DEFAULT 'web' COMMENT 'web/feishu/wecom/dingtalk/webhook/eval/rsi',
  source_ref    VARCHAR(256) NULL COMMENT '飞书 chat_id / 评测任务 id 等',
  status        VARCHAR(16)  NOT NULL DEFAULT 'idle' COMMENT 'idle/running/completed/failed/stopped',
  model_ref     VARCHAR(256) NULL,
  creator_id    BIGINT       NULL,
  turn_count    INT          NOT NULL DEFAULT 0,
  input_tokens  BIGINT       NOT NULL DEFAULT 0,
  output_tokens BIGINT       NOT NULL DEFAULT 0,
  cache_read    BIGINT       NOT NULL DEFAULT 0,
  cache_write   BIGINT       NOT NULL DEFAULT 0,
  summary       LONGTEXT     NULL COMMENT '最近一次上下文总结',
  last_event_at DATETIME(3)  NULL,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY idx_space_creator (space_id, creator_id),
  KEY idx_updated (updated_at)
) COMMENT '会话';

CREATE TABLE IF NOT EXISTS chat_turn (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  session_id    VARCHAR(36)  NOT NULL,
  space_id      VARCHAR(36)  NOT NULL,
  run_id        BIGINT       NULL,
  user_id       BIGINT       NULL,
  asker         VARCHAR(160) NULL COMMENT '提问人：u:用户 id；通道里提问为 通道类型:发送人（统计指标被多少人问到用）',
  seq           INT          NOT NULL DEFAULT 0,
  question      TEXT         NOT NULL COMMENT '用户输入',
  rewritten     TEXT         NULL COMMENT '结合上下文改写后的完整问题',
  intent        VARCHAR(16)  NULL COMMENT 'metric=指标 / detail=明细 / analysis=分析 / chat=闲聊 / summary=上下文总结',
  status        VARCHAR(16)  NOT NULL DEFAULT 'running' COMMENT 'running/success/failed/stopped',
  metric_codes  JSON         NULL COMMENT '命中的指标编码',
  sql_text      LONGTEXT     NULL COMMENT '本回合执行的 SQL（多段用空行分隔）',
  result        JSON         NULL COMMENT '结构化结果：四象限区块/图表数据/明细前200行/CSV 文件等',
  answer        LONGTEXT     NULL COMMENT '整理后的话术',
  error         TEXT         NULL,
  overrides     JSON         NULL COMMENT '用户干预：{timeRange, filters, chartType}',
  rating        TINYINT      NULL COMMENT '1 赞 / -1 踩',
  feedback      VARCHAR(1024) NULL,
  memory_status VARCHAR(16)  NOT NULL DEFAULT 'pending' COMMENT '记忆 Agent 处理状态 pending/done/skipped/failed',
  duration_ms   BIGINT       NOT NULL DEFAULT 0,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  finished_at   DATETIME(3)  NULL,
  KEY idx_session (session_id, seq),
  KEY idx_space_time (space_id, created_at),
  KEY idx_memory (memory_status, created_at)
) COMMENT '问数回合（一次提问 + 一份结构化结果）';

CREATE TABLE IF NOT EXISTS session_event (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  session_id  VARCHAR(36)  NOT NULL,
  turn_id     BIGINT       NULL,
  run_id      BIGINT       NULL,
  seq         INT          NOT NULL,
  type        VARCHAR(16)  NOT NULL COMMENT 'input/step/model/tool/agent/status/error',
  name        VARCHAR(128) NULL COMMENT '步骤 key / 工具名 / 模型名',
  content     LONGTEXT     NULL COMMENT '文本内容或参数 JSON',
  result      LONGTEXT     NULL COMMENT '步骤/工具结果',
  status      VARCHAR(16)  NOT NULL DEFAULT 'ok' COMMENT 'ok/error/running',
  duration_ms BIGINT       NOT NULL DEFAULT 0,
  input_tokens  INT        NOT NULL DEFAULT 0,
  output_tokens INT        NOT NULL DEFAULT 0,
  started_at  DATETIME(3)  NULL,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_session_seq (session_id, seq),
  KEY idx_turn (turn_id)
) COMMENT '执行步骤表（Session 事件流）';

CREATE TABLE IF NOT EXISTS agent_run (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id      VARCHAR(36)  NOT NULL,
  agent_id      VARCHAR(36)  NOT NULL,
  session_id    VARCHAR(36)  NULL,
  turn_id       BIGINT       NULL,
  user_id       BIGINT       NULL,
  asker         VARCHAR(160) NULL COMMENT '提问人：u:用户 id；通道里提问为 通道类型:发送人（统计指标被多少人问到用）',
  trigger_type  VARCHAR(16)  NOT NULL COMMENT 'web/feishu/wecom/dingtalk/webhook/eval/rsi/memory/api',
  purpose       VARCHAR(32)  NULL COMMENT 'chat/summary/reflect/sync/propose/judge/metric_register 等',
  model_ref     VARCHAR(256) NULL,
  status        VARCHAR(16)  NOT NULL DEFAULT 'running' COMMENT 'running/success/failed/stopped',
  input_tokens  BIGINT       NOT NULL DEFAULT 0,
  output_tokens BIGINT       NOT NULL DEFAULT 0,
  cache_read    BIGINT       NOT NULL DEFAULT 0,
  cache_write   BIGINT       NOT NULL DEFAULT 0,
  cost          DECIMAL(14,6) NULL COMMENT 'NULL 表示模型未配置价格',
  turns         INT          NOT NULL DEFAULT 0 COMMENT '模型调用次数',
  tool_calls    INT          NOT NULL DEFAULT 0 COMMENT 'MCP 工具调用次数',
  skills_used   JSON         NULL,
  intent        VARCHAR(16)  NULL,
  duration_ms   BIGINT       NOT NULL DEFAULT 0,
  error         TEXT         NULL,
  detail        JSON         NULL COMMENT '记忆 Agent 的 ops、评测摘要等',
  started_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  finished_at   DATETIME(3)  NULL,
  KEY idx_space_time (space_id, started_at),
  KEY idx_session (session_id),
  KEY idx_agent (agent_id, started_at),
  KEY idx_turn (turn_id)
) COMMENT 'Agent 执行数据表（用量统计来源）';

-- ------------------------------------------------------------------ Skill

CREATE TABLE IF NOT EXISTS skill (
  id              VARCHAR(36)  PRIMARY KEY,
  space_id        VARCHAR(36)  NOT NULL,
  name            VARCHAR(128) NOT NULL,
  description     TEXT         NULL COMMENT '何时使用该 Skill（用于向量召回）',
  category        VARCHAR(64)  NULL,
  tags            JSON         NULL,
  trigger_words   JSON         NULL COMMENT '关键词触发，命中即加载',
  author_id       BIGINT       NULL,
  current_version VARCHAR(32)  NOT NULL DEFAULT '1.0.0',
  call_count      INT          NOT NULL DEFAULT 0,
  enabled         TINYINT(1)   NOT NULL DEFAULT 1,
  builtin         TINYINT(1)   NOT NULL DEFAULT 0,
  status          VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT 'active/invalid',
  index_status    VARCHAR(16)  NOT NULL DEFAULT 'pending',
  created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_space_name (space_id, name)
) COMMENT 'Skill 信息';

CREATE TABLE IF NOT EXISTS skill_version (
  id         BIGINT PRIMARY KEY AUTO_INCREMENT,
  skill_id   VARCHAR(36)  NOT NULL,
  version    VARCHAR(32)  NOT NULL,
  content    LONGTEXT     NOT NULL COMMENT 'SKILL.md 正文',
  dir_path   VARCHAR(512) NULL COMMENT 'data/skills 下的目录（上传 zip 时）',
  file_count INT          NOT NULL DEFAULT 1,
  total_size BIGINT       NOT NULL DEFAULT 0,
  created_by BIGINT       NULL,
  created_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_skill_version (skill_id, version)
) COMMENT 'Skill 版本';

-- ------------------------------------------------------------------ MCP 配置（数据源即 MCP Server）

CREATE TABLE IF NOT EXISTS tool_plugin (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id    VARCHAR(36)  NOT NULL,
  type        VARCHAR(16)  NOT NULL DEFAULT 'mcp' COMMENT 'mcp',
  plugin_key  VARCHAR(64)  NOT NULL COMMENT 'mcpServers 中的键名',
  name        VARCHAR(128) NOT NULL,
  description VARCHAR(1024) NULL,
  ds_type     VARCHAR(32)  NOT NULL DEFAULT 'doris' COMMENT 'doris/starrocks/clickhouse/mysql/hive/custom',
  transport   VARCHAR(32)  NOT NULL DEFAULT 'builtin' COMMENT 'builtin=内置 SQL MCP Server(stdio) / stdio / streamable-http / sse',
  endpoint    VARCHAR(1024) NULL COMMENT 'streamable-http / sse 的 URL',
  auth_mode   VARCHAR(32)  NOT NULL DEFAULT 'none' COMMENT 'none/bearer/header',
  headers     JSON         NULL COMMENT '非敏感请求头',
  config      JSON         NULL COMMENT '{host,port,user,database,params,command,args,env,toolMap,timeout}',
  secret_enc  TEXT         NULL COMMENT 'AES 加密的 {password, token, env:{}, headers:{}}',
  enabled     TINYINT(1)   NOT NULL DEFAULT 1,
  status      VARCHAR(16)  NOT NULL DEFAULT 'unknown' COMMENT 'unknown/ok/error',
  status_message VARCHAR(1024) NULL,
  last_checked_at DATETIME(3) NULL,
  created_by  BIGINT       NULL,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_space_key (space_id, plugin_key),
  KEY idx_space (space_id)
) COMMENT 'MCP 服务 / 数据源（工具集成表）';

CREATE TABLE IF NOT EXISTS tool_item (
  id           BIGINT PRIMARY KEY AUTO_INCREMENT,
  plugin_id    BIGINT       NOT NULL,
  name         VARCHAR(128) NOT NULL,
  description  TEXT         NULL,
  risk_level   VARCHAR(16)  NOT NULL DEFAULT 'low' COMMENT 'low/medium/high',
  input_schema JSON         NULL,
  enabled      TINYINT(1)   NOT NULL DEFAULT 1,
  created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_plugin (plugin_id)
) COMMENT 'MCP Server 暴露的工具';

CREATE TABLE IF NOT EXISTS table_meta (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id      VARCHAR(36)  NOT NULL,
  plugin_id     BIGINT       NOT NULL COMMENT '数据源 tool_plugin.id',
  db_name       VARCHAR(128) NOT NULL,
  table_name    VARCHAR(256) NOT NULL,
  table_comment VARCHAR(1024) NULL,
  columns_json  JSON         NULL COMMENT '[{name,type,comment,key}]',
  time_column   VARCHAR(128) NULL COMMENT '时间/分区字段：用于时间过滤、超过 1 天时按天汇总',
  row_count     BIGINT       NULL,
  enabled       TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '是否允许问数使用',
  index_status  VARCHAR(16)  NOT NULL DEFAULT 'pending' COMMENT 'pending/indexed/failed',
  synced_at     DATETIME(3)  NULL,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_plugin_table (plugin_id, db_name, table_name),
  KEY idx_space (space_id)
) COMMENT '数据表元数据（从 MCP 数据源同步，向量化后用于选表）';

-- ------------------------------------------------------------------ 指标元数据

CREATE TABLE IF NOT EXISTS metric_def (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id       VARCHAR(36)  NOT NULL,
  code           VARCHAR(64)  NOT NULL COMMENT '指标编码，留空自动生成 m_xxx',
  name           VARCHAR(128) NOT NULL COMMENT '指标名称',
  metric_type    VARCHAR(16)  NOT NULL DEFAULT 'atomic' COMMENT 'atomic=原子 / derived=派生 / composite=复合',
  unit           VARCHAR(32)  NULL COMMENT '单位：元 / % / 笔',
  period         VARCHAR(16)  NOT NULL DEFAULT 'day' COMMENT '统计周期 day/week/month/quarter/year/realtime',
  domain         VARCHAR(64)  NULL COMMENT '所属域',
  security_level VARCHAR(8)   NOT NULL DEFAULT 'L1' COMMENT 'L1 公开 / L2 内部 / L3 敏感 / L4 机密',
  dimensions     JSON         NULL COMMENT '维度字段数组',
  source_tables  JSON         NULL COMMENT '来源表数组，如 db.orders',
  depends_on     JSON         NULL COMMENT '依赖的指标 id：派生指标→所基于的原子指标（0~1 个）；复合指标→参与计算的派生指标（至少 1 个）',
  caliber        VARCHAR(2048) NULL COMMENT '业务口径一句话',
  caliber_sql    LONGTEXT     NULL COMMENT '口径 SQL',
  plugin_id      BIGINT       NULL COMMENT '默认数据源 tool_plugin.id',
  time_column    VARCHAR(128) NULL COMMENT '时间字段',
  synonyms       JSON         NULL COMMENT '同义词/别名',
  status         VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT 'active/draft/disabled',
  source         VARCHAR(16)  NOT NULL DEFAULT 'manual' COMMENT 'manual=人工登记 / ai_generated=问数时 AI 自动生成 / sql_import=AI 读取 SQL 登记 / ai_auto=按提问频次自动解析',
  index_status   VARCHAR(16)  NOT NULL DEFAULT 'pending' COMMENT 'pending/indexed/failed',
  use_count      INT          NOT NULL DEFAULT 0,
  last_used_at   DATETIME(3)  NULL COMMENT '最近一次被使用：真人问数命中（不含评测 / RSI）、试跑口径、定时任务取数',
  last_maintained_at DATETIME(3) NULL COMMENT '最近一次有人维护：修改指标，或在低频清理里点「还要用」',
  keep_forever   TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '在指标白名单里（原「长期保留」）：不参与低频清理和指标治理',
  whitelist_reason VARCHAR(200) NULL COMMENT '加入白名单的原因',
  whitelisted_by BIGINT       NULL COMMENT '谁加入的白名单',
  whitelisted_at DATETIME(3)  NULL COMMENT '加入白名单的时间',
  cleanup_at     DATE         NULL COMMENT '低频清理：被标记为待清理后，到这一天移进回收站',
  created_by     BIGINT       NULL,
  updated_by     BIGINT       NULL,
  created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_space_code (space_id, code),
  KEY idx_space_domain (space_id, domain)
) COMMENT '指标元数据（可编辑；支持 AI 读取 SQL 自动登记）';

-- ------------------------------------------------------------------ 数据过滤 Harness

CREATE TABLE IF NOT EXISTS harness_rule (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id      VARCHAR(36)  NOT NULL,
  name          VARCHAR(128) NOT NULL,
  description   VARCHAR(512) NULL,
  rule_type     VARCHAR(32)  NOT NULL COMMENT 'row_filter=行级过滤 / time_filter=强制时间过滤 / column_mask=敏感字段脱敏 / column_deny=禁止字段 / row_limit=行数上限 / join_policy=跨表策略 / memory_filter=记忆过滤',
  scope_type    VARCHAR(16)  NOT NULL DEFAULT 'space' COMMENT 'space=全员 / role=指定角色 / user=指定用户',
  scope_ref     VARCHAR(256) NULL COMMENT '角色 code 或用户 id，逗号分隔',
  table_pattern VARCHAR(256) NULL COMMENT '表匹配 db.table，支持 * 通配；空=全部表',
  config        JSON         NOT NULL COMMENT '规则参数',
  priority      INT          NOT NULL DEFAULT 100,
  enabled       TINYINT(1)   NOT NULL DEFAULT 1,
  is_system     TINYINT(1)   NOT NULL DEFAULT 0,
  created_by    BIGINT       NULL,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY idx_space (space_id, enabled)
) COMMENT '数据过滤 Harness 规则：先过滤用户筛选与权限，再生成 SQL，校验后才查询';

-- ------------------------------------------------------------------ 消息通道 / 文件中心

CREATE TABLE IF NOT EXISTS message_channel (
  id             VARCHAR(36)  PRIMARY KEY,
  space_id       VARCHAR(36)  NOT NULL,
  type           VARCHAR(16)  NOT NULL COMMENT 'feishu/wecom/dingtalk/webhook',
  name           VARCHAR(128) NOT NULL,
  app_id         VARCHAR(128) NULL,
  app_secret_enc TEXT         NULL,
  bot_name       VARCHAR(128) NULL,
  agent_id       VARCHAR(36)  NULL,
  settings       JSON         NULL COMMENT '{defaultChatId, webhookUrl, signSecret(enc), inbound, requireMention, replyInThread ...}',
  webhook_token  VARCHAR(64)  NULL COMMENT '入站 Webhook 校验 token',
  is_default     TINYINT(1)   NOT NULL DEFAULT 0,
  status         VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT 'active/disabled/error',
  status_message VARCHAR(512) NULL,
  created_by     BIGINT       NULL,
  created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY idx_space (space_id)
) COMMENT '消息通道表';

CREATE TABLE IF NOT EXISTS file_info (
  id           VARCHAR(36)  PRIMARY KEY,
  space_id     VARCHAR(36)  NOT NULL,
  name         VARCHAR(256) NOT NULL COMMENT '显示名称',
  file_name    VARCHAR(256) NOT NULL COMMENT '原始文件名',
  category     VARCHAR(16)  NOT NULL DEFAULT 'upload' COMMENT 'upload=上传文件 / artifact=问数产物（CSV 明细、总结报告）',
  source       VARCHAR(16)  NOT NULL DEFAULT 'manual' COMMENT 'manual/chat/agent',
  size         BIGINT       NOT NULL DEFAULT 0,
  mime_type    VARCHAR(128) NULL,
  dir_path     VARCHAR(512) NOT NULL COMMENT '所在目录（相对 data 根目录）',
  storage_path VARCHAR(512) NOT NULL COMMENT '完整相对路径',
  session_id   VARCHAR(36)  NULL,
  turn_id      BIGINT       NULL,
  metadata     JSON         NULL,
  uploader_id  BIGINT       NULL,
  created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_space_cat (space_id, category),
  KEY idx_session (session_id)
) COMMENT '文件信息表（记录所在目录及元数据）';

-- ------------------------------------------------------------------ 记忆库（用户记忆库 / 大模型记忆库）+ Milvus

CREATE TABLE IF NOT EXISTS memory_store (
  id          VARCHAR(36)  PRIMARY KEY,
  space_id    VARCHAR(36)  NOT NULL,
  name        VARCHAR(128) NOT NULL,
  description VARCHAR(1024) NULL,
  kind        VARCHAR(16)  NOT NULL DEFAULT 'user' COMMENT 'user=用户记忆库（人工维护） / llm=大模型记忆库（记忆 Agent 维护，拷贝用户库后自迭代）',
  is_default  TINYINT(1)   NOT NULL DEFAULT 0,
  status      VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT 'active/archived',
  created_by  BIGINT       NULL,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY idx_space (space_id)
) COMMENT '记忆库（知识库）';

CREATE TABLE IF NOT EXISTS memory_doc (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  store_id      VARCHAR(36)  NOT NULL,
  space_id      VARCHAR(36)  NOT NULL,
  path          VARCHAR(512) NOT NULL COMMENT '库内路径，如 /口径/工单量.md',
  folder_id     BIGINT       NOT NULL DEFAULT 0 COMMENT '所在文件夹（memory_folder.id）；0 = 库的根目录',
  title         VARCHAR(256) NOT NULL,
  content       LONGTEXT     NULL,
  category      VARCHAR(32)  NOT NULL DEFAULT 'note' COMMENT 'term=业务术语 / caliber=指标口径 / sql_pattern=SQL 范式 / filter_rule=筛选规则 / preference=用户偏好 / correction=纠错经验 / schema_note=表结构说明 / note=其他',
  tags          JSON         NULL,
  source        VARCHAR(16)  NOT NULL DEFAULT 'manual' COMMENT 'manual=人工录入 / upload=上传 / annotation=人工打标沉淀 / copied=拷贝自用户库 / agent=记忆 Agent 反思 / rsi=RSI 自迭代',
  origin_doc_id BIGINT       NULL COMMENT '大模型库条目对应的用户库条目',
  origin_version INT         NULL COMMENT '拷贝时用户库条目的版本',
  scope_user_id BIGINT       NULL COMMENT '非空表示仅对该用户生效（个人偏好）',
  confidence    DECIMAL(4,3) NULL COMMENT '大模型条目置信度 0-1',
  version       INT          NOT NULL DEFAULT 1,
  status        VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT 'active=生效 / candidate=RSI 候选 / rejected=被否决 / archived=归档',
  size          BIGINT       NOT NULL DEFAULT 0,
  index_status  VARCHAR(16)  NOT NULL DEFAULT 'pending' COMMENT 'pending/indexed/failed/skipped',
  chunk_count   INT          NOT NULL DEFAULT 0,
  index_error   VARCHAR(1024) NULL,
  hit_count     INT          NOT NULL DEFAULT 0,
  last_hit_at   DATETIME(3)  NULL,
  updated_by    VARCHAR(64)  NULL COMMENT '用户名或 memory-agent',
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_store_path (store_id, path),
  KEY idx_space_status (space_id, status),
  KEY idx_origin (origin_doc_id),
  KEY idx_store_folder (store_id, folder_id)
) COMMENT '记忆信息表';

CREATE TABLE IF NOT EXISTS memory_folder (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  store_id    VARCHAR(36)  NOT NULL,
  space_id    VARCHAR(36)  NOT NULL,
  parent_id   BIGINT       NOT NULL DEFAULT 0 COMMENT '上级文件夹；0 = 库的根目录',
  name        VARCHAR(64)  NOT NULL,
  created_by  BIGINT       NULL,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_parent_name (store_id, parent_id, name),
  KEY idx_space (space_id)
) COMMENT '记忆库文件夹：归类存放用户记忆库的条目，可以多层；删除文件夹时，里面的条目和子文件夹移到上一级';

CREATE TABLE IF NOT EXISTS memory_revision (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  doc_id      BIGINT       NOT NULL,
  store_id    VARCHAR(36)  NOT NULL,
  version     INT          NOT NULL,
  title       VARCHAR(256) NULL,
  content     LONGTEXT     NULL,
  change_type VARCHAR(16)  NOT NULL COMMENT 'create/update/merge/copy/rollback/accept/reject/delete',
  reason      VARCHAR(1024) NULL,
  source_ref  VARCHAR(128) NULL COMMENT 'turn:<id> / rsi:<runId>:<round> / annotation:<id>',
  operator    VARCHAR(64)  NULL COMMENT '用户名或 memory-agent',
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_doc (doc_id, version)
) COMMENT '记忆条目版本记录（大模型记忆库自迭代可追溯、可回滚）';

-- ------------------------------------------------------------------ 收藏夹 / 报表

CREATE TABLE IF NOT EXISTS favorite (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id    VARCHAR(36)  NOT NULL,
  user_id     BIGINT       NOT NULL,
  title       VARCHAR(256) NOT NULL,
  item_type   VARCHAR(16)  NOT NULL COMMENT 'chart=图表 / table=明细表 / sql=SQL / insight=分析建议 / summary=总结',
  folder      VARCHAR(64)  NULL,
  tags        JSON         NULL,
  session_id  VARCHAR(36)  NULL,
  turn_id     BIGINT       NULL,
  payload     JSON         NOT NULL COMMENT '快照：图表数据/表格/SQL/文本 + 重新取数所需信息',
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY idx_space_user (space_id, user_id)
) COMMENT '收藏夹';

CREATE TABLE IF NOT EXISTS report (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id    VARCHAR(36)  NOT NULL,
  owner_id    BIGINT       NOT NULL,
  title       VARCHAR(256) NOT NULL,
  description VARCHAR(1024) NULL,
  layout      JSON         NOT NULL COMMENT '[{id, type: favorite/text/kpi/section/metric, favoriteId, tab, span(1-12), height, title, desc, chartType, hideHeader, options}]；metric 是指标图表，options.query 放指标、维度和时间范围',
  summary     LONGTEXT     NULL COMMENT 'AI 生成的报表总结',
  status      VARCHAR(16)  NOT NULL DEFAULT 'draft' COMMENT 'draft/published',
  style       JSON         NULL COMMENT '报表样式（一键美化）：方案、美化时间、美化前的版式',
  folder_id   BIGINT       NULL COMMENT '所在文件夹（report_folder.id）；NULL = 不在文件夹里，直接在报表广场首页',
  config      JSON         NULL COMMENT '报表设置：Tab 页（每页的筛选）、Tab 样式、层级目录、报表筛选器（filters：类型、绑定的组件和字段、默认值）',
  last_viewed_at DATETIME(3) NULL COMMENT '最近一次被打开：看报表页、对外 AI 读取、推送；上线前的报表记为上线时间',
  last_viewed_by BIGINT    NULL COMMENT '最近一次打开的人（同一人 30 分钟内重复打开只算一次）',
  view_count  INT          NOT NULL DEFAULT 0 COMMENT '累计打开次数（从上线打开记录这天开始统计）',
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY idx_space_owner (space_id, owner_id)
) COMMENT '用户用收藏内容和指标自由组合的报表；已发布的进报表广场';

CREATE TABLE IF NOT EXISTS report_folder (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id    VARCHAR(36)  NOT NULL,
  name        VARCHAR(64)  NOT NULL,
  created_by  BIGINT       NOT NULL,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_space_name (space_id, name)
) COMMENT '报表广场的文件夹：空间内共享，只有一层；删除文件夹时里面的报表回到广场首页';

-- ------------------------------------------------------------------ 问数评测 / 人工打标 / RSI 自迭代

CREATE TABLE IF NOT EXISTS eval_case (
  id              BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id        VARCHAR(36)  NOT NULL,
  question        TEXT         NOT NULL,
  expected_intent VARCHAR(16)  NULL,
  expected_sql    LONGTEXT     NULL COMMENT '标准 SQL，评测时执行并与实际结果比对',
  expected_notes  TEXT         NULL COMMENT '期望答案要点',
  plugin_id       BIGINT       NULL COMMENT '标准 SQL 所属数据源',
  tags            JSON         NULL,
  source          VARCHAR(16)  NOT NULL DEFAULT 'manual' COMMENT 'manual/turn/annotation',
  source_ref      VARCHAR(64)  NULL,
  enabled         TINYINT(1)   NOT NULL DEFAULT 1,
  created_by      BIGINT       NULL,
  created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY idx_space (space_id, enabled)
) COMMENT '评测集（基准问题）';

CREATE TABLE IF NOT EXISTS eval_task (
  id              BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id        VARCHAR(36)  NOT NULL,
  name            VARCHAR(128) NOT NULL,
  description     VARCHAR(1024) NULL,
  mode            VARCHAR(16)  NOT NULL DEFAULT 'session' COMMENT 'session=评测已有问数回合 / benchmark=用评测集重放后评测',
  judge_model_ref VARCHAR(256) NOT NULL COMMENT '评测模型 providerKey/modelId',
  filters         JSON         NULL COMMENT 'session 模式：{timeMode:all/range/recent, from, to, recentHours, sessionIds:[], keyword, intents:[]}；benchmark 模式：{caseTags:[], caseIds:[]}',
  criteria        TEXT         NULL COMMENT '自定义评测标准，追加到评测提示词',
  pass_score      INT          NOT NULL DEFAULT 60 COMMENT '及格分（0-100）',
  skip_evaluated  TINYINT(1)   NOT NULL DEFAULT 1,
  trigger_mode    VARCHAR(16)  NOT NULL DEFAULT 'manual' COMMENT 'manual/schedule',
  cron            VARCHAR(64)  NULL COMMENT '6 段 Spring cron（schedule 模式）',
  next_fire_at    DATETIME(3)  NULL,
  enabled         TINYINT(1)   NOT NULL DEFAULT 1,
  last_status     VARCHAR(16)  NULL,
  last_run_at     DATETIME(3)  NULL,
  creator_id      BIGINT       NOT NULL,
  created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY idx_space (space_id),
  KEY idx_fire (enabled, trigger_mode, next_fire_at)
) COMMENT '问数评测任务';

CREATE TABLE IF NOT EXISTS eval_run (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  task_id       BIGINT       NOT NULL,
  space_id      VARCHAR(36)  NOT NULL,
  trigger_type  VARCHAR(16)  NOT NULL COMMENT 'manual/schedule/rsi',
  status        VARCHAR(16)  NOT NULL DEFAULT 'running' COMMENT 'running/success/partial/failed/stopped',
  total         INT          NOT NULL DEFAULT 0,
  done          INT          NOT NULL DEFAULT 0,
  failed        INT          NOT NULL DEFAULT 0,
  avg_score     DECIMAL(6,2) NULL,
  pass_count    INT          NOT NULL DEFAULT 0,
  error         TEXT         NULL,
  creator_id    BIGINT       NULL,
  started_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  finished_at   DATETIME(3)  NULL,
  KEY idx_task (task_id, started_at)
) COMMENT '评测执行批次';

CREATE TABLE IF NOT EXISTS eval_result (
  id                BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id          VARCHAR(36)  NOT NULL,
  task_id           BIGINT       NOT NULL,
  run_id            BIGINT       NOT NULL,
  turn_id           BIGINT       NULL COMMENT '被评测的问数回合（benchmark 模式为重放生成的回合）',
  case_id           BIGINT       NULL COMMENT '评测集条目',
  session_id        VARCHAR(36)  NULL,
  question          TEXT         NULL,
  intent            VARCHAR(16)  NULL,
  judge_model_ref   VARCHAR(256) NOT NULL,
  status            VARCHAR(16)  NOT NULL DEFAULT 'pending' COMMENT 'pending/running/success/failed',
  score             DECIMAL(5,1) NULL COMMENT '综合得分 0-100',
  passed            TINYINT(1)   NULL,
  result_match      VARCHAR(16)  NULL COMMENT '与标准 SQL 结果比对 match/mismatch/unknown',
  dimensions        JSON         NULL COMMENT '[{key,name,score,comment}]',
  summary           TEXT         NULL COMMENT '评测结论',
  issues            JSON         NULL COMMENT '问题列表 [{severity,step,description}]',
  suggestions       JSON         NULL COMMENT '改进意见 [string]',
  improved_reply    LONGTEXT     NULL COMMENT '建议的改写回复',
  judge_input_tokens  INT        NOT NULL DEFAULT 0,
  judge_output_tokens INT        NOT NULL DEFAULT 0,
  duration_ms       BIGINT       NOT NULL DEFAULT 0,
  error             TEXT         NULL,
  created_at        DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  finished_at       DATETIME(3)  NULL,
  KEY idx_task_turn (task_id, turn_id),
  KEY idx_run (run_id),
  KEY idx_space_turn (space_id, turn_id)
) COMMENT '评测结果（粒度：单个问数回合）';

CREATE TABLE IF NOT EXISTS eval_annotation (
  id               BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id         VARCHAR(36)  NOT NULL,
  mode             VARCHAR(16)  NOT NULL COMMENT 'eval=基于模型评测结果打标 / turn=直接基于问数回合打标',
  eval_result_id   BIGINT       NULL,
  turn_id          BIGINT       NOT NULL,
  session_id       VARCHAR(36)  NULL,
  score            INT          NULL COMMENT '人工评分 0-100',
  label            VARCHAR(16)  NULL COMMENT 'good/acceptable/bad',
  tags             JSON         NULL COMMENT '问题标签',
  agree_with_model TINYINT(1)   NULL COMMENT 'eval 模式：是否认可模型评测结论',
  comment          TEXT         NULL COMMENT '人工意见',
  corrected_reply  LONGTEXT     NULL COMMENT '人工修正后的回复',
  corrected_sql    LONGTEXT     NULL COMMENT '人工修正后的 SQL',
  marks            JSON         NULL COMMENT '回复内容上的片段标注（划词打标）',
  memory_doc_id    BIGINT       NULL COMMENT '沉淀到用户记忆库的条目',
  annotator_id     BIGINT       NOT NULL,
  created_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY idx_space_turn (space_id, turn_id),
  KEY idx_result (eval_result_id)
) COMMENT '人工审核表（打标、打分、意见、修正）';

CREATE TABLE IF NOT EXISTS annotation_sample (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id    VARCHAR(36)  NOT NULL,
  name        VARCHAR(128) NOT NULL,
  source      VARCHAR(16)  NOT NULL COMMENT 'turn=问数回合 / eval=模型评测结果',
  agent_id    VARCHAR(36)  NULL COMMENT '抽哪个 Agent 参与过的记录；NULL = 不限 Agent',
  agent_name  VARCHAR(64)  NULL COMMENT '抽样时 Agent 的名称（Agent 删掉后也看得出抽的是谁）',
  days        INT          NOT NULL DEFAULT 0 COMMENT '最近几天的记录；0 = 不限',
  percent     DECIMAL(5,2) NOT NULL COMMENT '抽样比例（%）',
  pool_size   INT          NOT NULL DEFAULT 0 COMMENT '抽样时符合条件、还没有人工标注的记录数',
  item_ids    JSON         NOT NULL COMMENT '抽中的回合 id（source=turn）或评测结果 id（source=eval）',
  created_by  BIGINT       NULL,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_space (space_id, id)
) COMMENT '人工打标的抽样批次：按比例随机抽某个 Agent 参与过的记录，交给人工筛查';

CREATE TABLE IF NOT EXISTS rsi_run (
  id              BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id        VARCHAR(36)  NOT NULL,
  name            VARCHAR(128) NOT NULL,
  trigger_type    VARCHAR(16)  NOT NULL DEFAULT 'manual' COMMENT 'manual 手动 / schedule 每日定时',
  eval_task_id    BIGINT       NOT NULL COMMENT 'benchmark 评测任务，分数作为自迭代的目标函数',
  store_id        VARCHAR(36)  NOT NULL COMMENT '被迭代的大模型记忆库',
  status          VARCHAR(16)  NOT NULL DEFAULT 'running' COMMENT 'running/success/failed/stopped',
  max_rounds      INT          NOT NULL DEFAULT 3,
  target_score    DECIMAL(5,1) NULL,
  baseline_score  DECIMAL(6,2) NULL,
  best_score      DECIMAL(6,2) NULL,
  rounds_done     INT          NOT NULL DEFAULT 0,
  accepted_count  INT          NOT NULL DEFAULT 0,
  summary         TEXT         NULL,
  error           TEXT         NULL,
  creator_id      BIGINT       NULL,
  started_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  finished_at     DATETIME(3)  NULL,
  KEY idx_space (space_id, started_at)
) COMMENT 'RSI：以评测得分为目标的大模型记忆库自迭代';

CREATE TABLE IF NOT EXISTS rsi_schedule (
  space_id      VARCHAR(36)  PRIMARY KEY,
  enabled       TINYINT(1)   NOT NULL DEFAULT 0,
  run_time      VARCHAR(5)   NOT NULL DEFAULT '02:00' COMMENT '每天几点跑（HH:mm）',
  eval_task_id  BIGINT       NULL COMMENT 'benchmark 评测任务',
  max_rounds    INT          NOT NULL DEFAULT 3,
  target_score  DECIMAL(5,1) NULL,
  next_run_at   DATETIME(3)  NULL,
  last_run_at   DATETIME(3)  NULL,
  last_run_id   BIGINT       NULL,
  last_message  VARCHAR(512) NULL,
  updated_by    BIGINT       NULL COMMENT '最后设置的人：定时运行以他的身份发起',
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) COMMENT 'RSI 每日定时自迭代（每个空间一行）';

CREATE TABLE IF NOT EXISTS rsi_iteration (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  rsi_run_id    BIGINT       NOT NULL,
  round_no      INT          NOT NULL,
  eval_run_id   BIGINT       NULL COMMENT '本轮验证用的评测批次',
  score_before  DECIMAL(6,2) NULL,
  score_after   DECIMAL(6,2) NULL,
  accepted      TINYINT(1)   NULL COMMENT '候选记忆是否被采纳（分数提升才采纳）',
  proposals     JSON         NULL COMMENT '记忆 Agent 提出的候选改动 [{op,title,category,content,reason,docId}]',
  failures      JSON         NULL COMMENT '本轮依据的失败用例摘要',
  note          TEXT         NULL,
  input_tokens  BIGINT       NOT NULL DEFAULT 0,
  output_tokens BIGINT       NOT NULL DEFAULT 0,
  duration_ms   BIGINT       NOT NULL DEFAULT 0,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_run (rsi_run_id, round_no)
) COMMENT 'RSI 迭代轮次';

CREATE TABLE IF NOT EXISTS api_token (
  id           BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id     VARCHAR(36)  NOT NULL,
  user_id      BIGINT       NOT NULL,
  name         VARCHAR(64)  NOT NULL,
  prefix       VARCHAR(24)  NOT NULL COMMENT '令牌开头几位，仅用于在界面上辨认',
  token_hash   CHAR(64)     NOT NULL COMMENT 'SHA-256(令牌)，不存明文',
  scope        VARCHAR(32)  NOT NULL DEFAULT 'mcp',
  expires_at   DATETIME(3)  NULL,
  last_used_at DATETIME(3)  NULL,
  revoked      TINYINT(1)   NOT NULL DEFAULT 0,
  created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_hash (token_hash),
  KEY idx_space_user (space_id, user_id)
) COMMENT '访问令牌：外部 AI 通过 GET 的 MCP 服务调用平台时使用';

CREATE TABLE IF NOT EXISTS cli_tool (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id    VARCHAR(36)  NOT NULL,
  tool_key    VARCHAR(64)  NOT NULL COMMENT '工具键名，AI 调用时用它指代这个 CLI',
  name        VARCHAR(128) NOT NULL,
  description VARCHAR(1024) NULL,
  preset      VARCHAR(32)  NOT NULL DEFAULT 'custom' COMMENT 'lark=飞书 CLI / custom=自定义',
  command     VARCHAR(128) NOT NULL COMMENT '可执行文件名（必须在执行器容器里，且被放行）',
  max_risk    VARCHAR(24)  NOT NULL DEFAULT 'read' COMMENT '允许执行到哪一级：read / write / high-risk-write',
  config      JSON         NULL COMMENT '{appId, brand, channelId, baseArgs, env, rules:[{prefix,risk,note}], timeout}',
  secret_enc  TEXT         NULL COMMENT 'AES 加密的 {appSecret, env:{}}',
  enabled     TINYINT(1)   NOT NULL DEFAULT 1,
  status      VARCHAR(16)  NOT NULL DEFAULT 'unknown' COMMENT 'unknown/ok/error',
  status_message VARCHAR(1024) NULL,
  last_checked_at DATETIME(3) NULL,
  created_by  BIGINT       NULL,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_space_key (space_id, tool_key),
  KEY idx_space (space_id)
) COMMENT 'CLI 工具：登记在空间里、可供 AI 调用的命令行程序';

-- ------------------------------------------------------------------ 指标治理：按提问频次自动解析 / 治理推送 / 阈值定时任务

CREATE TABLE IF NOT EXISTS metric_auto_config (
  space_id       VARCHAR(36)  PRIMARY KEY,
  enabled        TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '开启后问数时新出现的指标不再立刻登记，改为每天按提问频次自动解析',
  run_time       VARCHAR(5)   NOT NULL DEFAULT '10:00' COMMENT '每天几点解析前一天（T）的问数记录',
  window_days    INT          NOT NULL DEFAULT 1 COMMENT '统计最近几天的问数记录（1 = 只看 T 当天）',
  uv_gt          INT          NOT NULL DEFAULT 2 COMMENT '多人条件：提问人数 > uv_gt',
  count_gt       INT          NOT NULL DEFAULT 2 COMMENT '多人条件：同时提问次数 > count_gt',
  single_gt      INT          NOT NULL DEFAULT 3 COMMENT '单人条件：同一个人提问次数 > single_gt',
  publish_status VARCHAR(16)  NOT NULL DEFAULT 'active' COMMENT '解析出的指标 active=直接生效 / draft=先放草稿',
  last_biz_date  DATE         NULL COMMENT '定时解析已经覆盖到的业务日期（T）',
  updated_by     BIGINT       NULL,
  updated_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) COMMENT '指标自动解析配置（每个空间一行，没有这一行时按默认值）';

CREATE TABLE IF NOT EXISTS metric_parse_run (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id      VARCHAR(36)  NOT NULL,
  biz_date      DATE         NOT NULL COMMENT '解析的是哪一天（T）的问数记录',
  trigger_type  VARCHAR(16)  NOT NULL DEFAULT 'schedule' COMMENT 'schedule/manual',
  status        VARCHAR(16)  NOT NULL DEFAULT 'running' COMMENT 'running/success/failed',
  stats         JSON         NULL COMMENT '{turns, occurrences, candidates, qualified, created, sameExists, distinguished, failed}',
  error         VARCHAR(2048) NULL,
  input_tokens  BIGINT       NOT NULL DEFAULT 0,
  output_tokens BIGINT       NOT NULL DEFAULT 0,
  operator_id   BIGINT       NULL,
  started_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  finished_at   DATETIME(3)  NULL,
  KEY idx_space (space_id, biz_date)
) COMMENT '指标自动解析批次';

CREATE TABLE IF NOT EXISTS metric_candidate (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id       VARCHAR(36)  NOT NULL,
  run_id         BIGINT       NOT NULL,
  biz_date       DATE         NOT NULL,
  fingerprint    VARCHAR(40)  NOT NULL COMMENT '口径指纹：规整后的口径 SQL 的 SHA-1，相同即同口径',
  name           VARCHAR(128) NOT NULL COMMENT '问数时用得最多的叫法',
  name_variants  JSON         NULL,
  uv             INT          NOT NULL DEFAULT 0 COMMENT '提问人数',
  ask_count      INT          NOT NULL DEFAULT 0 COMMENT '提问次数',
  max_user_count INT          NOT NULL DEFAULT 0 COMMENT '同一个人最多问了几次',
  qualified      TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '是否达到自动解析条件',
  decision       VARCHAR(16)  NOT NULL COMMENT 'created=新登记 / same_exists=已有同口径 / below=未达条件 / failed=解析失败',
  metric_id      BIGINT       NULL COMMENT '新登记的指标，或匹配到的同口径指标',
  domain         VARCHAR(64)  NULL,
  final_name     VARCHAR(128) NULL COMMENT '登记时用的名字（与相似指标区分后）',
  similar        JSON         NULL COMMENT '相似但口径不同的已有指标 [{code, name, diff}]',
  reason         VARCHAR(1024) NULL,
  definition     JSON         NULL COMMENT '问数时 AI 给出的口径定义',
  samples        JSON         NULL COMMENT '提问样例 [{turnId, question}]',
  created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_run (run_id),
  KEY idx_space_date (space_id, biz_date)
) COMMENT '指标自动解析的候选与结论';

CREATE TABLE IF NOT EXISTS metric_task (
  id           BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id     VARCHAR(36)  NOT NULL,
  kind         VARCHAR(16)  NOT NULL COMMENT 'governance=指标治理推送 / alert=指标阈值定时任务',
  name         VARCHAR(128) NOT NULL,
  domain       VARCHAR(64)  NULL COMMENT '治理推送覆盖的域，空 = 全部域',
  metric_id    BIGINT       NULL COMMENT '阈值任务监控的指标',
  config       JSON         NULL COMMENT 'governance: {sections, reportIdleDays（低频报表：多少天没人打开）}；alert: {dimension, topN, windowDays, mode, op, threshold, evalDay, chartType, pushWhen, customSql}',
  cron         VARCHAR(64)  NOT NULL COMMENT '5 段 cron：分 时 日 月 周',
  channel_id   VARCHAR(36)  NULL,
  chat_id      VARCHAR(128) NULL COMMENT '飞书群 chat_id，空 = 通道默认群',
  enabled      TINYINT(1)   NOT NULL DEFAULT 1,
  next_run_at  DATETIME(3)  NULL,
  last_run_at  DATETIME(3)  NULL,
  last_status  VARCHAR(16)  NULL COMMENT 'sent=已推送 / quiet=未触发不推送 / failed=失败',
  last_message VARCHAR(1024) NULL,
  owner_id     BIGINT       NULL,
  created_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  KEY idx_space_kind (space_id, kind),
  KEY idx_due (enabled, next_run_at)
) COMMENT '指标治理推送与阈值定时任务';

CREATE TABLE IF NOT EXISTS metric_task_run (
  id           BIGINT PRIMARY KEY AUTO_INCREMENT,
  task_id      BIGINT       NOT NULL,
  space_id     VARCHAR(36)  NOT NULL,
  trigger_type VARCHAR(16)  NOT NULL DEFAULT 'schedule' COMMENT 'schedule=定时 / manual=手动推送',
  status       VARCHAR(16)  NOT NULL COMMENT 'sent=已推送 / quiet=未触发不推送 / failed=失败',
  triggered    TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '阈值任务：是否触发阈值',
  summary      VARCHAR(1024) NULL,
  card         JSON         NULL COMMENT '推送的卡片：标题、摘要、表格、图表',
  error        VARCHAR(2048) NULL,
  duration_ms  BIGINT       NOT NULL DEFAULT 0,
  started_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_task (task_id, started_at)
) COMMENT '指标任务执行记录';

-- ------------------------------------------------------------------ 指标物化加速（读 OLAP 表的指标自动建异步物化视图，查询由引擎透明改写）

CREATE TABLE IF NOT EXISTS metric_mv_config (
  space_id      VARCHAR(36)  PRIMARY KEY,
  auto_create   TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '登记 / 修改读 OLAP 表的指标时自动建（重建）物化视图',
  refresh       VARCHAR(16)  NOT NULL DEFAULT 'hourly' COMMENT 'hourly=每小时增量刷新 / daily@HH:mm=每天定时 / manual=只手动刷新',
  max_dims      INT          NOT NULL DEFAULT 4 COMMENT '自动挑选维度时最多放几个',
  ndv_limit     INT          NOT NULL DEFAULT 200 COMMENT '只挑最近 30 天基数不超过这个数的维度',
  skip_low_gain TINYINT(1)   NOT NULL DEFAULT 0 COMMENT '视图几乎和底表一样大（行数超过底表 80%）时不自动建',
  updated_by    BIGINT       NULL,
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) COMMENT '指标物化加速设置（每个空间一行，没有这一行时按默认值）';

CREATE TABLE IF NOT EXISTS metric_mv (
  id            BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id      VARCHAR(36)  NOT NULL,
  metric_id     BIGINT       NOT NULL,
  plugin_id     BIGINT       NULL COMMENT '指标所用数据源',
  engine        VARCHAR(32)  NULL COMMENT '数据源类型 doris/starrocks/…',
  mv_name       VARCHAR(128) NULL,
  mv_database   VARCHAR(128) NULL,
  base_table    VARCHAR(256) NULL,
  time_column   VARCHAR(128) NULL,
  time_kind     VARCHAR(16)  NULL COMMENT 'date/int/string',
  dims          JSON         NULL COMMENT '放进视图的维度 [{name, ndv, comment}]',
  custom_dims   JSON         NULL COMMENT '用户手动指定的维度；为空时按设置自动挑',
  plan          JSON         NULL COMMENT '候选维度、去重字段、聚合、过滤条件、估算行数、说明',
  definition    TEXT         NULL COMMENT '视图的 SELECT',
  ddl           TEXT         NULL COMMENT '建视图语句',
  refresh       VARCHAR(16)  NOT NULL DEFAULT 'hourly',
  status        VARCHAR(16)  NOT NULL DEFAULT 'pending' COMMENT 'pending/building/ready/stale/failed/unsupported/skipped/off',
  message       VARCHAR(2048) NULL COMMENT '不支持的原因 / 失败原因',
  rows_count    BIGINT       NULL COMMENT '视图行数',
  base_rows     BIGINT       NULL COMMENT '底表行数（统计信息）',
  last_refresh_at DATETIME(3) NULL,
  verify        JSON         NULL COMMENT '最近一次验证：每类查询是否命中改写、开 / 关改写的耗时、结果是否一致',
  verified_at   DATETIME(3)  NULL,
  caliber_hash  VARCHAR(64)  NULL COMMENT '建视图时的口径指纹（口径 SQL、时间字段、数据源、维度、刷新方式），变了就重建',
  checked_at    DATETIME(3)  NULL,
  updated_by    BIGINT       NULL,
  created_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at    DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_metric (metric_id),
  KEY idx_space (space_id),
  KEY idx_status (status)
) COMMENT '指标物化加速（每个指标一行）';

-- ------------------------------------------------------------------ 低频指标自动清理（长期没人用的指标：标记待清理 → 宽限期 → 回收站 → 彻底删除）

CREATE TABLE IF NOT EXISTS metric_cleanup_config (
  space_id       VARCHAR(36)  PRIMARY KEY,
  enabled        TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '开启后每天检查一次低频指标',
  idle_days      INT          NOT NULL DEFAULT 360 COMMENT '连续多少天没人使用算低频',
  grace_days     INT          NOT NULL DEFAULT 30 COMMENT '标记为待清理后再等多少天才移进回收站',
  retention_days INT          NOT NULL DEFAULT 30 COMMENT '回收站保留多少天，之后彻底删除',
  run_time       VARCHAR(5)   NOT NULL DEFAULT '03:00' COMMENT '每天几点检查',
  last_run_date  DATE         NULL,
  last_run_at    DATETIME(3)  NULL,
  last_stats     JSON         NULL COMMENT '最近一次检查的结果',
  updated_by     BIGINT       NULL,
  updated_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3)
) COMMENT '低频指标自动清理设置（每个空间一行，没有这一行时按默认值）';

CREATE TABLE IF NOT EXISTS metric_cleanup_domain (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id       VARCHAR(36)  NOT NULL,
  domain         VARCHAR(64)  COLLATE utf8mb4_bin NOT NULL COMMENT '指标域（和 metric_def.domain 一致）；空串 = 未分域的指标',
  enabled        TINYINT(1)   NOT NULL DEFAULT 1 COMMENT '这个域的指标是否参与低频清理',
  idle_days      INT          NULL COMMENT '闲置多少天算低频；空 = 跟空间默认',
  grace_days     INT          NULL COMMENT '宽限期；空 = 跟空间默认',
  retention_days INT          NULL COMMENT '回收站保留天数；空 = 跟空间默认',
  updated_by     BIGINT       NULL,
  updated_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_space_domain (space_id, domain)
) COMMENT '低频指标清理的按指标域设置（没有这一行的指标域跟空间默认）';

CREATE TABLE IF NOT EXISTS metric_recycle (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id       VARCHAR(36)  NOT NULL,
  metric_id      BIGINT       NOT NULL COMMENT '清理前的指标 id',
  code           VARCHAR(64)  NOT NULL,
  name           VARCHAR(128) NOT NULL,
  domain         VARCHAR(128) NULL,
  snapshot       JSON         NOT NULL COMMENT '清理时指标的完整定义，恢复时按它重新登记',
  reason         VARCHAR(512) NULL,
  idle_days      INT          NULL,
  last_active_at DATETIME(3)  NULL,
  deleted_by     BIGINT       NULL COMMENT '空 = 自动清理',
  deleted_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  purge_at       DATE         NOT NULL COMMENT '到这一天彻底删除',
  KEY idx_space (space_id, deleted_at),
  KEY idx_purge (purge_at)
) COMMENT '指标回收站（低频清理移进来的指标，保留期内可以恢复）';

CREATE TABLE IF NOT EXISTS metric_cleanup_log (
  id          BIGINT PRIMARY KEY AUTO_INCREMENT,
  space_id    VARCHAR(36)  NOT NULL,
  metric_id   BIGINT       NULL,
  code        VARCHAR(64)  NULL,
  name        VARCHAR(128) NULL,
  action      VARCHAR(16)  NOT NULL COMMENT 'flagged/unflagged/kept/pinned(加入白名单)/unpinned(移出白名单)/recycled/restored/purged/rule(指标域设置)',
  detail      VARCHAR(512) NULL,
  operator_id BIGINT       NULL COMMENT '空 = 系统',
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  KEY idx_space (space_id, created_at)
) COMMENT '低频清理记录';

-- ------------------------------------------------------------------ JDBC 驱动
CREATE TABLE IF NOT EXISTS jdbc_driver (
  id             BIGINT PRIMARY KEY AUTO_INCREMENT,
  name           VARCHAR(128) NOT NULL COMMENT '显示名，例如 达梦 DM8',
  file_name      VARCHAR(255) NOT NULL COMMENT '上传时的文件名',
  sha256         CHAR(64)     NOT NULL,
  size           BIGINT       NOT NULL DEFAULT 0,
  driver_classes VARCHAR(1024) NULL COMMENT 'jar 里登记的 java.sql.Driver 实现类，逗号分隔',
  version        VARCHAR(64)  NULL,
  created_by     BIGINT       NULL,
  created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  UNIQUE KEY uk_sha (sha256)
) COMMENT 'JDBC 驱动：平台管理员上传的驱动 jar，全平台共用（文件在 data/jdbc-drivers 下）。PostgreSQL / Oracle / SQL Server / MySQL 的驱动已内置';
