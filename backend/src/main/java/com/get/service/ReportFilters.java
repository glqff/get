package com.get.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Json;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 报表筛选器（查询控件）：报表顶部的筛选栏，每个筛选器绑定报表里的一部分组件。
 * config.filters = [{id, title, type: date | number | text, bind: [{w: 组件 id, field: 用组件里的哪个字段}], def?: 默认值}]。
 * 默认值：
 *   - date：{mode: recent, days, end: yesterday | today} | {mode: month, offset: 0 本月 / -1 上月…} | {mode: fixed, start, end}；
 *   - number：{op: between | > | >= | < | <= | = | !=, a, b?}（介于可以只填一头）；
 *   - text：{op: in | notin | contains | notcontains, values: [...]}（包含 / 不包含只用第一个值）。
 * 看报表的人可以临时改值，只影响自己，不保存。这里负责保存时规整，以及 AI 总结 / 对外读取时按默认值换成过滤条件和说明。
 * 和前端 report.ts 的 normReportFilters / filterEffect 对应。
 */
public final class ReportFilters {
    private ReportFilters() {}

    public static final int MAX = 20;
    public static final int BIND_MAX = 60;
    public static final Set<String> TYPES = Set.of("date", "number", "text");
    /** 指标图表的「数据时间」：绑定它时用筛选的日期替换组件自己的时间范围 */
    public static final String DATE_DIM = ReportMetricService.DATE_DIM;

    private static final Map<String, String> NUMBER_OPS = new LinkedHashMap<>();
    private static final Map<String, String> TEXT_OPS = new LinkedHashMap<>();
    static {
        NUMBER_OPS.put("between", "介于");
        NUMBER_OPS.put(">=", "大于等于");
        NUMBER_OPS.put(">", "大于");
        NUMBER_OPS.put("<=", "小于等于");
        NUMBER_OPS.put("<", "小于");
        NUMBER_OPS.put("=", "等于");
        NUMBER_OPS.put("!=", "不等于");
        TEXT_OPS.put("in", "属于");
        TEXT_OPS.put("notin", "不属于");
        TEXT_OPS.put("contains", "包含");
        TEXT_OPS.put("notcontains", "不包含");
    }
    private static final Pattern DAY = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern NUM = Pattern.compile("^[-+]?(\\d+\\.?\\d*|\\.\\d+)([eE][-+]?\\d+)?$");
    private static final Pattern ID = Pattern.compile("[^A-Za-z0-9_-]");

    // ================================================================== 保存时规整

    /** 规整 config.filters；widgetIds 不为 null 时去掉指向报表里不存在的组件的绑定 */
    public static ArrayNode sanitize(JsonNode arr, Set<String> widgetIds) {
        ArrayNode out = Json.arr();
        if (arr == null || !arr.isArray()) return out;
        BizException.check(arr.size() <= MAX, "一张报表最多 " + MAX + " 个筛选器");
        Set<String> ids = new HashSet<>();
        for (JsonNode f : arr) {
            String id = ID.matcher(f.path("id").asText("")).replaceAll("");
            String type = f.path("type").asText("");
            if (id.isEmpty() || id.length() > 40 || !TYPES.contains(type) || !ids.add(id)) continue;
            String title = f.path("title").asText("").trim();
            ObjectNode o = Json.obj().put("id", id).put("title", cut(title.isEmpty() ? "筛选器 " + (out.size() + 1) : title, 30)).put("type", type);
            ArrayNode bind = Json.arr();
            Set<String> ws = new HashSet<>();
            for (JsonNode b : f.path("bind")) {
                if (bind.size() >= BIND_MAX) break;
                String w = ID.matcher(b.path("w").asText("")).replaceAll("");
                String field = b.path("field").asText("").trim();
                if (w.isEmpty() || w.length() > 40 || field.isEmpty() || (widgetIds != null && !widgetIds.contains(w)) || !ws.add(w)) continue;
                bind.add(Json.obj().put("w", w).put("field", cut(field, 128)));
            }
            o.set("bind", bind);
            JsonNode def = sanitizeValue(type, f.path("def"));
            if (def != null) o.set("def", def);
            out.add(o);
        }
        return out;
    }

