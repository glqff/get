package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.PageResult;
import com.get.common.R;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.PluginEntities.TableMeta;
import com.get.entity.PluginEntities.ToolItem;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.mapper.Mappers.TableMetaMapper;
import com.get.mapper.Mappers.ToolItemMapper;
import com.get.mapper.Mappers.ToolPluginMapper;
import com.get.service.ExecutorClient;
import com.get.service.IndexService;
import com.get.service.JdbcService;
import com.get.service.McpService;
import com.get.service.MetricMvService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * MCP 配置：每个数据源就是一个 MCP Server（内置 SQL MCP Server 或外部 MCP Server）。
 * 这里负责配置的增删改查、连通性测试、工具调试，以及把表结构同步到 table_meta 并向量化。
 */
@Slf4j
@RestController
@RequestMapping("/api/mcp")
@RequiredArgsConstructor
public class McpController {
    private static final Set<String> TRANSPORTS = Set.of("builtin", "stdio", "streamable-http", "sse");
    private static final Set<String> DS_TYPES = Set.of("doris", "starrocks", "clickhouse", "mysql", "hive", "jdbc", "custom");
    private static final Pattern KEY = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_-]{1,62}$");
    private static final Map<String, Integer> DEFAULT_PORTS = Map.of(
            "doris", 9030, "starrocks", 9030, "mysql", 3306, "clickhouse", 8123, "hive", 10000);
    private static final int MAX_SYNC_TABLES = 500;

    private final ToolPluginMapper pluginMapper;
    private final ToolItemMapper toolMapper;
    private final TableMetaMapper tableMapper;
    private final MetricDefMapper metricMapper;
    private final McpService mcpService;
    private final IndexService indexService;
    private final ExecutorClient executor;
    private final MetricMvService mvService;
    private final JdbcService jdbcService;

    // ------------------------------------------------------------------ MCP 服务 / 数据源

    @GetMapping("/servers")
    @RequirePerm(Perm.DATASOURCE_VIEW)
    public R<List<ObjectNode>> servers() {
        List<ObjectNode> out = new ArrayList<>();
        for (ToolPlugin p : mcpService.list(UserContext.spaceId())) out.add(view(p));
        return R.ok(out);
    }

    @PostMapping("/servers")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<ObjectNode> create(@RequestBody JsonNode b) {
        String spaceId = UserContext.spaceId();
        String key = text(b, "pluginKey");
        BizException.check(key != null && KEY.matcher(key).matches(), "键名须以字母开头，只能包含字母、数字、下划线、横线（2-63 位）");
        BizException.check(!keyExists(spaceId, key), "键名已存在: " + key);
        ToolPlugin p = blank(spaceId, key);
        ObjectNode moved = applyBody(p, b);
        validate(p);
        if (moved.size() > 0) mcpService.writeSecret(p, moved);
        if (b.path("secret").isObject()) mcpService.writeSecret(p, b.get("secret"));
        pluginMapper.insert(p);
        return R.ok(view(pluginMapper.selectById(p.getId())));
    }

    @PutMapping("/servers/{id}")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<ObjectNode> update(@PathVariable Long id, @RequestBody JsonNode b) {
        ToolPlugin p = mcpService.get(UserContext.spaceId(), id);
        String key = text(b, "pluginKey");
        BizException.check(key == null || key.isEmpty() || key.equals(p.getPluginKey()), "键名创建后不可修改（表索引与 MCP 配置会引用它）");
        String before = fingerprint(p);
        ObjectNode moved = applyBody(p, b);
        validate(p);
        boolean secretChanged = false;
        if (moved.size() > 0) {
            mcpService.writeSecret(p, moved);
            secretChanged = true;
        }
        if (b.path("secret").isObject() && b.get("secret").size() > 0) {
            mcpService.writeSecret(p, b.get("secret"));
            secretChanged = true;
        }
        // 连接相关配置变了，之前的连通性结论作废
        if (secretChanged || !before.equals(fingerprint(p))) {
            p.setStatus("unknown");
            p.setStatusMessage(null);
        }
        pluginMapper.updateById(p);
        jdbcService.evict(p.getId());
        return R.ok(view(pluginMapper.selectById(p.getId())));
    }

    /** 粘贴标准 mcpServers JSON 批量导入：有 url 的按 streamable-http / sse，其余按 stdio；env / headers 一律按密钥加密保存 */
    @PostMapping("/servers/import")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<ObjectNode> importServers(@RequestBody JsonNode b) {
        String spaceId = UserContext.spaceId();
        JsonNode root = b.get("mcpJson");
        if (root != null && root.isTextual()) root = Json.read(root.asText());
        BizException.check(root != null && root.isObject(), "请粘贴 mcpServers JSON");
        JsonNode servers = root.has("mcpServers") ? root.get("mcpServers") : root;
        BizException.check(servers != null && servers.isObject() && servers.size() > 0, "没有找到 mcpServers 配置");

        ArrayNode imported = Json.arr();
        ArrayNode skipped = Json.arr();
        var it = servers.fields();
        while (it.hasNext()) {
            var e = it.next();
            String rawKey = e.getKey();
            JsonNode s = e.getValue();
            try {
                BizException.check(s != null && s.isObject(), "配置必须是 JSON 对象");
                String key = normalizeKey(rawKey);
                BizException.check(!keyExists(spaceId, key), "键名已存在");
                ToolPlugin p = blank(spaceId, key);
                p.setName(rawKey.length() > 128 ? rawKey.substring(0, 128) : rawKey);
                ObjectNode cfg = Json.obj();
                ObjectNode secret = Json.obj();
                String url = s.hasNonNull("url") ? s.get("url").asText().trim() : s.path("endpoint").asText("").trim();
                String hint;
                if (!url.isEmpty()) {
                    String type = s.path("type").asText(s.path("transport").asText("")).toLowerCase();
                    p.setTransport(type.contains("sse") ? "sse" : "streamable-http");
                    p.setEndpoint(url);
                    if (s.path("headers").isObject() && s.get("headers").size() > 0) secret.set("headers", s.get("headers"));
                    hint = rawKey + " " + url;
                } else {
                    String command = s.path("command").asText("").trim();
                    ArrayNode args = Json.arr();
                    if (s.path("args").isArray()) s.get("args").forEach(a -> args.add(a.asText()));
                    JsonNode env = s.path("env");
                    hint = rawKey + " " + command + " " + args;
                    if (isBuiltinCommand(args)) {
                        // GET 自己导出的内置 SQL MCP Server 配置：还原成表单字段
                        p.setTransport("builtin");
                        p.setDsType(env.path("GET_DS_DIALECT").asText("doris").toLowerCase());
                        cfg.put("host", env.path("GET_DS_HOST").asText(""));
                        cfg.put("port", env.path("GET_DS_PORT").asInt(DEFAULT_PORTS.getOrDefault(p.getDsType(), 9030)));
                        cfg.put("user", env.path("GET_DS_USER").asText(""));
                        cfg.put("database", env.path("GET_DS_DATABASE").asText(""));
                        JsonNode params = Json.readQuiet(env.path("GET_DS_PARAMS").asText(""));
                        if (params != null && params.isObject()) cfg.set("params", params);
                        String pwd = env.path("GET_DS_PASSWORD").asText("");
                        if (!pwd.isEmpty() && !pwd.matches("^\\*+$")) secret.put("password", pwd);
                    } else {
                        p.setTransport("stdio");
                        cfg.put("command", command);
                        cfg.set("args", args);
                        if (env.isObject() && env.size() > 0) secret.set("env", env);
                    }
                }
                if (!"builtin".equals(p.getTransport())) p.setDsType(guessDsType(hint));
                if (!DS_TYPES.contains(p.getDsType())) p.setDsType("custom");
                p.setConfig(cfg);
                p.setDescription("从 mcpServers JSON 导入");
                validate(p);
                if (secret.size() > 0) mcpService.writeSecret(p, secret);
                pluginMapper.insert(p);
                imported.add(key);
            } catch (BizException ex) {
                skipped.add(Json.obj().put("key", rawKey).put("reason", ex.getMessage()));
            }
        }
        ObjectNode out = Json.obj();
        out.set("imported", imported);
        out.set("skipped", skipped);
        return R.ok(out);
    }

    @DeleteMapping("/servers/{id}")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<Void> delete(@PathVariable Long id) {
        String spaceId = UserContext.spaceId();
        ToolPlugin p = mcpService.get(spaceId, id);
        toolMapper.delete(new LambdaQueryWrapper<ToolItem>().eq(ToolItem::getPluginId, p.getId()));
        for (TableMeta t : tableMapper.selectList(new LambdaQueryWrapper<TableMeta>()
                .eq(TableMeta::getPluginId, p.getId()).select(TableMeta::getId, TableMeta::getPluginId))) {
            indexService.deleteTable(t);
        }
        tableMapper.delete(new LambdaQueryWrapper<TableMeta>().eq(TableMeta::getPluginId, p.getId()));
        // 建在这个数据源上的指标物化视图先删掉（之后按指标新的数据源重新判断要不要建）
        mvService.dropForPlugin(p.getId());
        // 指标上绑定的默认数据源置空（问数时回退到空间默认数据源）
        metricMapper.update(null, new LambdaUpdateWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId)
                .eq(MetricDef::getPluginId, p.getId()).set(MetricDef::getPluginId, null));
        jdbcService.evict(p.getId());
        pluginMapper.deleteById(p.getId());
        return R.ok();
    }

    /** 连通性测试：连接 → 列工具 → 探测查询；同时把工具清单刷新到 tool_item */
    @PostMapping("/servers/{id}/test")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<ObjectNode> test(@PathVariable Long id) {
        ToolPlugin p = mcpService.get(UserContext.spaceId(), id);
        long t0 = System.currentTimeMillis();
        JsonNode res = null;
        ObjectNode database = null;
        if ("jdbc".equals(p.getDsType())) {
            // JDBC：先在后端直接连一次库（报错更直接，也能拿到数据库产品和版本），通了再走执行器验证整条问数链路
            try {
                database = jdbcService.ping(p);
            } catch (BizException e) {
                res = Json.obj().put("ok", false).put("error", e.getMessage());
            }
        }
        if (res == null) {
            try {
                ObjectNode body = Json.obj();
                body.set("server", mcpService.executorSpec(p));
                res = executor.post("/mcp/test", body, 90);
            } catch (BizException e) {
                res = Json.obj().put("ok", false).put("error", e.getMessage());
            }
        }
        boolean connected = res.path("ok").asBoolean(false);
        JsonNode probe = res.path("probe");
        boolean probeOk = !probe.isObject() || probe.path("ok").asBoolean(true);
        String error = res.path("error").asText("");
        if (connected && !probeOk) error = "已连接并列出工具，但探测查询失败：" + probe.path("error").asText("未知错误");
        boolean ok = connected && probeOk;

        ArrayNode tools = Json.arr();
        if (res.path("tools").isArray()) {
            for (JsonNode t : res.get("tools")) {
                ObjectNode o = Json.obj();
                o.put("name", t.path("name").asText());
                o.put("description", t.path("description").asText(""));
                JsonNode schema = t.has("input_schema") ? t.get("input_schema") : t.get("inputSchema");
                o.set("inputSchema", schema == null || schema.isNull() ? Json.obj() : schema);
                tools.add(o);
            }
        }
        if (connected && tools.size() > 0) refreshTools(p.getId(), tools);

        p.setStatus(ok ? "ok" : "error");
        p.setStatusMessage(ok ? null : limit(error.isEmpty() ? "连接失败" : error, 1000));
        p.setLastCheckedAt(LocalDateTime.now());
        pluginMapper.updateById(p);

        ObjectNode out = Json.obj();
        out.put("ok", ok);
        out.set("serverInfo", res.has("server_info") ? res.get("server_info") : Json.obj());
        out.set("tools", tools);
        out.set("probe", probe.isObject() ? probe : Json.obj());
        if (database != null) out.set("database", database);
        if (ok) out.putNull("error");
        else out.put("error", p.getStatusMessage());
        out.put("durationMs", res.path("duration_ms").asLong(System.currentTimeMillis() - t0));
        return R.ok(out);
    }

    @GetMapping("/servers/{id}/tools")
    @RequirePerm(Perm.DATASOURCE_VIEW)
    public R<List<ToolItem>> tools(@PathVariable Long id) {
        ToolPlugin p = mcpService.get(UserContext.spaceId(), id);
        return R.ok(toolMapper.selectList(new LambdaQueryWrapper<ToolItem>()
                .eq(ToolItem::getPluginId, p.getId()).orderByAsc(ToolItem::getId)));
    }

    /** 工具调试：直接调用 MCP Server 的某个工具 */
    @PostMapping("/servers/{id}/tools/invoke")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<ObjectNode> invoke(@PathVariable Long id, @RequestBody JsonNode b) {
        ToolPlugin p = mcpService.get(UserContext.spaceId(), id);
        String tool = text(b, "tool");
        BizException.check(tool != null && !tool.isEmpty(), "请选择要调用的工具");
        JsonNode args = b.get("args");
        if (args != null && args.isTextual()) args = Json.read(args.asText());
        BizException.check(args == null || args.isNull() || args.isObject(), "args 必须是 JSON 对象");
        long t0 = System.currentTimeMillis();
        ObjectNode out = Json.obj();
        try {
            ObjectNode body = Json.obj();
            body.set("server", mcpService.executorSpec(p));
            body.put("tool", tool);
            body.set("args", args == null || args.isNull() ? Json.obj() : args);
            JsonNode res = executor.post("/mcp/call", body, 180);
            out.put("ok", res.path("ok").asBoolean(false));
            out.set("result", res.has("result") ? res.get("result") : Json.M.getNodeFactory().textNode(""));
            if (res.hasNonNull("data")) out.set("data", res.get("data"));
            out.put("durationMs", res.path("duration_ms").asLong(System.currentTimeMillis() - t0));
        } catch (BizException e) {
            out.put("ok", false);
            out.put("result", e.getMessage());
            out.put("durationMs", System.currentTimeMillis() - t0);
        }
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 表结构同步 / 数据表元数据

    /** 从数据源拉取表清单与字段，写入 table_meta 并向量化（用于问数时选表） */
    @PostMapping("/servers/{id}/sync-tables")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<ObjectNode> syncTables(@PathVariable Long id, @RequestBody(required = false) JsonNode b) {
        String spaceId = UserContext.spaceId();
        ToolPlugin p = mcpService.get(spaceId, id);
        ObjectNode spec = mcpService.executorSpec(p);
        String database = b == null ? null : text(b, "database");
        if (database == null || database.isEmpty()) database = spec.path("database").asText("");

        ObjectNode listBody = Json.obj();
        listBody.set("server", spec);
        listBody.put("database", database);
        JsonNode tables = executor.post("/datasource/tables", listBody, 120).path("tables");
        BizException.check(tables.isArray(), "数据源没有返回表清单");

        int total = 0, indexed = 0, failed = 0;
        ArrayNode errors = Json.arr();
        for (JsonNode item : tables) {
            if (total >= MAX_SYNC_TABLES) break;
            String db = item.path("database").asText(database);
            String name = item.path("name").asText("");
            if (name.isEmpty() || db.isEmpty()) continue;
            total++;
            try {
                ObjectNode descBody = Json.obj();
                descBody.set("server", spec);
                descBody.put("database", db);
                descBody.put("table", name);
                JsonNode desc = executor.post("/datasource/describe", descBody, 60);
                TableMeta t = upsertTable(spaceId, p, db, name, item, desc);
                indexService.indexTable(t, p);
                if ("indexed".equals(t.getIndexStatus())) indexed++;
            } catch (Exception e) {
                failed++;
                if (errors.size() < 5) errors.add(db + "." + name + "：" + e.getMessage());
                log.warn("sync table {}.{} failed: {}", db, name, e.getMessage());
            }
        }
        ObjectNode out = Json.obj();
        out.put("tables", total - failed);
        out.put("indexed", indexed);
        out.put("failed", failed);
        out.put("truncated", tables.size() > MAX_SYNC_TABLES);
        out.set("errors", errors);
        return R.ok(out);
    }

    @GetMapping("/tables")
    @RequirePerm(Perm.DATASOURCE_VIEW)
    public R<PageResult<TableMeta>> tables(@RequestParam(required = false) Long serverId,
                                           @RequestParam(defaultValue = "") String q,
                                           @RequestParam(defaultValue = "1") long page,
                                           @RequestParam(defaultValue = "20") long size) {
        LambdaQueryWrapper<TableMeta> w = new LambdaQueryWrapper<TableMeta>().eq(TableMeta::getSpaceId, UserContext.spaceId());
        if (serverId != null) w.eq(TableMeta::getPluginId, serverId);
        String kw = q.trim();
        if (!kw.isEmpty()) {
            w.and(x -> x.like(TableMeta::getTableName, kw).or().like(TableMeta::getTableComment, kw).or().like(TableMeta::getDbName, kw));
        }
        w.orderByAsc(TableMeta::getPluginId).orderByAsc(TableMeta::getDbName).orderByAsc(TableMeta::getTableName);
        Page<TableMeta> pg = tableMapper.selectPage(new Page<TableMeta>(Math.max(1, page), Math.min(Math.max(1, size), 200)), w);
        PageResult<TableMeta> result = PageResult.of(pg);
        return R.ok(result);
    }

    @GetMapping("/tables/{id}")
    @RequirePerm(Perm.DATASOURCE_VIEW)
    public R<TableMeta> table(@PathVariable Long id) {
        return R.ok(tableOf(UserContext.spaceId(), id));
    }

    /** 编辑表元数据：表注释、时间字段、是否允许问数使用、字段注释；保存后重建向量索引 */
    @PutMapping("/tables/{id}")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<TableMeta> updateTable(@PathVariable Long id, @RequestBody JsonNode b) {
        String spaceId = UserContext.spaceId();
        TableMeta t = tableOf(spaceId, id);
        if (b.has("tableComment")) {
            String c = text(b, "tableComment");
            t.setTableComment(c == null ? "" : limit(c, 1000));
        }
        if (b.has("columnsJson") && b.get("columnsJson").isArray()) {
            t.setColumnsJson(editColumns(t.getColumnsJson(), b.get("columnsJson")));
        }
        if (b.has("timeColumn")) {
            String tc = text(b, "timeColumn");
            if (tc == null || tc.isEmpty()) {
                t.setTimeColumn(null);
            } else {
                BizException.check(hasColumn(t.getColumnsJson(), tc), "时间字段不在该表的字段列表中: " + tc);
                t.setTimeColumn(tc);
            }
        }
        if (b.hasNonNull("enabled")) t.setEnabled(b.get("enabled").asBoolean());
        tableMapper.updateById(t);
        indexService.indexTable(t, pluginMapper.selectById(t.getPluginId()));
        return R.ok(tableMapper.selectById(t.getId()));
    }

    // ------------------------------------------------------------------ 预设 / 选项

    /** 各数据源类型预设（默认端口、传输方式）与外部 MCP Server 的接入示例 */
    @GetMapping("/presets")
    public R<ObjectNode> presets() {
        ArrayNode types = Json.arr();
        types.add(preset("doris", "Apache Doris", "MySQL 协议（FE 查询端口）", true));
        types.add(preset("starrocks", "StarRocks", "MySQL 协议（FE 查询端口）", true));
        types.add(preset("mysql", "MySQL", "MySQL 协议", true));
        types.add(preset("clickhouse", "ClickHouse", "HTTP 接口", true));
        types.add(preset("hive", "Apache Hive", "HiveServer2（Thrift）", true));
        types.add(preset("jdbc", "JDBC 连接", "PostgreSQL / Oracle / SQL Server / 达梦 / 人大金仓等，填 JDBC URL", true));
        types.add(preset("custom", "自定义 MCP Server", "stdio / streamable-http / sse", false));

        ObjectNode builtinMap = Json.obj();
        builtinMap.set("query", Json.obj().put("tool", "run_query").put("sql_arg", "sql").put("max_rows_arg", "max_rows").set("args", Json.obj()));
        builtinMap.set("list_tables", Json.obj().put("tool", "list_tables").put("db_arg", "database"));
        builtinMap.set("describe_table", Json.obj().put("tool", "describe_table").put("db_arg", "database").put("table_arg", "table"));
        builtinMap.set("export_csv", Json.obj().put("tool", "export_csv"));

        ArrayNode examples = Json.arr();

        // 示例 1：Apache Doris 官方 doris-mcp-server（工具名与内置 Server 不同，用 toolMap 适配）
        ObjectNode dorisMap = Json.obj();
        dorisMap.set("query", Json.obj().put("tool", "exec_query").put("sql_arg", "sql").put("max_rows_arg", "max_rows")
                .set("args", Json.obj().put("db_name", "your_database")));
        dorisMap.set("list_tables", Json.obj().put("tool", "get_db_table_list").put("db_arg", "db_name"));
        dorisMap.set("describe_table", Json.obj().put("tool", "get_table_schema").put("db_arg", "db_name").put("table_arg", "table_name"));
        ObjectNode dorisServer = Json.obj().put("type", "streamable-http").put("url", "http://127.0.0.1:3000/mcp");
        ObjectNode doris = Json.obj();
        doris.put("name", "Apache Doris 官方 doris-mcp-server");
        doris.put("description", "已经部署了官方 doris-mcp-server 时使用：填写它的 Streamable HTTP 地址，并用 toolMap 把 exec_query / get_db_table_list / get_table_schema 映射为查询、列表、表结构三个能力；query.args 里的 db_name 改成你的库名。");
        doris.put("dsType", "doris");
        doris.put("transport", "streamable-http");
        doris.set("mcpJson", Json.obj().set("mcpServers", Json.obj().set("doris-official", dorisServer)));
        doris.set("toolMap", dorisMap);
        examples.add(doris);

        // 示例 2：通用 Streamable HTTP MCP Server（带鉴权头）
        ObjectNode genericServer = Json.obj().put("type", "streamable-http").put("url", "https://mcp.example.com/mcp");
        genericServer.set("headers", Json.obj().put("Authorization", "Bearer <token>"));
        ObjectNode generic = Json.obj();
        generic.put("name", "通用 Streamable HTTP MCP Server");
        generic.put("description", "任意支持 Streamable HTTP / SSE 的 MCP Server：导入后请求头会作为密钥加密保存；若工具名与内置 Server 不同，在 toolMap 里指定查询、列表、表结构对应的工具与参数名。");
        generic.put("dsType", "custom");
        generic.put("transport", "streamable-http");
        generic.set("mcpJson", Json.obj().set("mcpServers", Json.obj().set("my-data-mcp", genericServer)));
        generic.set("toolMap", builtinMap);
        examples.add(generic);

        ObjectNode out = Json.obj();
        out.set("types", types);
        out.set("transports", Json.arr().add("builtin").add("stdio").add("streamable-http").add("sse"));
        out.put("builtinModule", McpService.BUILTIN_MODULE);
        out.set("defaultToolMap", builtinMap);
        out.set("examples", examples);
        out.set("jdbc", jdbcService.drivers());
        return R.ok(out);
    }

    /** 下拉选项（指标登记、评测集等处选择数据源） */
    @GetMapping("/options")
    public R<List<ObjectNode>> options() {
        List<ObjectNode> out = new ArrayList<>();
        for (ToolPlugin p : mcpService.list(UserContext.spaceId())) {
            ObjectNode o = Json.obj();
            o.put("id", p.getId());
            o.put("pluginKey", p.getPluginKey());
            o.put("name", p.getName());
            o.put("dsType", p.getDsType());
            o.put("status", p.getStatus());
            o.put("enabled", Boolean.TRUE.equals(p.getEnabled()));
            o.put("database", p.getConfig() == null ? "" : p.getConfig().path("database").asText(""));
            out.add(o);
        }
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 辅助：配置读写

    private ToolPlugin blank(String spaceId, String key) {
        ToolPlugin p = new ToolPlugin();
        p.setSpaceId(spaceId);
        p.setType("mcp");
        p.setPluginKey(key);
        p.setName(key);
        p.setDsType("doris");
        p.setTransport("builtin");
        p.setEndpoint("");
        p.setAuthMode("none");
        p.setConfig(Json.obj());
        p.setEnabled(true);
        p.setStatus("unknown");
        p.setCreatedBy(UserContext.userId());
        return p;
    }

    /** 把请求体里出现的字段写到实体上；config 里误带的 password / token 会被移到密钥里，返回这些被移出的密钥 */
    private ObjectNode applyBody(ToolPlugin p, JsonNode b) {
        ObjectNode moved = Json.obj();
        String name = text(b, "name");
        if (name != null && !name.isEmpty()) p.setName(limit(name, 128));
        if (b.has("description")) {
            String d = text(b, "description");
            p.setDescription(d == null ? "" : limit(d, 1000));
        }
        String dsType = text(b, "dsType");
        if (dsType != null && !dsType.isEmpty()) p.setDsType(dsType.toLowerCase());
        String transport = text(b, "transport");
        if (transport != null && !transport.isEmpty()) p.setTransport(transport.toLowerCase());
        if (b.has("endpoint")) {
            String ep = text(b, "endpoint");
            p.setEndpoint(ep == null ? "" : ep);
        }
        String authMode = text(b, "authMode");
        if (authMode != null && !authMode.isEmpty()) p.setAuthMode(authMode);
        if (b.has("headers")) {
            JsonNode h = b.get("headers");
            BizException.check(h.isNull() || h.isObject(), "headers 必须是 JSON 对象");
            p.setHeaders(h.isNull() ? Json.obj() : h);
        }
        if (b.has("config")) {
            JsonNode c = b.get("config");
            BizException.check(c.isNull() || c.isObject(), "config 必须是 JSON 对象");
            ObjectNode cfg = c.isNull() ? Json.obj() : (ObjectNode) c.deepCopy();
            for (String k : List.of("password", "token")) {
                JsonNode v = cfg.remove(k);
                if (v != null && v.isTextual() && !v.asText().isEmpty()) moved.put(k, v.asText());
            }
            BizException.check(!cfg.has("toolMap") || cfg.get("toolMap").isNull() || cfg.get("toolMap").isObject(), "toolMap 必须是 JSON 对象");
            if (cfg.has("toolMap") && (cfg.get("toolMap").isNull() || cfg.get("toolMap").size() == 0)) cfg.remove("toolMap");
            BizException.check(!cfg.has("args") || cfg.get("args").isArray(), "args 必须是字符串数组");
            BizException.check(!cfg.has("env") || cfg.get("env").isObject(), "env 必须是 JSON 对象");
            p.setConfig(cfg);
        }
        if (b.hasNonNull("enabled")) p.setEnabled(b.get("enabled").asBoolean());
        return moved;
    }

    private void validate(ToolPlugin p) {
        BizException.check(p.getName() != null && !p.getName().isBlank(), "名称不能为空");
        BizException.check(TRANSPORTS.contains(p.getTransport()), "接入方式只能是 builtin（直连）/ stdio / streamable-http / sse");
        BizException.check(DS_TYPES.contains(p.getDsType()), "数据源类型只能是 doris / starrocks / clickhouse / mysql / hive / jdbc / custom");
        BizException.check(!"jdbc".equals(p.getDsType()) || "builtin".equals(p.getTransport()), "JDBC 数据源由 GET 直接连库，接入方式只能是直连（builtin）");
        if (p.getConfig() == null || !p.getConfig().isObject()) p.setConfig(Json.obj());
        ObjectNode cfg = (ObjectNode) p.getConfig();
        switch (p.getTransport()) {
            case "builtin" -> {
                BizException.check(!"custom".equals(p.getDsType()), "直连（builtin）只支持 doris / starrocks / mysql / clickhouse / hive / jdbc；自定义 MCP 请通过 MCP Server 接入（stdio / streamable-http / sse）");
                if ("jdbc".equals(p.getDsType())) {
                    validateJdbc(cfg);
                } else {
                    BizException.check(!cfg.path("host").asText("").isBlank(), "请填写主机地址");
                    if (cfg.path("port").asInt(0) <= 0) cfg.put("port", DEFAULT_PORTS.getOrDefault(p.getDsType(), 9030));
                }
                p.setEndpoint("");
            }
            case "stdio" -> {
                BizException.check(!cfg.path("command").asText("").isBlank(), "请填写启动命令 command");
                p.setEndpoint("");
            }
            default -> {
                String ep = p.getEndpoint() == null ? "" : p.getEndpoint().trim();
                BizException.check(ep.startsWith("http://") || ep.startsWith("https://"), "请填写以 http:// 或 https:// 开头的 MCP 地址");
                BizException.check(ep.length() <= 1000, "MCP 地址过长");
                p.setEndpoint(ep);
            }
        }
    }

    /** JDBC：URL 和连接属性过安全检查；方言、驱动、超时规范化；去掉别的接入方式才有的字段 */
    private void validateJdbc(ObjectNode cfg) {
        String url = cfg.path("url").asText("").trim();
        cfg.put("url", url);
        JsonNode params = cfg.get("params");
        BizException.check(params == null || params.isNull() || params.isObject(), "连接属性必须是 JSON 对象，例如 {\"sslmode\": \"require\"}");
        if (params != null && (params.isNull() || params.size() == 0)) cfg.remove("params");
        JdbcService.checkUrl(url, cfg.get("params"));
        String dialect = cfg.path("sqlDialect").asText("").trim().toLowerCase();
        BizException.check(JdbcService.DIALECTS.contains(dialect), "不支持的 SQL 方言：" + dialect);
        cfg.put("sqlDialect", dialect);
        long driverId = cfg.path("driverId").asLong(0);
        if (driverId <= 0) cfg.remove("driverId");
        else BizException.check(jdbcService.driverExists(driverId), "选的 JDBC 驱动不存在，可能已被平台管理员删除");
        int timeout = cfg.path("timeout").asInt(120);
        cfg.put("timeout", Math.max(5, Math.min(timeout <= 0 ? 120 : timeout, 1800)));
        String db = cfg.path("database").asText("").trim();
        BizException.check(db.isEmpty() || db.matches("^[A-Za-z0-9_\\-\\u4e00-\\u9fa5$.]+$"), "默认库 / schema 名只能包含字母、数字、下划线、横线、点、$ 和中文");
        cfg.put("database", db);
        for (String k : List.of("host", "port", "command", "args", "env", "toolMap")) cfg.remove(k);
    }

    private String fingerprint(ToolPlugin p) {
        return p.getDsType() + "|" + p.getTransport() + "|" + p.getEndpoint() + "|"
                + (p.getConfig() == null ? "" : Json.write(p.getConfig())) + "|"
                + (p.getHeaders() == null ? "" : Json.write(p.getHeaders()));
    }

    private boolean keyExists(String spaceId, String key) {
        return pluginMapper.selectCount(new LambdaQueryWrapper<ToolPlugin>()
                .eq(ToolPlugin::getSpaceId, spaceId).eq(ToolPlugin::getPluginKey, key)) > 0;
    }

    private static String normalizeKey(String raw) {
        String k = raw == null ? "" : raw.trim().replaceAll("[^a-zA-Z0-9_-]", "-");
        if (k.isEmpty() || !Character.isLetter(k.charAt(0)) || k.charAt(0) > 'z') k = "mcp-" + k;
        if (k.length() > 63) k = k.substring(0, 63);
        BizException.check(KEY.matcher(k).matches(), "键名不合法");
        return k;
    }

    private static boolean isBuiltinCommand(ArrayNode args) {
        for (JsonNode a : args) if (McpService.BUILTIN_MODULE.equals(a.asText())) return true;
        return false;
    }

    private static String guessDsType(String hint) {
        String h = hint == null ? "" : hint.toLowerCase();
        for (String t : List.of("starrocks", "doris", "clickhouse", "mysql", "hive")) if (h.contains(t)) return t;
        return "custom";
    }

    private ObjectNode view(ToolPlugin p) {
        ObjectNode o = (ObjectNode) Json.tree(p);
        if (p.getConfig() == null) o.set("config", Json.obj());
        boolean hasSecret = p.getSecretEnc() != null && !p.getSecretEnc().isEmpty();
        ObjectNode info = Json.obj();
        ObjectNode mcpJson = Json.obj();
        try {
            ObjectNode secret = mcpService.readSecret(p);
            hasSecret = secret.size() > 0;
            info.put("password", !secret.path("password").asText("").isEmpty());
            info.put("token", !secret.path("token").asText("").isEmpty());
            ArrayNode envKeys = Json.arr();
            if (secret.path("env").isObject()) secret.get("env").fieldNames().forEachRemaining(envKeys::add);
            ArrayNode headerKeys = Json.arr();
            if (secret.path("headers").isObject()) secret.get("headers").fieldNames().forEachRemaining(headerKeys::add);
            info.set("env", envKeys);
            info.set("headers", headerKeys);
            mcpJson = mcpService.mcpJson(p);
        } catch (Exception e) {
            o.put("secretError", e.getMessage());
        }
        o.put("hasSecret", hasSecret);
        o.set("secretInfo", info);
        o.set("mcpJson", mcpJson);
        o.put("toolCount", toolMapper.selectCount(new LambdaQueryWrapper<ToolItem>().eq(ToolItem::getPluginId, p.getId())));
        o.put("tableCount", tableMapper.selectCount(new LambdaQueryWrapper<TableMeta>().eq(TableMeta::getPluginId, p.getId())));
        return o;
    }

    private ObjectNode preset(String dsType, String label, String transportHint, boolean builtin) {
        ObjectNode o = Json.obj();
        o.put("dsType", dsType);
        o.put("label", label);
        o.put("defaultPort", DEFAULT_PORTS.get(dsType));
        o.put("transportHint", transportHint);
        o.put("builtin", builtin);
        return o;
    }

    // ------------------------------------------------------------------ 辅助：工具 / 表

    private void refreshTools(Long pluginId, ArrayNode tools) {
        toolMapper.delete(new LambdaQueryWrapper<ToolItem>().eq(ToolItem::getPluginId, pluginId));
        for (JsonNode t : tools) {
            String name = t.path("name").asText("");
            if (name.isEmpty()) continue;
            ToolItem item = new ToolItem();
            item.setPluginId(pluginId);
            item.setName(limit(name, 128));
            item.setDescription(t.path("description").asText(""));
            item.setRiskLevel(riskOf(name));
            item.setInputSchema(t.path("inputSchema").isObject() ? t.get("inputSchema") : Json.obj());
            item.setEnabled(true);
            toolMapper.insert(item);
        }
    }

    /** 按工具名粗略标注风险等级，仅用于界面提示 */
    private static String riskOf(String name) {
        String n = name.toLowerCase();
        if (n.matches(".*(drop|delete|truncate|alter|insert|update|write|create|grant|kill|manage).*")) return "high";
        if (n.matches(".*(exec|run|export|call).*")) return "medium";
        return "low";
    }

    private TableMeta tableOf(String spaceId, Long id) {
        TableMeta t = id == null ? null : tableMapper.selectById(id);
        if (t == null || !t.getSpaceId().equals(spaceId)) throw BizException.notFound("数据表");
        return t;
    }

    private TableMeta upsertTable(String spaceId, ToolPlugin p, String db, String name, JsonNode item, JsonNode desc) {
        BizException.check(db.length() <= 128 && name.length() <= 256, "库名或表名过长");
        TableMeta t = tableMapper.selectOne(new LambdaQueryWrapper<TableMeta>()
                .eq(TableMeta::getPluginId, p.getId()).eq(TableMeta::getDbName, db).eq(TableMeta::getTableName, name).last("limit 1"));
        boolean isNew = t == null;
        if (isNew) {
            t = new TableMeta();
            t.setSpaceId(spaceId);
            t.setPluginId(p.getId());
            t.setDbName(db);
            t.setTableName(name);
            t.setEnabled(true);
            t.setIndexStatus("pending");
        }
        // 表注释、时间字段：只有当前为空才用数据源返回的值，保留用户改过的内容
        String srcComment = desc.path("comment").asText(item.path("comment").asText(""));
        if (isBlank(t.getTableComment()) && !srcComment.isBlank()) t.setTableComment(limit(srcComment, 1000));
        String srcTime = desc.path("time_column").asText("");
        if (isBlank(t.getTimeColumn()) && !srcTime.isBlank()) t.setTimeColumn(limit(srcTime, 128));
        t.setColumnsJson(mergeColumns(t.getColumnsJson(), desc.path("columns")));
        if (item.hasNonNull("row_count")) t.setRowCount(item.get("row_count").asLong());
        else if (desc.hasNonNull("row_count")) t.setRowCount(desc.get("row_count").asLong());
        t.setSyncedAt(LocalDateTime.now());
        if (isNew) tableMapper.insert(t);
        else tableMapper.updateById(t);
        return t;
    }

    /** 以数据源返回的字段为准；用户编辑过的字段注释（edited=true）保留，数据源无注释时也保留已有注释 */
    private static ArrayNode mergeColumns(JsonNode old, JsonNode fresh) {
        Map<String, JsonNode> prev = new HashMap<>();
        if (old != null && old.isArray()) old.forEach(c -> prev.put(c.path("name").asText(), c));
        ArrayNode out = Json.arr();
        if (fresh == null || !fresh.isArray()) return old != null && old.isArray() ? (ArrayNode) old : out;
        for (JsonNode c : fresh) {
            String name = c.path("name").asText("");
            if (name.isEmpty()) continue;
            ObjectNode o = Json.obj();
            o.put("name", name);
            o.put("type", c.path("type").asText(""));
            String comment = c.path("comment").asText("");
            JsonNode before = prev.get(name);
            if (before != null) {
                boolean edited = before.path("edited").asBoolean(false);
                String oldComment = before.path("comment").asText("");
                if (edited || (comment.isBlank() && !oldComment.isBlank())) comment = oldComment;
                if (edited) o.put("edited", true);
            }
            o.put("comment", comment);
            o.put("key", c.path("key").asText(""));
            out.add(o);
        }
        return out;
    }

    /** 用户只能改字段注释：字段名/类型以同步结果为准，注释变化的字段打上 edited 标记 */
    private static JsonNode editColumns(JsonNode old, JsonNode incoming) {
        if (old == null || !old.isArray() || old.size() == 0) {
            ArrayNode out = Json.arr();
            for (JsonNode c : incoming) {
                String name = c.path("name").asText("").trim();
                if (name.isEmpty()) continue;
                out.add(Json.obj().put("name", name).put("type", c.path("type").asText(""))
                        .put("comment", c.path("comment").asText("")).put("key", c.path("key").asText("")).put("edited", true));
            }
            return out;
        }
        Map<String, String> comments = new LinkedHashMap<>();
        for (JsonNode c : incoming) comments.put(c.path("name").asText(""), c.path("comment").asText(""));
        ArrayNode out = Json.arr();
        for (JsonNode c : old) {
            ObjectNode o = (ObjectNode) c.deepCopy();
            String name = c.path("name").asText("");
            if (comments.containsKey(name)) {
                String nc = comments.get(name).trim();
                if (!nc.equals(c.path("comment").asText(""))) {
                    o.put("comment", limit(nc, 500));
                    o.put("edited", true);
                }
            }
            out.add(o);
        }
        return out;
    }

    private static boolean hasColumn(JsonNode columns, String name) {
        if (columns == null || !columns.isArray()) return false;
        for (JsonNode c : columns) if (name.equalsIgnoreCase(c.path("name").asText())) return true;
        return false;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String text(JsonNode b, String field) {
        JsonNode v = b == null ? null : b.get(field);
        return v == null || v.isNull() ? null : v.asText().trim();
    }

    private static String limit(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
