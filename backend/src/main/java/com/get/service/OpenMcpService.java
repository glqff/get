package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.config.AppProperties;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.BiEntities.Report;
import com.get.entity.ChatSession;
import com.get.entity.ChatTurn;
import com.get.entity.OpenEntities.CliTool;
import com.get.entity.PluginEntities.TableMeta;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.ChatSessionMapper;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.mapper.Mappers.ReportMapper;
import com.get.mapper.Mappers.TableMetaMapper;
import com.get.web.ReportController;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * GET 对外的 MCP 服务里的工具：让别的 AI（Claude Code、Cursor、自建 Agent……）调用这个平台。
 * 每个工具都以令牌主人的身份、在令牌绑定的空间里执行，权限与他在页面上能做的事一致：
 * 问数走完整主链路（选表、指标口径、Harness 数据过滤都在），不会绕过任何一层。
 * 协议层（JSON-RPC、初始化、工具清单）在 web/OpenMcpController。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OpenMcpService {
    private static final Map<String, String> RISK_LABEL = Map.of("read", "只读", "write", "写", "high-risk-write", "高危写");

    private final RunService runService;
    private final McpService mcpService;
    private final CliService cliService;
    private final ChatSessionMapper sessionMapper;
    private final ChatTurnMapper turnMapper;
    private final TableMetaMapper tableMapper;
    private final MetricDefMapper metricMapper;
    private final ReportMapper reportMapper;
    private final ReportController reportController;
    private final AppProperties props;

    /** perms：有其中任意一个权限就能用 */
    private record Tool(String name, String title, String description, ObjectNode schema, boolean readOnly, List<String> perms) {}

    private static final List<Tool> TOOLS = List.of(
            new Tool("ask_data", "问数",
                    "用自然语言向 GET 提一个数据问题（要指标、要明细、做分析都可以）。GET 会选表、读指标口径、经过数据权限过滤后生成 SQL 并执行，"
                            + "返回回答、关键数字、数据表、分析建议和用到的 SQL。一次通常要 30~90 秒；等不到结果时会返回 turn_id，用 get_answer 继续取。"
                            + "想在同一个话题里追问（例如「按卖家拆开看」「换成最近 30 天」），带上之前返回的 session_id。",
                    schema(fields(
                            "question", prop("string", "要问的问题，一句话，和在页面上提问一样，例如：最近 7 天的工单量是多少"),
                            "session_id", prop("string", "可选。上一次返回的 session_id，带上它表示接着那次会话追问"),
                            "wait_seconds", intProp("最多等多少秒再返回（5~110，默认 55）", 5, 110)), "question"),
                    false, List.of(Perm.CHAT_USE)),
            new Tool("get_answer", "取问数结果",
                    "取某一次提问的结果。ask_data 没等到结果、返回了 turn_id 时用它继续取；也可以用来重新读取之前的结果。",
                    schema(fields(
                            "turn_id", prop("integer", "ask_data 返回的 turn_id"),
                            "wait_seconds", intProp("还在执行时最多再等多少秒（0~110，默认 30）", 0, 110)), "turn_id"),
                    true, List.of(Perm.CHAT_USE)),
            new Tool("list_tables", "数据表清单",
                    "列出当前空间里可以用来问数的数据表（库名、表名、说明、大概行数）。想知道 GET 里有什么数据时先看这个。",
                    schema(fields(
                            "keyword", prop("string", "可选。按表名或说明过滤"),
                            "limit", intProp("最多返回多少张（1~200，默认 50）", 1, 200))),
                    true, List.of(Perm.CHAT_USE, Perm.DATASOURCE_VIEW)),
            new Tool("describe_table", "表结构",
                    "查看一张数据表的字段、类型和说明。",
                    schema(fields("table", prop("string", "表名，或「库名.表名」")), "table"),
                    true, List.of(Perm.CHAT_USE, Perm.DATASOURCE_VIEW)),
            new Tool("list_metrics", "指标口径",
                    "列出当前空间登记的指标：名称、编码、单位、口径说明和口径 SQL。问数时 GET 会自动套用这些口径；想知道某个数是怎么算的，看这里。",
                    schema(fields(
                            "keyword", prop("string", "可选。按指标名称、编码或口径说明过滤"),
                            "limit", intProp("最多返回多少个（1~100，默认 30）", 1, 100))),
                    true, List.of(Perm.METRIC_VIEW, Perm.CHAT_USE)),
            new Tool("list_reports", "报表清单",
                    "列出我能看到的报表（我自己的 + 空间里已发布的）。",
                    schema(fields()),
                    true, List.of(Perm.FAVORITE_USE)),
            new Tool("get_report", "报表内容",
                    "读取一张报表的内容：标题、AI 总结，以及每个组件的数据摘要（指标卡的数字、图表的类目与数值、表格的前几行）。数据是报表里保存的快照。",
                    schema(fields("report_id", prop("integer", "list_reports 返回的报表 id")), "report_id"),
                    true, List.of(Perm.FAVORITE_USE)),
            new Tool("list_cli_tools", "CLI 工具清单",
                    "列出当前空间登记的命令行工具（例如飞书 CLI），以及每个工具允许执行到哪一级（只读 / 写 / 高危写）。",
                    schema(fields()),
                    true, List.of(Perm.DATASOURCE_VIEW)),
            new Tool("cli_help", "CLI 命令帮助",
                    "查看某个命令行工具的帮助：不带 args 是总览，带上命令路径是那条命令的参数说明和风险级别。执行前先用它确认命令和参数。",
                    schema(fields(
                            "tool", prop("string", "工具键名，见 list_cli_tools"),
                            "args", strArray("可选。命令路径，每个词一项，例如 [\"im\", \"+chat-list\"]")), "tool"),
                    true, List.of(Perm.DATASOURCE_VIEW)),
            new Tool("run_cli", "执行 CLI 命令",
                    "执行某个命令行工具的一条命令。参数按数组传，每个参数一项，不经过 shell。每条命令会先判定风险级别，"
                            + "超过该工具允许的级别会被拦下、不会执行；高危写（删除、撤回这类）还需要使用者明确确认后带 confirm=true。",
                    schema(fields(
                            "tool", prop("string", "工具键名，见 list_cli_tools"),
                            "args", strArray("命令和参数，每项一个，例如 [\"im\", \"+chat-list\", \"--page-size\", \"10\"]"),
                            "confirm", prop("boolean", "只在执行高危写操作、且使用者已经明确确认时才传 true")), "tool", "args"),
                    false, List.of(Perm.DATASOURCE_EDIT)));

    // ------------------------------------------------------------------ 清单与分发

    /** 当前调用者有权限使用的工具（MCP tools/list 的格式） */
    public ArrayNode listTools() {
        ArrayNode a = Json.arr();
        for (Tool t : TOOLS) {
            if (!allowed(t)) continue;
            ObjectNode o = Json.obj();
            o.put("name", t.name());
            o.put("title", t.title());
            o.put("description", t.description());
            o.set("inputSchema", t.schema());
            ObjectNode ann = Json.obj();
            ann.put("title", t.title());
            ann.put("readOnlyHint", t.readOnly());
            o.set("annotations", ann);
            a.add(o);
        }
        return a;
    }

    /** 执行一个工具，返回 MCP 的 CallToolResult；工具名不存在时返回 null */
    public ObjectNode call(String name, JsonNode args) {
        Tool tool = TOOLS.stream().filter(t -> t.name().equals(name)).findFirst().orElse(null);
        if (tool == null) return null;
        JsonNode a = args != null && args.isObject() ? args : Json.obj();
        try {
            if (!allowed(tool)) return error("当前账号在这个空间里没有使用「" + tool.title() + "」的权限。");
            return switch (name) {
                case "ask_data" -> askData(a);
                case "get_answer" -> getAnswer(a);
                case "list_tables" -> listTables(a);
                case "describe_table" -> describeTable(a);
                case "list_metrics" -> listMetrics(a);
                case "list_reports" -> listReports();
                case "get_report" -> getReport(a);
                case "list_cli_tools" -> listCliTools();
                case "cli_help" -> cliHelp(a);
                case "run_cli" -> runCli(a);
                default -> error("这个工具还没有实现。");
            };
        } catch (BizException e) {
            return error(e.getMessage());
        } catch (Exception e) {
            log.warn("mcp tool {} failed", name, e);
            return error("执行出错：" + e.getMessage());
        }
    }

    private boolean allowed(Tool t) {
        for (String p : t.perms()) if (UserContext.has(p)) return true;
        return false;
    }

    // ------------------------------------------------------------------ 问数

    private ObjectNode askData(JsonNode a) {
        String q = a.path("question").asText("").trim();
        BizException.check(!q.isEmpty(), "question 不能为空");
        BizException.check(q.length() <= 2000, "问题太长（最多 2000 字）");
        String sid = a.path("session_id").asText("").trim();
        ChatSession s = sid.isEmpty()
                ? runService.createSession(UserContext.spaceId(), UserContext.userId(), q, "mcp", null)
                : ownSession(sid);
        ChatTurn t = runService.ask(s, q, null, "mcp", UserContext.userId(), null);
        return turnResult(waitTurn(t.getId(), clamp(a.path("wait_seconds").asInt(55), 5, 110)));
    }

    private ObjectNode getAnswer(JsonNode a) {
        long id = a.path("turn_id").asLong(0);
        BizException.check(id > 0, "turn_id 不能为空");
        ChatTurn t = turnMapper.selectById(id);
        if (t == null || !t.getSpaceId().equals(UserContext.spaceId())) throw BizException.notFound("问数回合");
        ownSession(t.getSessionId());
        int wait = clamp(a.path("wait_seconds").asInt(30), 0, 110);
        if ("running".equals(t.getStatus()) && wait > 0) t = waitTurn(id, wait);
        return turnResult(t);
    }

    private ChatSession ownSession(String id) {
        ChatSession s = sessionMapper.selectById(id);
        if (s == null || !s.getSpaceId().equals(UserContext.spaceId())) throw BizException.notFound("会话");
        if (!Objects.equals(s.getCreatorId(), UserContext.userId())) throw BizException.forbidden();
        return s;
    }

    private ChatTurn waitTurn(Long id, int seconds) {
        long deadline = System.currentTimeMillis() + seconds * 1000L;
        while (true) {
            ChatTurn t = turnMapper.selectById(id);
            if (t == null) throw BizException.notFound("问数回合");
            if (!"running".equals(t.getStatus()) || System.currentTimeMillis() >= deadline) return t;
            try {
                Thread.sleep(700);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return t;
            }
        }
    }

    /** 把一个回合整理成给模型看的文字 + 结构化结果 */
    private ObjectNode turnResult(ChatTurn t) {
        String url = props.getPublicUrl() + "/chat/" + t.getSessionId();
        ObjectNode sc = Json.obj();
        sc.put("status", t.getStatus());
        sc.put("session_id", t.getSessionId());
        sc.put("turn_id", t.getId());
        sc.put("question", t.getQuestion());
        sc.put("url", url);
        if ("running".equals(t.getStatus())) {
            return ok("还在执行，没有等到结果。稍后调用 get_answer（turn_id=" + t.getId() + "）继续取，也可以在 GET 里打开：" + url, sc);
        }
        if (!"success".equals(t.getStatus())) {
            sc.put("error", t.getError());
            ObjectNode r = error("这次问数没有成功（" + t.getStatus() + "）：" + (t.getError() == null ? "没有给出原因" : t.getError()) + "\n会话：" + url);
            r.set("structuredContent", sc);
            return r;
        }
        JsonNode res = t.getResult() == null ? Json.obj() : t.getResult();
        StringBuilder sb = new StringBuilder();
        sc.put("intent", t.getIntent());
        String answer = t.getAnswer() == null ? "" : t.getAnswer().trim();
        sc.put("answer", answer);
        if (!answer.isEmpty()) sb.append(answer).append("\n\n");

        JsonNode tr = res.path("time_range");
        if (tr.isObject() && tr.hasNonNull("start")) {
            sb.append("时间范围：").append(tr.path("start").asText()).append(" ~ ").append(tr.path("end").asText()).append("\n\n");
            sc.set("time_range", tr);
        }
        JsonNode kpis = res.path("kpis");
        if (kpis.isArray() && kpis.size() > 0) {
            sb.append("关键数字：\n");
            for (JsonNode k : kpis) {
                sb.append("- ").append(k.path("label").asText("")).append("：").append(k.path("value").asText("")).append(k.path("unit").asText(""));
                String sub = k.path("sub").asText("");
                if (!sub.isBlank()) sb.append("（").append(sub).append("）");
                sb.append("\n");
            }
            sb.append("\n");
            sc.set("kpis", kpis);
        }
        JsonNode table = res.path("table");
        if (table.isObject() && table.path("columns").isArray() && table.path("columns").size() > 0) {
            ArrayNode cols = Json.arr();
            for (JsonNode c : table.path("columns")) {
                String label = c.path("label").asText("");
                cols.add(label.isBlank() ? c.path("name").asText("") : label);
            }
            JsonNode rows = table.path("rows");
            long total = table.path("total").asLong(rows.size());
            int shown = Math.min(rows.size(), 30);
            sb.append("数据（共 ").append(total).append(" 行，下面是前 ").append(shown).append(" 行）：\n").append(markdown(cols, rows, 30)).append("\n");
            ObjectNode to = Json.obj();
            to.set("columns", cols);
            to.set("rows", head(rows, 100));
            to.put("total", total);
            sc.set("table", to);
        }
        ArrayNode charts = Json.arr();
        for (JsonNode c : res.path("charts")) {
            ObjectNode co = Json.obj();
            co.put("title", c.path("title").asText(""));
            co.put("type", c.path("type").asText(""));
            co.set("categories", head(c.path("categories"), 60));
            ArrayNode series = Json.arr();
            for (JsonNode s : c.path("series")) series.add(Json.obj().put("name", s.path("name").asText("")).set("data", head(s.path("data"), 60)));
            co.set("series", series);
            charts.add(co);
        }
        if (charts.size() > 0) sc.set("charts", charts);
        String insight = res.path("insight").path("text").asText("").trim();
        if (!insight.isEmpty()) {
            sb.append("分析建议：\n").append(RunService.truncate(insight, 2000)).append("\n\n");
            sc.put("insight", RunService.truncate(insight, 4000));
        }
        ArrayNode sqls = Json.arr();
        for (JsonNode st : res.path("sql_steps")) {
            String sql = st.path("sql").asText("").trim();
            if (sql.isEmpty()) continue;
            String title = st.path("title").asText(st.path("purpose").asText(""));
            sb.append("SQL").append(title.isBlank() ? "" : "（" + title + "）").append("：\n```sql\n").append(RunService.truncate(sql, 3000)).append("\n```\n");
            sqls.add(Json.obj().put("title", title).put("sql", RunService.truncate(sql, 6000)).put("rows", st.path("rows").asInt(0)));
        }
        if (sqls.size() > 0) sc.set("sql", sqls);
        sb.append("\n在 GET 里打开这次会话：").append(url).append("\n接着追问时带上 session_id=").append(t.getSessionId());
        return ok(sb.toString(), sc);
    }

    // ------------------------------------------------------------------ 数据表 / 指标

    private ObjectNode listTables(JsonNode a) {
        String kw = a.path("keyword").asText("").trim().toLowerCase(Locale.ROOT);
        int limit = clamp(a.path("limit").asInt(50), 1, 200);
        ArrayNode all = mcpService.tablesBrief(UserContext.spaceId());
        ArrayNode hit = Json.arr();
        int matched = 0;
        StringBuilder sb = new StringBuilder();
        for (JsonNode t : all) {
            String name = t.path("table").asText("");
            String comment = t.path("comment").asText("");
            if (!kw.isEmpty() && !name.toLowerCase(Locale.ROOT).contains(kw) && !comment.toLowerCase(Locale.ROOT).contains(kw)) continue;
            matched++;
            if (hit.size() >= limit) continue;
            hit.add(t);
            String db = t.path("database").asText("");
            sb.append("- ").append(db.isBlank() ? "" : db + ".").append(name);
            if (!comment.isBlank()) sb.append(" — ").append(comment);
            sb.append("（数据源 ").append(t.path("server_key").asText(""));
            if (t.hasNonNull("row_count")) sb.append("，约 ").append(t.path("row_count").asLong()).append(" 行");
            if (t.hasNonNull("time_column")) sb.append("，时间列 ").append(t.path("time_column").asText());
            sb.append("）\n");
        }
        String head = matched == 0 ? (kw.isEmpty() ? "当前空间还没有可以问数的数据表。" : "没有匹配「" + kw + "」的数据表。")
                : "共 " + matched + " 张表" + (matched > hit.size() ? "，下面是前 " + hit.size() + " 张" : "") + "：\n";
        ObjectNode sc = Json.obj();
        sc.put("total", matched);
        sc.set("tables", hit);
        return ok(head + sb, sc);
    }

    private ObjectNode describeTable(JsonNode a) {
        String name = a.path("table").asText("").trim();
        BizException.check(!name.isEmpty(), "table 不能为空");
        String db = null;
        String tbl = name;
        int dot = name.lastIndexOf('.');
        if (dot > 0 && dot < name.length() - 1) {
            db = name.substring(0, dot);
            tbl = name.substring(dot + 1);
        }
        String spaceId = UserContext.spaceId();
        Set<Long> enabledServers = new HashSet<>();
        for (ToolPlugin p : mcpService.list(spaceId)) if (Boolean.TRUE.equals(p.getEnabled())) enabledServers.add(p.getId());
        TableMeta found = null;
        for (TableMeta t : tableMapper.selectList(new LambdaQueryWrapper<TableMeta>()
                .eq(TableMeta::getSpaceId, spaceId).eq(TableMeta::getEnabled, true).eq(TableMeta::getTableName, tbl))) {
            if (!enabledServers.contains(t.getPluginId())) continue;
            if (db != null && !db.equalsIgnoreCase(t.getDbName())) continue;
            found = t;
            break;
        }
        if (found == null) throw new BizException("没有找到数据表「" + name + "」。先用 list_tables 看有哪些表。");
        StringBuilder sb = new StringBuilder();
        String full = (found.getDbName() == null || found.getDbName().isBlank() ? "" : found.getDbName() + ".") + found.getTableName();
        sb.append("表 ").append(full);
        if (found.getTableComment() != null && !found.getTableComment().isBlank()) sb.append("：").append(found.getTableComment());
        sb.append("\n");
        if (found.getTimeColumn() != null && !found.getTimeColumn().isBlank()) sb.append("时间列：").append(found.getTimeColumn()).append("\n");
        if (found.getRowCount() != null) sb.append("大约 ").append(found.getRowCount()).append(" 行\n");
        ArrayNode cols = Json.arr();
        sb.append("\n| 字段 | 类型 | 说明 |\n| --- | --- | --- |\n");
        if (found.getColumnsJson() != null && found.getColumnsJson().isArray()) {
            for (JsonNode c : found.getColumnsJson()) {
                sb.append("| ").append(cell(c.path("name"))).append(" | ").append(cell(c.path("type"))).append(" | ").append(cell(c.path("comment"))).append(" |\n");
                cols.add(Json.obj().put("name", c.path("name").asText("")).put("type", c.path("type").asText("")).put("comment", c.path("comment").asText("")));
            }
        }
        ObjectNode sc = Json.obj();
        sc.put("table", full);
        sc.put("comment", found.getTableComment());
        sc.put("time_column", found.getTimeColumn());
        sc.put("row_count", found.getRowCount());
        sc.set("columns", cols);
        return ok(sb.toString(), sc);
    }

    private ObjectNode listMetrics(JsonNode a) {
        String kw = a.path("keyword").asText("").trim();
        int limit = clamp(a.path("limit").asInt(30), 1, 100);
        LambdaQueryWrapper<MetricDef> w = new LambdaQueryWrapper<MetricDef>()
                .eq(MetricDef::getSpaceId, UserContext.spaceId()).eq(MetricDef::getStatus, "active");
        if (!kw.isEmpty()) w.and(x -> x.like(MetricDef::getName, kw).or().like(MetricDef::getCode, kw).or().like(MetricDef::getCaliber, kw));
        w.orderByDesc(MetricDef::getUseCount).orderByAsc(MetricDef::getId).last("limit " + limit);
        List<MetricDef> list = metricMapper.selectList(w);
        ArrayNode items = Json.arr();
        StringBuilder sb = new StringBuilder(list.isEmpty() ? (kw.isEmpty() ? "当前空间还没有登记指标。" : "没有匹配「" + kw + "」的指标。") : "共 " + list.size() + " 个指标：\n");
        for (MetricDef m : list) {
            sb.append("- ").append(m.getName()).append("（").append(m.getCode());
            if (m.getUnit() != null && !m.getUnit().isBlank()) sb.append("，单位 ").append(m.getUnit());
            sb.append("）");
            if (m.getCaliber() != null && !m.getCaliber().isBlank()) sb.append("：").append(RunService.truncate(m.getCaliber(), 300));
            sb.append("\n");
            ObjectNode o = Json.obj();
            o.put("code", m.getCode());
            o.put("name", m.getName());
            o.put("unit", m.getUnit());
            o.put("period", m.getPeriod());
            o.put("caliber", m.getCaliber());
            o.put("caliber_sql", RunService.truncate(m.getCaliberSql(), 3000));
            o.set("source_tables", m.getSourceTables() == null ? Json.arr() : m.getSourceTables());
            items.add(o);
        }
        ObjectNode sc = Json.obj();
        sc.set("metrics", items);
        return ok(sb.toString(), sc);
    }

    // ------------------------------------------------------------------ 报表

    private ObjectNode listReports() {
        Long userId = UserContext.userId();
        List<Report> reports = reportMapper.selectList(new LambdaQueryWrapper<Report>()
                .eq(Report::getSpaceId, UserContext.spaceId())
                .and(x -> x.eq(Report::getOwnerId, userId).or().eq(Report::getStatus, "published"))
                .orderByDesc(Report::getUpdatedAt).orderByDesc(Report::getId).last("limit 100"));
        ArrayNode items = Json.arr();
        StringBuilder sb = new StringBuilder(reports.isEmpty() ? "还没有可以看的报表。" : "共 " + reports.size() + " 张报表：\n");
        for (Report r : reports) {
            int n = r.getLayout() != null && r.getLayout().isArray() ? r.getLayout().size() : 0;
            boolean mine = Objects.equals(r.getOwnerId(), userId);
            sb.append("- [").append(r.getId()).append("] ").append(r.getTitle()).append("（").append("published".equals(r.getStatus()) ? "已发布" : "草稿")
                    .append("，").append(n).append(" 个组件").append(mine ? "，我的" : "").append("）\n");
            ObjectNode o = Json.obj();
            o.put("id", r.getId());
            o.put("title", r.getTitle());
            o.put("description", r.getDescription());
            o.put("status", r.getStatus());
            o.put("widgets", n);
            o.put("mine", mine);
            o.put("updated_at", r.getUpdatedAt() == null ? null : r.getUpdatedAt().toString());
            o.put("url", props.getPublicUrl() + "/reports/" + r.getId());
            items.add(o);
        }
        ObjectNode sc = Json.obj();
        sc.set("reports", items);
        return ok(sb.toString(), sc);
    }

    private ObjectNode getReport(JsonNode a) {
        long id = a.path("report_id").asLong(0);
        BizException.check(id > 0, "report_id 不能为空");
        ObjectNode o = reportController.outline(id);
        String url = props.getPublicUrl() + "/reports/" + id;
        o.put("url", url);
        StringBuilder sb = new StringBuilder("# ").append(o.path("title").asText("")).append("\n");
        String desc = o.path("description").asText("");
        if (!desc.isBlank()) sb.append(desc).append("\n");
        String summary = o.path("summary").asText("");
        if (!summary.isBlank()) sb.append("\n## AI 总结\n").append(summary).append("\n");
        for (JsonNode w : o.path("widgets")) {
            sb.append("\n## ").append(w.path("title").asText("")).append("\n").append(w.path("content").asText("")).append("\n");
        }
        sb.append("\n在 GET 里打开：").append(url);
        return ok(sb.toString(), o);
    }

    // ------------------------------------------------------------------ CLI 工具

    private ObjectNode listCliTools() {
        ArrayNode items = Json.arr();
        StringBuilder sb = new StringBuilder();
        for (CliTool t : cliService.list(UserContext.spaceId())) {
            if (!Boolean.TRUE.equals(t.getEnabled())) continue;
            sb.append("- ").append(t.getToolKey()).append("：").append(t.getName()).append("（程序 ").append(t.getCommand())
                    .append("，允许到「").append(RISK_LABEL.getOrDefault(t.getMaxRisk(), t.getMaxRisk())).append("」）");
            if (t.getDescription() != null && !t.getDescription().isBlank()) sb.append(" ").append(t.getDescription());
            if (!"lark".equals(t.getPreset()) && t.getConfig() != null) {
                // 自定义 CLI：把登记的命令前缀告诉调用方，免得它去试清单以外的命令
                List<String> cmds = new ArrayList<>();
                for (JsonNode r : t.getConfig().path("rules")) {
                    if (cmds.size() >= 12) break;
                    String risk = r.path("risk").asText("read");
                    cmds.add(r.path("prefix").asText("") + "（" + RISK_LABEL.getOrDefault(risk, risk) + "）");
                }
                if (!cmds.isEmpty()) sb.append("；登记的命令：").append(String.join("、", cmds));
                String fallback = t.getConfig().path("defaultRisk").asText("");
                sb.append(fallback.isEmpty() ? "；其余命令不执行" : "；其余命令按「" + RISK_LABEL.getOrDefault(fallback, fallback) + "」执行");
            }
            sb.append("\n");
            items.add(Json.obj().put("tool", t.getToolKey()).put("name", t.getName()).put("command", t.getCommand())
                    .put("max_risk", t.getMaxRisk()).put("description", t.getDescription()));
        }
        ObjectNode sc = Json.obj();
        sc.set("tools", items);
        if (items.size() == 0) return ok("当前空间还没有登记可用的 CLI 工具。", sc);
        return ok("可用的 CLI 工具：\n" + sb + "\n先用 cli_help 看命令和参数，再用 run_cli 执行。", sc);
    }

    private ObjectNode cliHelp(JsonNode a) {
        CliTool t = cliService.byKey(UserContext.spaceId(), a.path("tool").asText(""));
        JsonNode r = cliService.help(t, a.path("args"));
        if (!r.path("ok").asBoolean(false) && r.path("text").asText("").isBlank()) return error(r.path("error").asText("没有取到帮助"));
        String risk = r.path("risk").asText("");
        String text = (risk.isBlank() ? "" : "风险级别：" + RISK_LABEL.getOrDefault(risk, risk) + "\n\n") + r.path("text").asText("");
        return ok(RunService.truncate(text, 30000), null);
    }

    private ObjectNode runCli(JsonNode a) {
        CliTool t = cliService.byKey(UserContext.spaceId(), a.path("tool").asText(""));
        BizException.check(a.path("args").isArray(), "args 要按数组传，每个参数一项");
        JsonNode r = cliService.run(t, a.path("args"), a.path("confirm").asBoolean(false), "mcp:" + UserContext.userId());
        ObjectNode sc = Json.obj();
        sc.put("ok", r.path("ok").asBoolean(false));
        sc.put("blocked", r.path("blocked").asBoolean(false));
        sc.put("risk", r.path("risk").asText(null));
        sc.put("command", r.path("command").asText(""));
        sc.put("exit_code", r.path("exit_code").isNumber() ? r.path("exit_code").asInt() : null);
        if (r.path("data").isContainerNode()) sc.set("data", r.get("data"));
        if (r.path("blocked").asBoolean(false)) {
            ObjectNode e = error("没有执行：" + r.path("error").asText("被策略拦下"));
            e.set("structuredContent", sc);
            return e;
        }
        StringBuilder sb = new StringBuilder("$ ").append(r.path("command").asText("")).append("\n");
        String risk = r.path("risk").asText("");
        if (!risk.isBlank()) sb.append("风险级别：").append(RISK_LABEL.getOrDefault(risk, "local".equals(risk) ? "本地（不访问飞书）" : risk)).append("\n");
        String out = r.path("stdout").asText("").trim();
        String err = r.path("stderr").asText("").trim();
        if (!out.isEmpty()) sb.append("\n").append(RunService.truncate(out, 30000)).append("\n");
        if (r.path("truncated").asBoolean(false)) sb.append("\n（输出太长，已截断）\n");
        if (!r.path("ok").asBoolean(false)) {
            sb.append("\n执行失败：").append(r.path("error").asText("退出码 " + r.path("exit_code").asText("?")));
            if (!err.isEmpty() && out.isEmpty()) sb.append("\n").append(RunService.truncate(err, 4000));
            ObjectNode e = error(sb.toString());
            e.set("structuredContent", sc);
            return e;
        }
        return ok(sb.toString(), sc);
    }

    // ------------------------------------------------------------------ 辅助

    private static ObjectNode ok(String text, JsonNode structured) {
        ObjectNode r = Json.obj();
        ArrayNode content = Json.arr();
        content.add(Json.obj().put("type", "text").put("text", text));
        r.set("content", content);
        if (structured != null) r.set("structuredContent", structured);
        r.put("isError", false);
        return r;
    }

    private static ObjectNode error(String message) {
        ObjectNode r = ok(message, null);
        r.put("isError", true);
        return r;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(v, max));
    }

    private static ArrayNode head(JsonNode arr, int n) {
        ArrayNode a = Json.arr();
        if (arr != null && arr.isArray()) for (int i = 0; i < Math.min(n, arr.size()); i++) a.add(arr.get(i));
        return a;
    }

    private static String cell(JsonNode v) {
        if (v == null || v.isNull() || v.isMissingNode()) return "";
        String s = v.isValueNode() ? v.asText() : v.toString();
        s = s.replace("|", "\\|").replace("\r", " ").replace("\n", " ");
        return s.length() > 120 ? s.substring(0, 120) + "…" : s;
    }

    /** 行可能是数组（按列顺序）或对象（按列名），都能画成 Markdown 表格 */
    private static String markdown(ArrayNode cols, JsonNode rows, int max) {
        StringBuilder sb = new StringBuilder("|");
        for (JsonNode c : cols) sb.append(" ").append(cell(c)).append(" |");
        sb.append("\n|");
        for (int i = 0; i < cols.size(); i++) sb.append(" --- |");
        sb.append("\n");
        int n = 0;
        if (rows != null && rows.isArray()) {
            for (JsonNode row : rows) {
                if (n++ >= max) break;
                sb.append("|");
                for (int i = 0; i < cols.size(); i++) {
                    JsonNode v = row.isArray() ? row.get(i) : row.get(cols.get(i).asText());
                    sb.append(" ").append(cell(v)).append(" |");
                }
                sb.append("\n");
            }
        }
        return sb.toString();
    }

    private static ObjectNode fields(Object... kv) {
        ObjectNode o = Json.obj();
        for (int i = 0; i + 1 < kv.length; i += 2) o.set((String) kv[i], (JsonNode) kv[i + 1]);
        return o;
    }

    private static ObjectNode prop(String type, String description) {
        return Json.obj().put("type", type).put("description", description);
    }

    private static ObjectNode intProp(String description, int min, int max) {
        return prop("integer", description).put("minimum", min).put("maximum", max);
    }

    private static ObjectNode strArray(String description) {
        ObjectNode p = prop("array", description);
        p.set("items", Json.obj().put("type", "string"));
        return p;
    }

    private static ObjectNode schema(ObjectNode properties, String... required) {
        ObjectNode s = Json.obj();
        s.put("type", "object");
        s.set("properties", properties);
        if (required.length > 0) {
            ArrayNode req = Json.arr();
            for (String r : required) req.add(r);
            s.set("required", req);
        }
        return s;
    }
}
