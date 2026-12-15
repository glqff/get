package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.BiEntities.Favorite;
import com.get.entity.BiEntities.Report;
import com.get.entity.ChatSession;
import com.get.entity.ChatTurn;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.FavoriteMapper;
import com.get.mapper.Mappers.ReportMapper;
import com.get.web.ReportController;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 把一次会话整理成一张报表（草稿）。不调用模型、也不重新查数，只用回合里已经查出来的结果：
 * 选中的每个问数回合，图表 / 明细表先存成收藏（放进「对话报表」文件夹，payload 和在对话里点「收藏」时完全一样），
 * 再按固定规则排版：[总结报告] → 每个问题一个章节：关键数字 → 图表 → 明细表 → 回答与分析建议。
 */
@Service
@RequiredArgsConstructor
public class ChatReportService {
    public static final String FOLDER = "对话报表";
    public static final int MAX_TURNS = 30;
    /** 和报表本身的上限一致（ReportController.sanitizeLayout） */
    public static final int MAX_WIDGETS = 60;

    private final ChatTurnMapper turnMapper;
    private final FavoriteMapper favoriteMapper;
    private final ReportMapper reportMapper;
    private final ReportController reportController;

    public record Options(String title, List<Long> turnIds, boolean withTables, boolean withInsights, boolean withSummary) {}

    /** 能放进报表的回合：问数成功、不是闲聊 / 总结，并且有图表或明细表 */
    public static boolean eligible(ChatTurn t) {
        if (t == null || !"success".equals(t.getStatus())) return false;
        String intent = t.getIntent() == null ? "" : t.getIntent();
        if ("chat".equals(intent) || "summary".equals(intent)) return false;
        JsonNode r = t.getResult();
        if (r == null || !r.isObject()) return false;
        return r.path("charts").isArray() && r.path("charts").size() > 0 || hasTable(r);
    }

    private static boolean hasTable(JsonNode r) {
        JsonNode t = r.path("table");
        return t.isObject() && t.path("columns").isArray() && t.path("columns").size() > 0;
    }