    /** 筛选器的值：不完整、不合法时返回 null（= 不筛选） */
    public static ObjectNode sanitizeValue(String type, JsonNode v) {
        if (v == null || !v.isObject()) return null;
        if ("date".equals(type)) {
            String mode = v.path("mode").asText("");
            if ("recent".equals(mode)) {
                int days = v.path("days").asInt(0);
                if (days < 1 || days > 366) return null;
                return Json.obj().put("mode", "recent").put("days", days).put("end", "today".equals(v.path("end").asText()) ? "today" : "yesterday");
            }
            if ("month".equals(mode)) {
                int off = v.path("offset").asInt(1);
                if (off > 0 || off < -24) return null;
                return Json.obj().put("mode", "month").put("offset", off);
            }
            if ("fixed".equals(mode)) {
                String a = v.path("start").asText(""), b = v.path("end").asText("");
                if (!DAY.matcher(a).matches() || !DAY.matcher(b).matches() || a.compareTo(b) > 0) return null;
                try {
                    LocalDate.parse(a);
                    LocalDate.parse(b);
                } catch (Exception e) {
                    return null;
                }
                return Json.obj().put("mode", "fixed").put("start", a).put("end", b);
            }
            return null;
        }
        if ("number".equals(type)) {
            String op = v.path("op").asText("");
            if (!NUMBER_OPS.containsKey(op)) return null;
            String a = numText(v.path("a").asText("")), b = "between".equals(op) ? numText(v.path("b").asText("")) : "";
            if (a.isEmpty() && b.isEmpty()) return null;
            ObjectNode o = Json.obj().put("op", op);
            if (!a.isEmpty()) o.put("a", a);
            if (!b.isEmpty()) o.put("b", b);
            return o;
        }
        String op = v.path("op").asText("");
        if (!TEXT_OPS.containsKey(op)) return null;
        boolean multi = "in".equals(op) || "notin".equals(op);
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode x : v.path("values")) {
            String s = cut(x.asText("").trim(), 200);
            if (!s.isEmpty()) seen.add(s);
            if (seen.size() >= (multi ? 200 : 1)) break;
        }
        if (seen.isEmpty()) return null;
        ObjectNode o = Json.obj().put("op", op);
        o.set("values", Json.arr(new ArrayList<>(seen)));
        return o;
    }

    private static String numText(String s) {
        String t = s == null ? "" : s.trim().replace(",", "");
        return !t.isEmpty() && t.length() <= 40 && NUM.matcher(t).matches() ? t : "";
    }

    // ================================================================== 按默认值生效（AI 总结、对外读取）

    /** 绑定了某个组件、设了默认值的筛选器 */
    public record Bound(String title, String type, String field, JsonNode def) {
        /** 指标图表的数据时间：替换时间范围而不是加条件 */
        public boolean isRange() {
            return "date".equals(type) && DATE_DIM.equals(field);
        }
        /** 给人看的一句话：报表筛选器「渠道」默认：渠道 属于 电话、邮件 */
        public String describe(LocalDate today) {
            return "报表筛选器「" + title + "」默认：" + (isRange() ? "数据时间" : field) + " " + valueText(type, def, today);
        }
    }

    public static List<Bound> bound(JsonNode item, JsonNode config) {
        List<Bound> out = new ArrayList<>();
        if (config == null || !config.path("filters").isArray()) return out;
        String wid = item.path("id").asText("");
        if (wid.isEmpty()) return out;
        for (JsonNode f : config.get("filters")) {
            String type = f.path("type").asText("");
            JsonNode def = sanitizeValue(type, f.path("def"));
            if (def == null) continue;
            for (JsonNode b : f.path("bind")) {
                if (!wid.equals(b.path("w").asText(""))) continue;
                String field = b.path("field").asText("");
                if (!field.isEmpty()) out.add(new Bound(f.path("title").asText("筛选器"), type, field, def));
                break;
            }
        }
        return out;
    }

    /** 日期筛选的值换成起止日期 */
    public static LocalDate[] dateRange(JsonNode def, LocalDate today) {
        String mode = def.path("mode").asText("");
        if ("fixed".equals(mode)) return new LocalDate[]{LocalDate.parse(def.path("start").asText()), LocalDate.parse(def.path("end").asText())};
        if ("month".equals(mode)) {
            int off = def.path("offset").asInt(0);
            LocalDate first = today.withDayOfMonth(1).plusMonths(off);
            return new LocalDate[]{first, off == 0 ? today : first.plusMonths(1).minusDays(1)};
        }
        int days = Math.max(1, Math.min(366, def.path("days").asInt(7)));
        LocalDate end = "today".equals(def.path("end").asText()) ? today : today.minusDays(1);
        return new LocalDate[]{end.minusDays(days - 1), end};
    }

    /** 指标图表绑定了数据时间：换成取数用的时间范围 {mode: recent, days, end} 或 {mode: fixed, start, end} */
    public static ObjectNode metricRange(JsonNode def, LocalDate today) {
        if ("recent".equals(def.path("mode").asText())) return def.deepCopy();
        LocalDate[] r = dateRange(def, today);
        return Json.obj().put("mode", "fixed").put("start", r[0].toString()).put("end", r[1].toString());
    }

    /** 值写成一句话，接在字段名后面：在 最近 7 天（截至昨天）/ 介于 100 ~ 500 / 属于 电话、邮件 */
    public static String valueText(String type, JsonNode def, LocalDate today) {
        if ("date".equals(type)) {
            String mode = def.path("mode").asText("");
            if ("recent".equals(mode)) {
                int days = def.path("days").asInt(7);
                boolean t = "today".equals(def.path("end").asText());
                return days == 1 ? (t ? "是今天" : "是昨天") : "在最近 " + days + " 天（截至" + (t ? "今天" : "昨天") + "）";
            }
            LocalDate[] r = dateRange(def, today);
            String span = r[0].equals(r[1]) ? r[0].toString() : r[0] + " ~ " + r[1];
            if ("month".equals(mode)) {
                int off = def.path("offset").asInt(0);
                return "在" + (off == 0 ? "本月" : off == -1 ? "上月" : r[0].toString().substring(0, 7)) + "（" + span + "）";
            }
            return (r[0].equals(r[1]) ? "是 " : "在 ") + span;
        }
        if ("number".equals(type)) {
            String op = def.path("op").asText("");
            String a = def.path("a").asText(""), b = def.path("b").asText("");
            if ("between".equals(op)) return !a.isEmpty() && !b.isEmpty() ? "介于 " + a + " ~ " + b : !a.isEmpty() ? "大于等于 " + a : "小于等于 " + b;
            return NUMBER_OPS.getOrDefault(op, op) + " " + a;
        }
        String op = def.path("op").asText("");
        List<String> vals = Json.strings(def.path("values"));
        if ("contains".equals(op) || "notcontains".equals(op)) return TEXT_OPS.get(op) + "「" + (vals.isEmpty() ? "" : vals.get(0)) + "」";
        String head = String.join("、", vals.subList(0, Math.min(vals.size(), 20))) + (vals.size() > 20 ? " 等 " + vals.size() + " 个值" : "");
        return TEXT_OPS.getOrDefault(op, op) + " " + head;
    }

    /** 默认值换成过滤条件 {field, op, value, values?}（between / daterange 的 value 是「a~b」），和前端 filterEffect 一致 */
    public static ObjectNode cond(Bound b, LocalDate today) {
        ObjectNode c = Json.obj().put("field", b.field());
        JsonNode def = b.def();
        switch (b.type()) {
            case "date" -> {
                LocalDate[] r = dateRange(def, today);
                c.put("op", "daterange").put("value", r[0] + "~" + r[1]);
            }
            case "number" -> {
                String op = def.path("op").asText("");
                if ("between".equals(op)) c.put("op", "between").put("value", def.path("a").asText("") + "~" + def.path("b").asText(""));
                else c.put("op", op).put("value", def.path("a").asText(""));
            }
            default -> {
                String op = def.path("op").asText("");
                List<String> vals = Json.strings(def.path("values"));
                c.put("op", op).put("value", "in".equals(op) || "notin".equals(op) ? String.join("、", vals) : vals.isEmpty() ? "" : vals.get(0));
                if ("in".equals(op) || "notin".equals(op)) c.set("values", Json.arr(vals));
            }
        }
        return c;
    }

    /** 指标值满不满足一条数值条件（AI 总结里在取数结果上过滤用）；文字类条件不在指标值上判断，一律算满足 */
    public static boolean testValue(JsonNode cell, JsonNode c) {
        String op = c.path("op").asText("");
        Double n = num(cell == null || cell.isNull() ? "" : cell.asText(""));
        String v = c.path("value").asText("");
        if ("null".equals(op)) return n == null;
        if ("notnull".equals(op)) return n != null;
        if ("between".equals(op)) {
            int i = v.indexOf('~');
            Double a = num(i < 0 ? v : v.substring(0, i)), b = i < 0 ? null : num(v.substring(i + 1));
            return n != null && (a == null || n >= a) && (b == null || n <= b);
        }
        Double w = num(v);
        if (w == null || !NUMBER_OPS.containsKey(op)) return true;
        if (n == null) return "!=".equals(op);
        return switch (op) {
            case ">" -> n > w;
            case ">=" -> n >= w;
            case "<" -> n < w;
            case "<=" -> n <= w;
            case "=" -> n.doubleValue() == w.doubleValue();
            case "!=" -> n.doubleValue() != w.doubleValue();
            default -> true;
        };
    }

    private static Double num(String s) {
        String t = s == null ? "" : s.trim().replace(",", "");
        if (t.isEmpty() || !NUM.matcher(t).matches()) return null;
        try {
            return Double.parseDouble(t);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String cut(String s, int max) {
        return s == null ? "" : s.length() <= max ? s : s.substring(0, max);
    }
}
