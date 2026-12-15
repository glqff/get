package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.R;
import com.get.entity.BiEntities.Favorite;
import com.get.entity.ChatTurn;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.FavoriteMapper;
import com.get.mapper.Mappers.ToolPluginMapper;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 收藏夹：把问数结果里的图表 / 明细表 / SQL / 分析建议 / 总结收藏起来，之后可自由组合成报表。
 * 收藏只属于本人；payload 是前端从回合结果里截取的快照，refresh 用保存的 SQL 重新取数。
 */
@RestController
@RequestMapping("/api/favorites")
@RequiredArgsConstructor
@RequirePerm(Perm.FAVORITE_USE)
public class FavoriteController {
    private static final Set<String> TYPES = Set.of("chart", "table", "sql", "insight", "summary");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final FavoriteMapper favoriteMapper;
    private final ChatTurnMapper turnMapper;
    private final ToolPluginMapper pluginMapper;
    private final McpService mcpService;
    private final HarnessService harnessService;
    private final SpaceService spaceService;
    private final ExecutorClient executor;
    private final com.get.config.AppProperties props;

    @GetMapping
    public R<List<Favorite>> list(@RequestParam(required = false) String type,
                                  @RequestParam(defaultValue = "") String q,
                                  @RequestParam(required = false) String folder) {
        LambdaQueryWrapper<Favorite> w = new LambdaQueryWrapper<Favorite>()
                .eq(Favorite::getSpaceId, UserContext.spaceId()).eq(Favorite::getUserId, UserContext.userId());
        if (type != null && !type.isBlank()) w.eq(Favorite::getItemType, type);
        if (!q.isBlank()) w.like(Favorite::getTitle, q.trim());
        if (folder != null && !folder.isBlank()) w.eq(Favorite::getFolder, folder);
        w.orderByDesc(Favorite::getId).last("limit 500");
        return R.ok(favoriteMapper.selectList(w));
    }

    @GetMapping("/folders")
    public R<List<String>> folders() {
        List<Favorite> rows = favoriteMapper.selectList(new LambdaQueryWrapper<Favorite>()
                .select(Favorite::getId, Favorite::getFolder)
                .eq(Favorite::getSpaceId, UserContext.spaceId()).eq(Favorite::getUserId, UserContext.userId())
                .isNotNull(Favorite::getFolder));
        List<String> out = rows.stream().filter(Objects::nonNull).map(Favorite::getFolder)
                .filter(f -> f != null && !f.isBlank()).distinct().sorted().toList();
        return R.ok(out);
    }

    @GetMapping("/{id}")
    public R<Favorite> get(@PathVariable Long id) {
        return R.ok(own(id));
    }

    @PostMapping
    public R<Favorite> create(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        String itemType = body.path("itemType").asText("");
        BizException.check(TYPES.contains(itemType), "itemType 只能是 chart / table / sql / insight / summary");
        JsonNode payload = body.get("payload");
        BizException.check(payload != null && payload.isObject(), "缺少收藏内容 payload");
        BizException.check(Json.write(payload).length() <= 4_000_000, "收藏内容过大");

        Favorite f = new Favorite();
        f.setSpaceId(spaceId);
        f.setUserId(UserContext.userId());
        f.setItemType(itemType);
        String title = body.path("title").asText("").trim();
        if (body.hasNonNull("turnId")) {
            ChatTurn t = turnMapper.selectOne(new LambdaQueryWrapper<ChatTurn>()
                    .select(ChatTurn::getId, ChatTurn::getSpaceId, ChatTurn::getSessionId, ChatTurn::getQuestion)
                    .eq(ChatTurn::getId, body.get("turnId").asLong()));
            if (t == null || !spaceId.equals(t.getSpaceId())) throw BizException.notFound("问数回合");
            f.setTurnId(t.getId());
            f.setSessionId(t.getSessionId());
            if (title.isEmpty() && t.getQuestion() != null) title = t.getQuestion().trim();
        }
        if (title.isEmpty()) title = payload.path("question").asText("未命名收藏");
        f.setTitle(cut(title, 250));
        f.setFolder(blankToNull(body.path("folder").asText("")));
        f.setTags(Json.arr(Json.strings(body.get("tags"))));
        f.setPayload(payload);
        favoriteMapper.insert(f);
        return R.ok(f);
    }