    /** 返回 {reportId, turns, favorites, widgets, omitted}；omitted = 因为组件数超过上限没放进来的问题数 */
    @Transactional(rollbackFor = Exception.class)
    public ObjectNode build(ChatSession s, Options o) {
        String title = o.title() == null ? "" : o.title().trim();
        BizException.check(!title.isEmpty(), "报表标题不能为空");
        BizException.check(title.length() <= 120, "报表标题最长 120 个字");

        List<ChatTurn> all = turnMapper.selectList(new LambdaQueryWrapper<ChatTurn>()
                .eq(ChatTurn::getSessionId, s.getId()).orderByAsc(ChatTurn::getSeq));
        Set<Long> pick = o.turnIds() == null ? null : new HashSet<>(o.turnIds());
        List<ChatTurn> turns = all.stream().filter(ChatReportService::eligible)
                .filter(t -> pick == null || pick.contains(t.getId())).toList();
        BizException.check(!turns.isEmpty(), "没有可以放进报表的问数结果");
        BizException.check(turns.size() <= MAX_TURNS, "一张报表最多放 " + MAX_TURNS + " 个问题，请少选几个");

        String spaceId = UserContext.spaceId();
        Long userId = UserContext.userId();
        ArrayNode layout = Json.arr();
        int favorites = 0;

        // 总结报告放在开头（会话里最近一次成功的「总结对话」）
        if (o.withSummary()) {
            String summary = null;
            for (int i = all.size() - 1; i >= 0 && summary == null; i--) {
                ChatTurn t = all.get(i);
                if ("summary".equals(t.getIntent()) && "success".equals(t.getStatus())) {
                    String a = t.getAnswer();
                    if ((a == null || a.isBlank()) && t.getResult() != null) a = t.getResult().path("answer").asText("");
                    if (a != null && !a.isBlank()) summary = a.trim();
                }
            }
            if (summary != null) {
                layout.add(section("总结报告", "这次会话的文字总结，由「总结对话」生成"));
                layout.add(text(summary));
            }
        }

        int omitted = 0;
        int placed = 0;
        for (ChatTurn t : turns) {
            JsonNode r = t.getResult();
            List<JsonNode> charts = new ArrayList<>();
            r.path("charts").forEach(charts::add);
            boolean table = o.withTables() && hasTable(r);
            String answer = t.getAnswer() == null ? "" : t.getAnswer().trim();
            String insight = r.path("insight").path("text").asText("").trim();
            boolean words = o.withInsights() && (!answer.isEmpty() || !insight.isEmpty());
            boolean kpi = r.path("kpis").isArray() && r.path("kpis").size() > 0 && (!charts.isEmpty() || table);
            int need = 1 + (kpi ? 1 : 0) + charts.size() + (table ? 1 : 0) + (words ? 1 : 0);
            if (charts.isEmpty() && !table) continue; // 只有明细表、又没带明细表：这一问没有可放的数据
            if (layout.size() + need > MAX_WIDGETS) {
                omitted++;
                continue;
            }

            String q = t.getRewritten() != null && !t.getRewritten().isBlank() ? t.getRewritten().trim() : t.getQuestion();
            layout.add(section(cut(q, 80), rangeText(r)));
            List<Long> chartFavs = new ArrayList<>();
            for (JsonNode c : charts) {
                ObjectNode p = base(t, r, "chart");
                p.set("chart", c);
                p.put("chart_type", c.path("type").asText("line"));
                p.set("sql_steps", chartSteps(r, c));
                chartFavs.add(saveFavorite(spaceId, userId, s, t, "chart", c.path("title").asText(""), p));
                favorites++;
            }
            Long tableFav = null;
            if (table) {
                JsonNode tb = r.get("table");
                ObjectNode td = Json.obj();
                for (String k : List.of("title", "columns", "rows", "total", "shown")) if (tb.has(k)) td.set(k, tb.get(k));
                if (tb.hasNonNull("csv") && truthy(tb.get("csv"))) td.set("csv", tb.get("csv"));
                ObjectNode p = base(t, r, "table");
                p.set("table", td);
                p.set("sql_steps", tableSteps(r));
                tableFav = saveFavorite(spaceId, userId, s, t, "table", tb.path("title").asText(""), p);
                favorites++;
            }
            if (kpi) {
                ObjectNode k = widget("kpi", 12, 110);
                k.put("favoriteId", chartFavs.isEmpty() ? tableFav : chartFavs.get(0));
                k.put("hideHeader", true);
                layout.add(k);
            }
            for (Long fid : chartFavs) {
                ObjectNode w = widget("favorite", chartFavs.size() == 1 ? 12 : 6, chartFavs.size() == 1 ? 320 : 300);
                w.put("favoriteId", fid);
                layout.add(w);
            }
            if (tableFav != null) {
                ObjectNode w = widget("favorite", 12, 360);
                w.put("favoriteId", tableFav);
                layout.add(w);
            }
            if (words) {
                StringBuilder md = new StringBuilder();
                if (!answer.isEmpty()) md.append(answer);
                if (!insight.isEmpty()) md.append(md.length() > 0 ? "\n\n" : "").append("#### 分析建议\n\n").append(insight);
                layout.add(text(md.toString()));
            }
            placed++;
        }
        BizException.check(placed > 0, omitted > 0 ? "选中的问题组件太多，一张报表最多放 " + MAX_WIDGETS + " 个组件" : "没有可以放进报表的问数结果");

        Report rep = new Report();
        rep.setSpaceId(spaceId);
        rep.setOwnerId(userId);
        rep.setTitle(title);
        String st = s.getTitle() == null || s.getTitle().isBlank() ? "未命名会话" : s.getTitle().trim();
        rep.setDescription(cut("由会话「" + cut(st, 60) + "」生成，共 " + placed + " 个问题。图表和表格是生成时的结果，可以在报表里刷新取数。", 1000));
        rep.setLayout(reportController.sanitizeLayout(layout));
        rep.setStatus("draft");
        reportMapper.insert(rep);

        ObjectNode out = Json.obj();
        out.put("reportId", rep.getId());
        out.put("turns", placed);
        out.put("favorites", favorites);
        out.put("widgets", rep.getLayout().size());
        out.put("omitted", omitted);
        return out;
    }

    // ------------------------------------------------------------------ 收藏（和前端 ResultWorkbench 里 base() / favChart() / favTable() 的结构一致）

    private Long saveFavorite(String spaceId, Long userId, ChatSession s, ChatTurn t, String type, String title, ObjectNode payload) {
        Favorite f = new Favorite();
        f.setSpaceId(spaceId);
        f.setUserId(userId);
        f.setItemType(type);
        String q = t.getQuestion() == null ? "" : t.getQuestion().trim();
        f.setTitle(cut(title == null || title.isBlank() ? (q.isEmpty() ? "未命名收藏" : q) : title.trim(), 250));
        f.setFolder(FOLDER);
        f.setTags(Json.arr());
        f.setSessionId(s.getId());
        f.setTurnId(t.getId());
        f.setPayload(payload);
        favoriteMapper.insert(f);
        return f.getId();
    }

