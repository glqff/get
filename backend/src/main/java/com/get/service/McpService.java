package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Crypto;
import com.get.common.Json;
import com.get.config.AppProperties;
import com.get.entity.PluginEntities.TableMeta;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.TableMetaMapper;
import com.get.mapper.Mappers.ToolPluginMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 配置：每个数据源就是一个 MCP Server。
 * transport=builtin 时由执行器以 stdio 拉起内置 SQL MCP Server（支持 doris/starrocks/mysql/clickhouse/hive）；
 * dsType=jdbc 也是内置 Server，但查数由后端用 JDBC 驱动执行（JdbcService），执行器只拿到数据源 id 和 SQL 方言，拿不到密码；
 * 其余 transport 直接连接外部 MCP Server，并用 toolMap 适配工具名与参数名。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class McpService {
    public static final String BUILTIN_MODULE = "app.mcp_servers.sql_server";

    private final ToolPluginMapper pluginMapper;
    private final TableMetaMapper tableMapper;
    private final Crypto crypto;
    private final AppProperties props;

    public ToolPlugin get(String spaceId, Long id) {
        ToolPlugin p = id == null ? null : pluginMapper.selectById(id);
        if (p == null || !p.getSpaceId().equals(spaceId)) throw BizException.notFound("MCP 数据源");
        return p;
    }

    public List<ToolPlugin> list(String spaceId) {
        return pluginMapper.selectList(new LambdaQueryWrapper<ToolPlugin>()
                .eq(ToolPlugin::getSpaceId, spaceId).orderByAsc(ToolPlugin::getId));
    }

    /** 默认数据源：第一个启用的 */
    public ToolPlugin defaultServer(String spaceId) {
        return pluginMapper.selectOne(new LambdaQueryWrapper<ToolPlugin>()
                .eq(ToolPlugin::getSpaceId, spaceId).eq(ToolPlugin::getEnabled, true)
                .orderByAsc(ToolPlugin::getId).last("limit 1"));
    }

    public ObjectNode readSecret(ToolPlugin p) {
        JsonNode n = p.getSecretEnc() == null ? null : Json.readQuiet(crypto.decrypt(p.getSecretEnc()));
        return n != null && n.isObject() ? (ObjectNode) n : Json.obj();
    }

    /** 合并写入密钥：字段值为空字符串表示不修改，null 节点表示删除 */
    public void writeSecret(ToolPlugin p, JsonNode incoming) {
        if (incoming == null || !incoming.isObject()) return;
        ObjectNode cur = readSecret(p);
        incoming.fields().forEachRemaining(f -> {
            JsonNode v = f.getValue();
            if (v == null || v.isNull()) cur.remove(f.getKey());
            else if (v.isTextual() && v.asText().isEmpty()) return;
            else if (v.isObject() && cur.path(f.getKey()).isObject()) {
                ObjectNode sub = (ObjectNode) cur.get(f.getKey());
                v.fields().forEachRemaining(sf -> {
                    if (sf.getValue().isNull()) sub.remove(sf.getKey());
                    else if (!(sf.getValue().isTextual() && sf.getValue().asText().isEmpty())) sub.set(sf.getKey(), sf.getValue());
                });
            } else cur.set(f.getKey(), v);
        });
        p.setSecretEnc(crypto.encrypt(Json.write(cur)));
    }

    /**
     * 写 SQL、解析改写 SQL 时用的方言：JDBC 数据源按配置的方言（没配就按 URL 猜，猜不出来是通用 SQL「jdbc」），
     * 其他数据源就是数据源类型本身
     */
    public static String sqlDialect(ToolPlugin p) {
        if (p == null) return "";
        if (!"jdbc".equals(p.getDsType())) return p.getDsType();
        JsonNode c = p.getConfig() == null ? Json.obj() : p.getConfig();
        String d = c.path("sqlDialect").asText("").trim().toLowerCase();
        if (d.isEmpty()) d = JdbcService.kindOf(c.path("url").asText("")).dialect();
        return d.isEmpty() ? "jdbc" : d;
    }

    /** 给执行器的 MCP 数据源 spec（含解密后的密钥） */
    public ObjectNode executorSpec(ToolPlugin p) {
        return buildSpec(p, false);
    }

    public ArrayNode executorSpecs(String spaceId) {
        ArrayNode a = Json.arr();
        for (ToolPlugin p : list(spaceId)) {
            if (Boolean.TRUE.equals(p.getEnabled())) a.add(executorSpec(p));
        }
        return a;
    }

    /** 标准 mcpServers JSON（密钥打码），用于界面展示/复制 */
    public ObjectNode mcpJson(ToolPlugin p) {
        ObjectNode spec = buildSpec(p, true);
        ObjectNode server = Json.obj();
        if (spec.hasNonNull("endpoint") && !spec.path("endpoint").asText().isBlank()) {
            server.put("type", spec.path("transport").asText());
            server.put("url", spec.path("endpoint").asText());
            if (spec.path("headers").size() > 0) server.set("headers", spec.get("headers"));
        } else {
            server.put("command", spec.path("command").asText());
            server.set("args", spec.path("args"));
            server.set("env", spec.path("env"));
        }
        ObjectNode root = Json.obj();
        root.set("mcpServers", Json.obj().set(p.getPluginKey(), server));
        return root;
    }

    private ObjectNode buildSpec(ToolPlugin p, boolean masked) {
        JsonNode cfg = p.getConfig() == null ? Json.obj() : p.getConfig();
        ObjectNode secret = readSecret(p);
        ObjectNode n = Json.obj();
        n.put("id", p.getId());
        n.put("key", p.getPluginKey());
        n.put("name", p.getName());
        n.put("ds_type", sqlDialect(p));
        n.put("transport", p.getTransport());
        n.put("database", cfg.path("database").asText(""));
        n.put("timeout", cfg.path("timeout").asInt(120));
        if (cfg.has("toolMap") && cfg.get("toolMap").isObject()) n.set("tool_map", cfg.get("toolMap"));

        String transport = p.getTransport() == null ? "builtin" : p.getTransport();
        if ("streamable-http".equals(transport) || "sse".equals(transport)) {
            n.put("endpoint", p.getEndpoint());
            ObjectNode headers = Json.obj();
            if (p.getHeaders() != null && p.getHeaders().isObject()) headers.setAll((ObjectNode) p.getHeaders());
            if (secret.path("headers").isObject()) {
                secret.get("headers").fields().forEachRemaining(f ->
                        headers.put(f.getKey(), masked ? Crypto.mask(f.getValue().asText()) : f.getValue().asText()));
            }
            String token = secret.path("token").asText("");
            if (!token.isEmpty()) headers.put("Authorization", "Bearer " + (masked ? Crypto.mask(token) : token));
            n.set("headers", headers);
            return n;
        }

        ObjectNode env = Json.obj();
        if (cfg.path("env").isObject()) cfg.get("env").fields().forEachRemaining(f -> env.put(f.getKey(), f.getValue().asText()));
        if (secret.path("env").isObject()) {
            secret.get("env").fields().forEachRemaining(f ->
                    env.put(f.getKey(), masked ? Crypto.mask(f.getValue().asText()) : f.getValue().asText()));
        }
        if ("builtin".equals(transport)) {
            n.put("command", "python");
            n.set("args", Json.arr().add("-m").add(BUILTIN_MODULE));
            if ("jdbc".equals(p.getDsType())) {
                // JDBC：内置 Server 的查数、列表、表结构、导出都回调后端（/api/internal/jdbc/*），连接串和密码不出后端
                String url = cfg.path("url").asText("");
                n.put("jdbc", true);
                n.put("probe_sql", JdbcService.probeSql(url));
                env.put("GET_DS_DIALECT", "jdbc");
                env.put("GET_DS_JDBC_ID", String.valueOf(p.getId()));
                env.put("GET_DS_SQL_DIALECT", sqlDialect(p));
                env.put("GET_DS_JDBC_KIND", JdbcService.kindOf(url).label());
                env.put("GET_DS_DATABASE", cfg.path("database").asText(""));
                env.put("GET_DS_TIMEOUT", String.valueOf(cfg.path("timeout").asInt(120)));
                n.set("env", env);
                return n;
            }
            env.put("GET_DS_DIALECT", p.getDsType());
            env.put("GET_DS_HOST", cfg.path("host").asText(""));
            env.put("GET_DS_PORT", cfg.path("port").asText(""));
            env.put("GET_DS_USER", cfg.path("user").asText(""));
            String pwd = secret.path("password").asText("");
            env.put("GET_DS_PASSWORD", masked ? (pwd.isEmpty() ? "" : "******") : pwd);
            env.put("GET_DS_DATABASE", cfg.path("database").asText(""));
            if (cfg.path("params").isObject() && cfg.get("params").size() > 0) env.put("GET_DS_PARAMS", Json.write(cfg.get("params")));
        } else {
            n.put("command", cfg.path("command").asText(""));
            n.set("args", cfg.path("args").isArray() ? cfg.get("args") : Json.arr());
        }
        n.set("env", env);
        return n;
    }

    /** 允许问数使用的表清单（名称 + 注释，不含字段），供执行器做选表兜底与白名单 */
    public ArrayNode tablesBrief(String spaceId) {
        Map<Long, String> keys = new HashMap<>();
        for (ToolPlugin p : list(spaceId)) {
            if (Boolean.TRUE.equals(p.getEnabled())) keys.put(p.getId(), p.getPluginKey());
        }
        ArrayNode a = Json.arr();
        if (keys.isEmpty()) return a;
        List<TableMeta> tables = tableMapper.selectList(new LambdaQueryWrapper<TableMeta>()
                .eq(TableMeta::getSpaceId, spaceId).eq(TableMeta::getEnabled, true)
                .select(TableMeta::getId, TableMeta::getPluginId, TableMeta::getDbName, TableMeta::getTableName,
                        TableMeta::getTableComment, TableMeta::getTimeColumn, TableMeta::getRowCount));
        for (TableMeta t : tables) {
            String key = keys.get(t.getPluginId());
            if (key == null) continue;
            ObjectNode o = Json.obj();
            o.put("plugin_id", t.getPluginId());
            o.put("server_key", key);
            o.put("database", t.getDbName());
            o.put("table", t.getTableName());
            o.put("comment", t.getTableComment());
            o.put("time_column", t.getTimeColumn());
            o.put("row_count", t.getRowCount());
            a.add(o);
        }
        return a;
    }

    /** 第一个空间：把环境变量里的数据源写成内置 SQL MCP Server */
    @EventListener
    public void onSpaceCreated(SpaceCreatedEvent e) {
        try {
            AppProperties.Seed seed = props.getSeed();
            if (!e.first() || seed.getDsHost() == null || seed.getDsHost().isBlank()) return;
            String type = seed.getDsType() == null || seed.getDsType().isBlank() ? "doris" : seed.getDsType();
            ToolPlugin p = new ToolPlugin();
            p.setSpaceId(e.spaceId());
            p.setType("mcp");
            p.setPluginKey(type + "-" + (seed.getDsDatabase() == null || seed.getDsDatabase().isBlank() ? "default" : seed.getDsDatabase()));
            p.setName(seed.getDsName() == null || seed.getDsName().isBlank() ? type.toUpperCase() + " 数据源" : seed.getDsName());
            p.setDescription("由环境变量初始化的默认数据源（直连）");
            p.setDsType(type);
            p.setTransport("builtin");
            p.setAuthMode("none");
            ObjectNode cfg = Json.obj();
            cfg.put("host", seed.getDsHost());
            cfg.put("port", seed.getDsPort() == null ? 9030 : seed.getDsPort());
            cfg.put("user", seed.getDsUser());
            cfg.put("database", seed.getDsDatabase() == null ? "" : seed.getDsDatabase());
            p.setConfig(cfg);
            p.setSecretEnc(crypto.encrypt(Json.write(Json.obj().put("password", seed.getDsPassword() == null ? "" : seed.getDsPassword()))));
            p.setEnabled(true);
            p.setStatus("unknown");
            p.setCreatedBy(e.ownerId());
            pluginMapper.insert(p);
            log.info("seeded default datasource {} for space {}", p.getPluginKey(), e.spaceId());
        } catch (Exception ex) {
            log.warn("seed datasource failed: {}", ex.getMessage());
        }
    }
}