    /** 修改标题 / 文件夹 / 标签（可选替换 payload，例如切换了默认图表类型） */
    @PutMapping("/{id}")
    public R<Favorite> update(@PathVariable Long id, @RequestBody JsonNode body) {
        Favorite f = own(id);
        if (body.has("title")) {
            String title = body.path("title").asText("").trim();
            BizException.check(!title.isEmpty(), "标题不能为空");
            f.setTitle(cut(title, 250));
        }
        if (body.has("folder")) f.setFolder(blankToNull(body.path("folder").asText("")));
        if (body.has("tags")) f.setTags(Json.arr(Json.strings(body.get("tags"))));
        if (body.hasNonNull("payload")) {
            BizException.check(body.get("payload").isObject(), "payload 格式错误");
            BizException.check(Json.write(body.get("payload")).length() <= 4_000_000, "收藏内容过大");
            f.setPayload(body.get("payload"));
        }
        favoriteMapper.updateById(f);
        return R.ok(f);
    }

    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id) {
        favoriteMapper.deleteById(own(id).getId());
        return R.ok();
    }

    /**
     * 用保存的 SQL 重新取数（仍然经过 Harness），更新快照。图表 / 表格 / 关键数字由执行器用问数链路的同一套逻辑重建。
     * body 可选：{shiftDays: 时间范围整体平移的天数} 或 {endDate: "YYYY-MM-DD"}（把时间范围的结束日期对齐到这一天，天数不变）
     */
    @PostMapping("/{id}/refresh")
    public R<Favorite> refresh(@PathVariable Long id, @RequestBody(required = false) JsonNode body) {
        String spaceId = UserContext.spaceId();
        Favorite f = own(id);
        BizException.check(f.getPayload() != null && f.getPayload().isObject(), "收藏内容已损坏，无法刷新");
        ObjectNode payload = f.getPayload().deepCopy();
        JsonNode steps = payload.path("run_steps").isArray() && payload.path("run_steps").size() > 0
                ? payload.path("run_steps") : payload.path("sql_steps");
        BizException.check(steps.isArray() && steps.size() > 0, "该收藏没有保存 SQL，无法重新取数");

        int shift = 0;
        if (body != null && body.hasNonNull("endDate")) {
            LocalDate target = parseDate(body.get("endDate").asText(""));
            LocalDate end = parseDate(payload.path("time_range").path("end").asText(""));
            BizException.check(target != null, "endDate 必须是 YYYY-MM-DD");
            BizException.check(end != null, "这条收藏没有记录时间范围，不能调整结束日期");
            shift = (int) ChronoUnit.DAYS.between(end, target);
        } else if (body != null && body.hasNonNull("shiftDays")) {
            shift = body.get("shiftDays").asInt(0);
        }
        BizException.check(Math.abs(shift) <= 3660, "平移的天数太大");

        // 每一步用到的数据源（键为空 = 默认数据源）
        ObjectNode servers = Json.obj();
        for (JsonNode step : steps) {
            String key = step.path("server").asText("");
            if (servers.has(key)) continue;
            ToolPlugin p = resolveServer(spaceId, key);
            if (p != null) servers.set(key, mcpService.executorSpec(p));
        }
        if (!servers.has("")) {
            ToolPlugin def = resolveServer(spaceId, payload.path("server_key").asText(""));
            if (def != null) servers.set("", mcpService.executorSpec(def));
        }
        BizException.check(servers.size() > 0, "没有可用的数据源，无法重新取数");

        ObjectNode req = Json.obj();
        req.set("payload", payload);
        req.put("item_type", f.getItemType());
        req.put("title", f.getTitle());
        req.set("servers", servers);
        req.set("harness", harnessService.payload(spaceId, UserContext.userId(), UserContext.roleCode(), UserContext.perms()));
        req.set("user", userNode(spaceId));
        req.put("shift_days", shift);
        req.put("today", LocalDate.now(ZoneId.of(props.getTimezone())).toString());
        JsonNode resp = executor.post("/snapshot/refresh", req, 300);
        if (!resp.path("ok").asBoolean(false) || !resp.path("payload").isObject()) {
            String err = resp.path("error").asText("");
            throw new BizException("重新取数失败：" + (err.isBlank() ? "未知错误" : err));
        }
        ObjectNode fresh = (ObjectNode) resp.get("payload");
        BizException.check(Json.write(fresh).length() <= 4_000_000, "重新取数后的内容过大");
        fresh.put("refreshed_at", LocalDateTime.now().format(TS));
        // 标题里写着日期的（「……（2026-11-24 ~ 2026-11-30）」），时间平移后执行器会一起改掉
        String title = resp.path("title").asText("").trim();
        if (!title.isEmpty()) f.setTitle(cut(title, 250));
        f.setPayload(fresh);
        favoriteMapper.updateById(f);
        return R.ok(f);
    }

    // ------------------------------------------------------------------ 辅助

    private Favorite own(Long id) {
        Favorite f = id == null ? null : favoriteMapper.selectById(id);
        if (f == null || !f.getSpaceId().equals(UserContext.spaceId()) || !Objects.equals(f.getUserId(), UserContext.userId())) {
            throw BizException.notFound("收藏");
        }
        return f;
    }

    /** 按 mcpServers 键名找数据源，找不到或已停用则用默认数据源 */
    private ToolPlugin resolveServer(String spaceId, String key) {
        ToolPlugin p = null;
        if (key != null && !key.isBlank()) {
            p = pluginMapper.selectOne(new LambdaQueryWrapper<ToolPlugin>()
                    .eq(ToolPlugin::getSpaceId, spaceId).eq(ToolPlugin::getPluginKey, key).last("limit 1"));
        }
        if (p == null || !Boolean.TRUE.equals(p.getEnabled())) p = mcpService.defaultServer(spaceId);
        return p;
    }

    private static LocalDate parseDate(String v) {
        try {
            return v == null || v.length() < 10 ? null : LocalDate.parse(v.substring(0, 10));
        } catch (Exception e) {
            return null;
        }
    }

    /** 执行器做行级过滤模板替换时用到的当前用户信息 */
    private ObjectNode userNode(String spaceId) {
        ObjectNode u = Json.obj();
        u.put("id", UserContext.userId());
        u.put("username", UserContext.username());
        UserContext.Ctx c = UserContext.get();
        u.put("display_name", c == null ? "" : c.getDisplayName());
        u.put("role", UserContext.roleCode());
        u.set("attrs", spaceService.memberAttrs(spaceId, UserContext.userId()));
        return u;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
