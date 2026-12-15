package com.get.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.R;
import com.get.entity.BiEntities.HarnessRule;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.HarnessRuleMapper;
import com.get.service.ExecutorClient;
import com.get.service.HarnessService;
import com.get.service.McpService;
import com.get.service.SpaceService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;

/**
 * 数据过滤 Harness 规则：行级过滤、强制时间过滤、敏感字段脱敏 / 禁用、行数上限、跨表策略、记忆过滤。
 * 规则在问数链路里的生效顺序：先过滤（用户筛选 + 权限）→ 生成 SQL → 校验 / 改写 → 才查询。
 */
@RestController
@RequestMapping("/api/harness")
@RequiredArgsConstructor
public class HarnessController {
    private static final Set<String> RULE_TYPES = Set.of("row_filter", "time_filter", "column_mask", "column_deny",
            "row_limit", "join_policy", "memory_filter");
    private static final Set<String> SCOPES = Set.of("space", "role", "user");
    private static final Set<String> OPS = Set.of("=", "!=", "in", "not in", "like", ">", ">=", "<", "<=", "between");

    private final HarnessRuleMapper ruleMapper;
    private final HarnessService harnessService;
    private final McpService mcpService;
    private final SpaceService spaceService;
    private final ExecutorClient executor;

    @GetMapping("/rules")
    @RequirePerm(Perm.HARNESS_VIEW)
    public R<List<HarnessRule>> rules() {
        return R.ok(harnessService.list(UserContext.spaceId()));
    }

    @PostMapping("/rules")
    @RequirePerm(Perm.HARNESS_EDIT)
    public R<HarnessRule> create(@RequestBody JsonNode b) {
        HarnessRule r = new HarnessRule();
        r.setSpaceId(UserContext.spaceId());
        String type = text(b, "ruleType");
        BizException.check(type != null && RULE_TYPES.contains(type), "规则类型不合法: " + type);
        r.setRuleType(type);
        r.setScopeType("space");
        r.setPriority(100);
        r.setEnabled(true);
        r.setIsSystem(false);
        r.setCreatedBy(UserContext.userId());
        apply(r, b, true);
        BizException.check(r.getName() != null && !r.getName().isBlank(), "规则名称不能为空");
        BizException.check(r.getConfig() != null, "请填写规则参数 config");
        ruleMapper.insert(r);
        return R.ok(ruleMapper.selectById(r.getId()));
    }

    @PutMapping("/rules/{id}")
    @RequirePerm(Perm.HARNESS_EDIT)
    public R<HarnessRule> update(@PathVariable Long id, @RequestBody JsonNode b) {
        HarnessRule r = rule(id);
        apply(r, b, !Boolean.TRUE.equals(r.getIsSystem()));
        ruleMapper.updateById(r);
        return R.ok(ruleMapper.selectById(r.getId()));
    }

    @DeleteMapping("/rules/{id}")
    @RequirePerm(Perm.HARNESS_EDIT)
    public R<Void> delete(@PathVariable Long id) {
        HarnessRule r = rule(id);
        BizException.check(!Boolean.TRUE.equals(r.getIsSystem()), "系统内置规则不能删除，可以停用或调整参数");
        ruleMapper.deleteById(r.getId());
        return R.ok();
    }