    private static ObjectNode base(ChatTurn t, JsonNode r, String itemType) {
        ObjectNode p = Json.obj();
        p.put("itemType", itemType);
        p.put("question", t.getQuestion());
        copy(r, p, "rewritten", "rewritten");
        copy(r, p, "intent", "turn_intent");
        copy(r, p, "metrics", "metrics");
        copy(r, p, "kpis", "kpis");
        if (truthy(r.get("time_range"))) p.set("time_range", r.get("time_range"));
        copy(r, p, "filters", "filters");
        JsonNode steps = r.path("sql_steps").isArray() ? r.get("sql_steps") : Json.arr();
        if (steps.size() > 0 && steps.get(0).hasNonNull("server")) p.set("server_key", steps.get(0).get("server"));
        p.set("run_steps", steps);
        if (truthy(r.get("combine"))) p.set("combine", r.get("combine"));
        if (truthy(r.get("kpi_meta"))) p.set("kpi_meta", r.get("kpi_meta"));
        return p;
    }

    private static void copy(JsonNode from, ObjectNode to, String key, String as) {
        if (from.hasNonNull(key)) to.set(as, from.get(key));
    }

    /** 和 JS 的真值判断一致：null / false / 0 / 空字符串都算没有 */
    private static boolean truthy(JsonNode n) {
        if (n == null || n.isNull() || n.isMissingNode()) return false;
        if (n.isBoolean()) return n.asBoolean();
        if (n.isNumber()) return n.asDouble() != 0;
        if (n.isTextual()) return !n.asText().isEmpty();
        return true;
    }

    private static ArrayNode steps(JsonNode r) {
        return r.path("sql_steps").isArray() ? (ArrayNode) r.get("sql_steps") : Json.arr();
    }

    /** 合并出来的图表 / 表格没有自己的一条 SQL：用参与合并的那两步 */
    private static ArrayNode combinedSteps(JsonNode r) {
        ArrayNode out = Json.arr();
        JsonNode cb = r.get("combine");
        if (!truthy(cb)) return out;
        String left = cb.path("left").asText(""), right = cb.path("right").asText("");
        for (JsonNode st : steps(r)) {
            String id = st.path("id").asText("");
            if (id.equals(left) || id.equals(right)) out.add(st);
        }
        return out;
    }

    private static ArrayNode chartSteps(JsonNode r, JsonNode c) {
        String src = c.path("source_step").asText("");
        ArrayNode mine = Json.arr();
        for (JsonNode st : steps(r)) if (st.path("id").asText("").equals(src)) mine.add(st);
        if (mine.size() > 0) return mine;
        return "combined".equals(src) ? combinedSteps(r) : Json.arr();
    }

    private static ArrayNode tableSteps(JsonNode r) {
        if (truthy(r.get("combine"))) return combinedSteps(r);
        ArrayNode all = steps(r);
        for (JsonNode st : all) {
            if ("detail".equals(st.path("purpose").asText(""))) {
                ArrayNode one = Json.arr();
                one.add(st);
                return one;
            }
        }
        ArrayNode last = Json.arr();
        if (all.size() > 0) last.add(all.get(all.size() - 1));
        return last;
    }

    // ------------------------------------------------------------------ 报表组件（和前端 api/report.ts 里的默认版式一致）

    private static ObjectNode widget(String type, int span, int height) {
        ObjectNode w = Json.obj();
        w.put("id", "w" + Json.uuid().replace("-", "").substring(0, 12));
        w.put("type", type);
        w.put("span", span);
        w.put("height", height);
        return w;
    }

    private static ObjectNode section(String title, String desc) {
        ObjectNode w = widget("section", 12, 80);
        w.put("title", cut(title, 128));
        if (desc != null && !desc.isBlank()) w.put("desc", cut(desc, 200));
        w.set("options", Json.obj().put("level", 1));
        return w;
    }

    private static ObjectNode text(String md) {
        ObjectNode w = widget("text", 12, 120);
        w.put("hideHeader", true);
        w.set("options", Json.obj().put("text", cut(md, 20000)));
        return w;
    }

    /** 章节的副标题：这一问的时间范围 */
    private static String rangeText(JsonNode r) {
        JsonNode tr = r.path("time_range");
        String a = tr.path("start").asText(""), b = tr.path("end").asText("");
        if (a.isEmpty() || b.isEmpty()) return "";
        String label = tr.path("label").asText("");
        return a + " ~ " + b + (label.isEmpty() ? "" : "（" + label + "）");
    }

    private static String cut(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
    }
}