    /** SQL 预检：按当前用户生效的规则校验 / 改写一条 SQL，不执行查询 */
    @PostMapping("/check")
    @RequirePerm(Perm.HARNESS_VIEW)
    public R<ObjectNode> check(@RequestBody JsonNode b) {
        String spaceId = UserContext.spaceId();
        Long userId = UserContext.userId();
        String sql = b.hasNonNull("sql") ? b.get("sql").asText() : "";
        BizException.check(!sql.isBlank(), "请输入要检查的 SQL");
        ToolPlugin p = b.hasNonNull("pluginId") ? mcpService.get(spaceId, b.get("pluginId").asLong()) : mcpService.defaultServer(spaceId);
        BizException.check(p != null, "请先在「MCP 配置」中添加数据源");

        UserContext.Ctx ctx = UserContext.get();
        ObjectNode user = Json.obj();
        user.put("id", userId);
        user.put("username", ctx.getUsername());
        user.put("display_name", ctx.getDisplayName());
        user.put("role", ctx.getRoleCode());
        user.set("attrs", spaceService.memberAttrs(spaceId, userId));

        ObjectNode body = Json.obj();
        body.put("sql", sql);
        body.put("ds_type", McpService.sqlDialect(p));
        // 带上数据源：执行器要读表结构才知道时间字段，才能补时间过滤、检查禁查字段
        body.set("server", mcpService.executorSpec(p));
        body.set("harness", harnessService.payload(spaceId, userId, ctx.getRoleCode(), ctx.getPerms()));
        body.set("user", user);
        if (b.path("timeRange").isObject()) body.set("time_range", b.get("timeRange"));
        JsonNode r = executor.post("/harness/check", body, 60);

        ObjectNode out = Json.obj();
        out.put("ok", r.path("ok").asBoolean(false));
        out.put("finalSql", r.path("final_sql").asText(""));
        out.set("applied", r.path("applied").isArray() ? r.get("applied") : Json.arr());
        out.set("violations", r.path("violations").isArray() ? r.get("violations") : Json.arr());
        out.set("tables", r.path("tables").isArray() ? r.get("tables") : Json.arr());
        if (r.hasNonNull("error")) out.put("error", r.get("error").asText());
        out.put("dsType", p.getDsType());
        out.put("server", p.getName());
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 辅助

    private HarnessRule rule(Long id) {
        HarnessRule r = id == null ? null : ruleMapper.selectById(id);
        if (r == null || !r.getSpaceId().equals(UserContext.spaceId())) throw BizException.notFound("Harness 规则");
        return r;
    }

    /** full=false（系统规则）时只允许改：说明、参数、优先级、启停 */
    private void apply(HarnessRule r, JsonNode b, boolean full) {
        if (full) {
            String name = text(b, "name");
            if (name != null && !name.isEmpty()) {
                BizException.check(name.length() <= 128, "规则名称最长 128 个字符");
                r.setName(name);
            }
            String type = text(b, "ruleType");
            if (type != null && !type.isEmpty() && !type.equals(r.getRuleType())) {
                BizException.check(RULE_TYPES.contains(type), "规则类型不合法: " + type);
                r.setRuleType(type);
            }
            String scope = text(b, "scopeType");
            if (scope != null && !scope.isEmpty()) {
                BizException.check(SCOPES.contains(scope), "生效范围只能是 space / role / user");
                r.setScopeType(scope);
            }
            if (b.has("scopeRef")) {
                String ref = text(b, "scopeRef");
                r.setScopeRef(ref == null || ref.isEmpty() ? null : limit(ref, 256));
            }
            if (b.has("tablePattern")) {
                String tp = text(b, "tablePattern");
                r.setTablePattern(tp == null || tp.isEmpty() ? null : limit(tp, 256));
            }
            if ("space".equals(r.getScopeType())) r.setScopeRef(null);
            else BizException.check(r.getScopeRef() != null && !r.getScopeRef().isBlank(),
                    "role".equals(r.getScopeType()) ? "请填写生效的角色标识（多个用逗号分隔）" : "请填写生效的用户 ID（多个用逗号分隔）");
        }
        if (b.has("description")) {
            String d = text(b, "description");
            r.setDescription(d == null ? "" : limit(d, 512));
        }
        if (b.hasNonNull("priority")) r.setPriority(Math.max(0, Math.min(b.get("priority").asInt(100), 100000)));
        if (b.hasNonNull("enabled")) r.setEnabled(b.get("enabled").asBoolean());
        if (b.has("config")) {
            JsonNode c = b.get("config");
            if (c != null && c.isTextual()) c = Json.read(c.asText());
            BizException.check(c != null && c.isObject(), "config 必须是 JSON 对象");
            r.setConfig(normalize(r.getRuleType(), (ObjectNode) c.deepCopy()));
        } else if (r.getConfig() != null && r.getConfig().isObject()) {
            // 规则类型变了但没带 config 时，也按新类型校验一遍
            r.setConfig(normalize(r.getRuleType(), (ObjectNode) r.getConfig().deepCopy()));
        }
    }

    /** 按规则类型校验参数并补默认值 */
    private static ObjectNode normalize(String type, ObjectNode c) {
        switch (type) {
            case "row_filter" -> {
                BizException.check(!c.path("column").asText("").isBlank(), "行级过滤：请填写过滤字段 column");
                String op = c.path("op").asText("=").trim().toLowerCase();
                BizException.check(OPS.contains(op), "行级过滤：操作符只能是 " + String.join(" / ", List.of("=", "!=", "in", "not in", "like", ">", ">=", "<", "<=", "between")));
                c.put("op", op);
                JsonNode v = c.get("value");
                BizException.check(v != null && !v.isNull() && !(v.isTextual() && v.asText().isBlank()),
                        "行级过滤：请填写过滤值 value，可用 {{user.username}}、{{user.id}}、{{user.attrs.xxx}} 引用当前用户");
                if (("in".equals(op) || "not in".equals(op) || "between".equals(op)) && v.isTextual()) {
                    // in / between 的值允许用逗号分隔的字符串书写
                    ArrayNode arr = Json.arr();
                    for (String s : v.asText().split("[,，]")) if (!s.isBlank()) arr.add(s.trim());
                    c.set("value", arr);
                }
                if ("between".equals(op)) BizException.check(c.get("value").isArray() && c.get("value").size() == 2, "行级过滤：between 需要两个值");
                String onMissing = c.path("onMissing").asText("deny");
                BizException.check(onMissing.equals("deny") || onMissing.equals("skip"), "行级过滤：onMissing 只能是 deny（缺少用户属性时拒绝查询）或 skip（跳过该规则）");
                c.put("onMissing", onMissing);
            }
            case "time_filter" -> {
                int def = c.path("defaultDays").asInt(30);
                int max = c.path("maxDays").asInt(366);
                BizException.check(def >= 1 && def <= 3660, "强制时间过滤：defaultDays 需在 1 ~ 3660 之间");
                BizException.check(max >= def, "强制时间过滤：maxDays 不能小于 defaultDays");
                c.put("defaultDays", def);
                c.put("maxDays", max);
                // 维表 / 快照表：不强制时间过滤。缺省为 dim_*；显式传空数组表示全部表都要过滤
                ArrayNode ex = Json.arr();
                JsonNode raw = c.get("exemptTables");
                if (raw == null || raw.isNull()) ex.add("dim_*");
                else if (raw.isTextual()) {
                    for (String s : raw.asText().split("[,，\\s]+")) if (!s.isBlank()) ex.add(s.trim());
                } else if (raw.isArray()) {
                    for (JsonNode n : raw) if (!n.asText("").isBlank()) ex.add(n.asText().trim());
                }
                c.set("exemptTables", ex);
            }
            case "column_mask", "column_deny" -> {
                JsonNode patterns = c.get("patterns");
                if (patterns != null && patterns.isTextual()) {
                    ArrayNode arr = Json.arr();
                    for (String s : patterns.asText().split("[,，\\s]+")) if (!s.isBlank()) arr.add(s.trim());
                    patterns = arr;
                }
                BizException.check(patterns != null && patterns.isArray() && patterns.size() > 0, "请填写字段匹配模式 patterns（支持 * 通配，如 *mobile*）");
                ArrayNode cleaned = Json.arr();
                for (JsonNode p : patterns) if (!p.asText("").isBlank()) cleaned.add(p.asText().trim());
                BizException.check(cleaned.size() > 0, "请填写字段匹配模式 patterns（支持 * 通配，如 *mobile*）");
                c.set("patterns", cleaned);
            }
            case "row_limit" -> {
                int preview = c.path("preview").asInt(200);
                int export = c.path("export").asInt(100000);
                BizException.check(preview >= 1 && preview <= 1000, "行数上限：页面展示行数 preview 需在 1 ~ 1000 之间");
                BizException.check(export >= preview && export <= 1_000_000, "行数上限：导出行数 export 需在 preview ~ 1000000 之间");
                c.put("preview", preview);
                c.put("export", export);
            }
            case "join_policy" -> {
                String mode = c.path("mode").asText("segmented");
                BizException.check(mode.equals("segmented") || mode.equals("allow"), "跨表策略：mode 只能是 segmented（分段查询）或 allow（允许 JOIN）");
                c.put("mode", mode);
            }
            case "memory_filter" -> {
                double minScore = c.path("minScore").asDouble(0.45);
                int topK = c.path("topK").asInt(8);
                int maxChars = c.path("maxChars").asInt(6000);
                BizException.check(minScore >= 0 && minScore <= 1, "记忆过滤：minScore 需在 0 ~ 1 之间");
                BizException.check(topK >= 1 && topK <= 50, "记忆过滤：topK 需在 1 ~ 50 之间");
                BizException.check(maxChars >= 500 && maxChars <= 50000, "记忆过滤：maxChars 需在 500 ~ 50000 之间");
                c.put("minScore", minScore);
                c.put("topK", topK);
                c.put("maxChars", maxChars);
                c.put("humanFirst", c.path("humanFirst").asBoolean(true));
            }
            default -> throw new BizException("规则类型不合法: " + type);
        }
        return c;
    }

    private static String text(JsonNode b, String field) {
        JsonNode v = b == null ? null : b.get(field);
        return v == null || v.isNull() ? null : v.asText().trim();
    }

    private static String limit(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
