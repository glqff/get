package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.ChatTurn;
import com.get.entity.EvalEntities.EvalAnnotation;
import com.get.entity.EvalEntities.EvalCase;
import com.get.entity.EvalEntities.EvalResult;
import com.get.entity.OpsEntities.MemoryDoc;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.EvalAnnotationMapper;
import com.get.mapper.Mappers.EvalCaseMapper;
import com.get.mapper.Mappers.EvalResultMapper;
import com.get.service.MemoryService.DocInput;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 人工打标的保存、沉淀到记忆库、加入评测集。人工打标页（/api/annotations）和问答页上的打标（/api/turns/{id}/annotation）共用。
 * <p>
 * 除了整体评价、问题标签、意见、修正内容，还可以在回复内容上划词标注（marks）：选中回答或分析建议里的一段文字，
 * 标成「正确 / 有误 / 数字不对 / 口径不对 / 无依据 / 表述不清 / 批注」，可附说明和「应为」。
 * 每条片段标注记下选中的原文和前后文，页面按原文重新定位高亮。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AnnotationService {
    public static final Set<String> LABELS = Set.of("good", "acceptable", "bad");
    public static final Map<String, String> LABEL_CN = Map.of("good", "好", "acceptable", "可接受", "bad", "差");
    public static final List<String> BI_INTENTS = List.of("metric", "detail", "analysis");
    /** 片段标注的类型；good 表示确认这句话没问题，其余都是指出问题或批注 */
    public static final Map<String, String> MARK_KINDS = new LinkedHashMap<>();
    /** 片段标注的位置：answer=回答，insight=分析建议 */
    public static final Map<String, String> MARK_TARGETS = new LinkedHashMap<>();
    private static final int MAX_MARKS = 100;
    private static final DateTimeFormatter AT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    static {
        MARK_KINDS.put("good", "正确");
        MARK_KINDS.put("wrong", "有误");
        MARK_KINDS.put("number", "数字不对");
        MARK_KINDS.put("caliber", "口径不对");
        MARK_KINDS.put("baseless", "无依据");
        MARK_KINDS.put("unclear", "表述不清");
        MARK_KINDS.put("note", "批注");
        MARK_TARGETS.put("answer", "回答");
        MARK_TARGETS.put("insight", "分析建议");
    }

    private final EvalAnnotationMapper annMapper;
    private final EvalResultMapper resultMapper;
    private final EvalCaseMapper caseMapper;
    private final ChatTurnMapper turnMapper;
    private final MemoryService memoryService;
    private final McpService mcpService;
    private final SpaceService spaceService;

    // ------------------------------------------------------------------ 人工打标页

    public EvalAnnotation own(Long id) {
        EvalAnnotation a = id == null ? null : annMapper.selectById(id);
        if (a == null || !UserContext.spaceId().equals(a.getSpaceId())) throw BizException.notFound("标注");
        return a;
    }

    /** 新建（id == null）或修改一条标注。body 里没出现的字段保持原值 */
    public EvalAnnotation save(Long id, JsonNode b) {
        return save(id, b, false);
    }

    /**
     * @param dropIfEmpty 什么都没填时：false 报错；true 不新建、已有的删掉，返回 null（问答页上删掉最后一处片段标注时用）
     */
    private EvalAnnotation save(Long id, JsonNode b, boolean dropIfEmpty) {
        BizException.check(b != null && b.isObject(), "请求体格式错误");
        String spaceId = UserContext.spaceId();
        Long userId = UserContext.userId();
        boolean create = id == null;
        EvalAnnotation a;
        if (create) {
            a = new EvalAnnotation();
            a.setSpaceId(spaceId);
            Long evalResultId = b.hasNonNull("evalResultId") && b.get("evalResultId").asLong(0) > 0 ? b.get("evalResultId").asLong() : null;
            Long turnId = b.hasNonNull("turnId") && b.get("turnId").asLong(0) > 0 ? b.get("turnId").asLong() : null;
            if (evalResultId != null) {
                EvalResult er = resultMapper.selectById(evalResultId);
                if (er == null || !spaceId.equals(er.getSpaceId())) throw BizException.notFound("评测结果");
                if (turnId == null) turnId = er.getTurnId();
            }
            BizException.check(turnId != null, "缺少被标注的问数回合");
            a.setEvalResultId(evalResultId);
            a.setTurnId(turnId);
            a.setMode(evalResultId != null ? "eval" : "turn");
        } else {
            a = own(id);
        }
        ChatTurn turn = turnMapper.selectOne(new LambdaQueryWrapper<ChatTurn>()
                .select(ChatTurn::getId, ChatTurn::getSpaceId, ChatTurn::getSessionId, ChatTurn::getQuestion, ChatTurn::getRewritten,
                        ChatTurn::getIntent, ChatTurn::getSqlText, ChatTurn::getAnswer)
                .eq(ChatTurn::getId, a.getTurnId()));
        if (turn == null || !spaceId.equals(turn.getSpaceId())) throw BizException.notFound("问数回合");
        a.setSessionId(turn.getSessionId());

        if (b.has("score")) a.setScore(b.get("score").isNull() ? null : Math.max(0, Math.min(100, b.get("score").asInt(0))));
        if (b.has("label")) {
            String label = b.path("label").asText("");
            BizException.check(label.isBlank() || LABELS.contains(label), "label 只能是 good / acceptable / bad");
            a.setLabel(label.isBlank() ? null : label);
        }
        if (b.has("tags")) a.setTags(Json.arr(Json.strings(b.get("tags"))));
        if (a.getTags() == null) a.setTags(Json.arr());
        if (b.has("agreeWithModel")) a.setAgreeWithModel(b.get("agreeWithModel").isNull() ? null : b.get("agreeWithModel").asBoolean());
        if (b.has("comment")) a.setComment(blankToNull(b.path("comment").asText("")));
        if (b.has("correctedReply")) a.setCorrectedReply(blankToNull(b.path("correctedReply").asText("")));
        if (b.has("correctedSql")) a.setCorrectedSql(blankToNull(b.path("correctedSql").asText("")));
        if (b.has("marks")) a.setMarks(normalizeMarks(b.get("marks"), a.getMarks()));
        if (a.getMarks() == null) a.setMarks(Json.arr());
        boolean empty = a.getScore() == null && a.getLabel() == null && a.getComment() == null
                && a.getCorrectedReply() == null && a.getCorrectedSql() == null && a.getMarks().isEmpty()
                && a.getTags().isEmpty();
        if (empty) {
            BizException.check(dropIfEmpty, "请至少填写评分、标签、意见、修正内容或片段标注中的一项");
            if (!create) annMapper.deleteById(a.getId());
            return null;
        }
        a.setAnnotatorId(userId);

        if (create) {
            annMapper.insert(a);
        } else {
            // 用 wrapper 显式写 null，允许清空评分 / 标签 / 修正内容
            annMapper.update(null, new LambdaUpdateWrapper<EvalAnnotation>().eq(EvalAnnotation::getId, a.getId())
                    .set(EvalAnnotation::getSessionId, a.getSessionId())
                    .set(EvalAnnotation::getScore, a.getScore())
                    .set(EvalAnnotation::getLabel, a.getLabel())
                    .set(EvalAnnotation::getTags, Json.write(a.getTags()))
                    .set(EvalAnnotation::getAgreeWithModel, a.getAgreeWithModel())
                    .set(EvalAnnotation::getComment, a.getComment())
                    .set(EvalAnnotation::getCorrectedReply, a.getCorrectedReply())
                    .set(EvalAnnotation::getCorrectedSql, a.getCorrectedSql())
                    .set(EvalAnnotation::getMarks, Json.write(a.getMarks()))
                    .set(EvalAnnotation::getAnnotatorId, userId)
                    .set(EvalAnnotation::getUpdatedAt, LocalDateTime.now()));
        }

        if (b.path("toMemory").asBoolean(false) && canMemorize(a)) {
            Long docId = toMemory(spaceId, a, turn);
            if (docId != null && !docId.equals(a.getMemoryDocId())) {
                a.setMemoryDocId(docId);
                annMapper.update(null, new LambdaUpdateWrapper<EvalAnnotation>().eq(EvalAnnotation::getId, a.getId())
                        .set(EvalAnnotation::getMemoryDocId, docId));
            }
        }
        if (b.path("toCase").asBoolean(false) && a.getCorrectedSql() != null) toCase(spaceId, a, turn);
        EvalAnnotation saved = annMapper.selectById(a.getId());
        return saved == null ? a : saved;
    }

    /** 有修正、意见，或在回复上指出了问题，才值得沉淀到记忆库 */
    private static boolean canMemorize(EvalAnnotation a) {
        return a.getCorrectedSql() != null || a.getCorrectedReply() != null || a.getComment() != null || !markLines(a.getMarks(), true).isEmpty();
    }

    // ------------------------------------------------------------------ 问答页上的打标

    /** 一个会话里各回合的打标：{canAnnotate, items:{turnId:{mine, others}}}（只列有打标的回合） */
    public ObjectNode forSession(String sessionId) {
        List<Long> turnIds = turnMapper.selectList(new LambdaQueryWrapper<ChatTurn>().select(ChatTurn::getId)
                .eq(ChatTurn::getSessionId, sessionId)).stream().map(ChatTurn::getId).toList();
        ObjectNode out = Json.obj();
        out.put("canAnnotate", UserContext.has(Perm.EVAL_ANNOTATE));
        out.set("items", group(turnIds));
        return out;
    }

    /** 一个回合的打标：{canAnnotate, mine, others} */
    public ObjectNode forTurn(ChatTurn t) {
        ObjectNode items = group(List.of(t.getId()));
        ObjectNode one = items.has(String.valueOf(t.getId())) ? (ObjectNode) items.get(String.valueOf(t.getId())) : empty();
        one.put("canAnnotate", UserContext.has(Perm.EVAL_ANNOTATE));
        return one;
    }

    /** 保存当前用户对这个回合的打标（每人每个回合一条，没有就新建）。全部清空时删除这条，返回 null */
    public EvalAnnotation saveForTurn(ChatTurn t, JsonNode b) {
        BizException.check("success".equals(t.getStatus()), "只有执行成功的回合可以打标");
        BizException.check(b != null && b.isObject(), "请求体格式错误");
        EvalAnnotation mine = mine(t.getId());
        if (mine != null) return save(mine.getId(), b, true);
        ObjectNode body = ((ObjectNode) b).deepCopy();
        body.remove("evalResultId");
        body.put("turnId", t.getId());
        return save(null, body, true);
    }

    /** 清除当前用户对这个回合的打标（已沉淀的记忆、已加入的评测用例不受影响） */
    public void deleteForTurn(ChatTurn t) {
        annMapper.delete(new LambdaQueryWrapper<EvalAnnotation>().eq(EvalAnnotation::getSpaceId, UserContext.spaceId())
                .eq(EvalAnnotation::getTurnId, t.getId()).eq(EvalAnnotation::getMode, "turn")
                .eq(EvalAnnotation::getAnnotatorId, UserContext.userId()));
    }

    private EvalAnnotation mine(Long turnId) {
        return annMapper.selectOne(new LambdaQueryWrapper<EvalAnnotation>().eq(EvalAnnotation::getSpaceId, UserContext.spaceId())
                .eq(EvalAnnotation::getTurnId, turnId).eq(EvalAnnotation::getMode, "turn")
                .eq(EvalAnnotation::getAnnotatorId, UserContext.userId())
                .orderByDesc(EvalAnnotation::getId).last("limit 1"));
    }

    /** turnId → {mine, others}；mine 是当前用户在问答页（mode=turn）的那条，其余都算 others（需要「查看评测与人工审核」权限） */
    private ObjectNode group(List<Long> turnIds) {
        ObjectNode items = Json.obj();
        if (turnIds.isEmpty()) return items;
        Long me = UserContext.userId();
        boolean viewOthers = UserContext.has(Perm.EVAL_VIEW);
        LambdaQueryWrapper<EvalAnnotation> w = new LambdaQueryWrapper<EvalAnnotation>()
                .eq(EvalAnnotation::getSpaceId, UserContext.spaceId()).in(EvalAnnotation::getTurnId, turnIds);
        if (!viewOthers) w.eq(EvalAnnotation::getAnnotatorId, me).eq(EvalAnnotation::getMode, "turn");
        List<EvalAnnotation> list = annMapper.selectList(w.orderByDesc(EvalAnnotation::getId).last("limit 2000"));
        Map<Long, ObjectNode> users = new HashMap<>();
        for (EvalAnnotation a : list) {
            String key = String.valueOf(a.getTurnId());
            ObjectNode one = items.has(key) ? (ObjectNode) items.get(key) : empty();
            items.set(key, one);
            boolean isMine = me.equals(a.getAnnotatorId()) && "turn".equals(a.getMode()) && one.get("mine").isNull();
            ObjectNode o = (ObjectNode) Json.tree(a);
            if (isMine) {
                one.set("mine", o);
                continue;
            }
            ObjectNode u = users.computeIfAbsent(a.getAnnotatorId(), uid -> {
                ObjectNode full = spaceService.userBrief(uid);
                ObjectNode brief = Json.obj().put("id", uid);
                brief.put("displayName", full == null ? "已删除的用户" : full.path("displayName").asText(full.path("username").asText("")));
                return brief;
            });
            o.set("annotator", u);
            ((ArrayNode) one.get("others")).add(o);
        }
        return items;
    }

    private static ObjectNode empty() {
        ObjectNode one = Json.obj();
        one.putNull("mine");
        one.set("others", Json.arr());
        return one;
    }

    // ------------------------------------------------------------------ 片段标注

    /** 校验并规整片段标注；保留已有条目的标注时间 */
    private static ArrayNode normalizeMarks(JsonNode in, JsonNode old) {
        BizException.check(in == null || in.isNull() || in.isArray(), "marks 必须是数组");
        ArrayNode out = Json.arr();
        if (in == null || in.isNull()) return out;
        BizException.check(in.size() <= MAX_MARKS, "片段标注最多 " + MAX_MARKS + " 处");
        Map<String, String> oldAt = new HashMap<>();
        if (old != null && old.isArray()) for (JsonNode m : old) oldAt.put(m.path("id").asText(""), m.path("at").asText(""));
        Set<String> seen = new HashSet<>();
        for (JsonNode m : in) {
            if (m == null || !m.isObject()) continue;
            String quote = m.path("quote").asText("");
            BizException.check(!quote.isBlank(), "片段标注缺少选中的文字");
            BizException.check(quote.length() <= 1000, "选中的文字太长了，一处最多 1000 个字");
            String kind = m.path("kind").asText("note");
            BizException.check(MARK_KINDS.containsKey(kind), "片段标注的类型不对：" + kind);
            String target = m.path("target").asText("answer");
            BizException.check(MARK_TARGETS.containsKey(target), "片段标注的位置不对：" + target);
            String id = m.path("id").asText("");
            if (!id.matches("[A-Za-z0-9_-]{1,40}") || seen.contains(id)) id = newMarkId(seen);
            seen.add(id);
            int start = Math.max(0, m.path("start").asInt(0));
            int end = Math.max(start, m.path("end").asInt(start + quote.length()));
            ObjectNode o = Json.obj();
            o.put("id", id);
            o.put("target", target);
            o.put("kind", kind);
            o.put("quote", quote);
            o.put("prefix", tail(m.path("prefix").asText(""), 64));
            o.put("suffix", cut(m.path("suffix").asText(""), 64));
            o.put("start", start);
            o.put("end", end);
            String comment = blankToNull(cut(m.path("comment").asText(""), 1000));
            if (comment != null) o.put("comment", comment);
            String correction = blankToNull(cut(m.path("correction").asText(""), 1000));
            if (correction != null) o.put("correction", correction);
            String at = oldAt.get(id);
            o.put("at", at != null && !at.isBlank() ? at : LocalDateTime.now().format(AT));
            out.add(o);
        }
        return out;
    }

    private static String newMarkId(Set<String> seen) {
        String id;
        do {
            id = "m" + Long.toString(ThreadLocalRandom.current().nextLong(1L << 40, 1L << 45), 36);
        } while (seen.contains(id));
        return id;
    }

    /** 片段标注的文字说明：「原文」（回答）数字不对——说明；应为：xxx */
    public static List<String> markLines(JsonNode marks, boolean problemsOnly) {
        List<String> out = new ArrayList<>();
        if (marks == null || !marks.isArray()) return out;
        for (JsonNode m : marks) {
            String kind = m.path("kind").asText("note");
            if (problemsOnly && "good".equals(kind)) continue;
            String quote = m.path("quote").asText("").replaceAll("\\s+", " ").trim();
            StringBuilder sb = new StringBuilder();
            sb.append("「").append(cut(quote, 200)).append(quote.length() > 200 ? "…" : "").append("」");
            sb.append("（").append(MARK_TARGETS.getOrDefault(m.path("target").asText("answer"), "回答")).append("）");
            sb.append(MARK_KINDS.getOrDefault(kind, kind));
            String comment = m.path("comment").asText("");
            if (!comment.isBlank()) sb.append("——").append(comment.trim());
            String correction = m.path("correction").asText("");
            if (!correction.isBlank()) sb.append("；应为：").append(correction.trim());
            out.add(sb.toString());
        }
        return out;
    }

    // ------------------------------------------------------------------ 沉淀到记忆库 / 加入评测集

    /** 把人工修正沉淀到默认用户记忆库（category=correction）；已有对应条目则更新 */
    private Long toMemory(String spaceId, EvalAnnotation a, ChatTurn turn) {
        String question = question(turn);
        String title = "纠错：" + cut(question.replaceAll("\\s+", " "), 40);
        StringBuilder sb = new StringBuilder();
        sb.append("## 问题\n").append(question).append("\n\n");
        if (notBlank(turn.getSqlText())) sb.append("## 原 SQL（有问题）\n```sql\n").append(cut(turn.getSqlText(), 6000)).append("\n```\n\n");
        if (a.getCorrectedSql() != null) sb.append("## 修正后的 SQL\n```sql\n").append(a.getCorrectedSql()).append("\n```\n\n");
        if (a.getCorrectedReply() != null) sb.append("## 修正后的回复\n").append(a.getCorrectedReply()).append("\n\n");
        List<String> problems = markLines(a.getMarks(), true);
        if (!problems.isEmpty()) {
            sb.append("## 回复里被指出的问题\n");
            for (String l : problems) sb.append("- ").append(l).append("\n");
            sb.append("\n");
        }
        if (a.getComment() != null) sb.append("## 人工意见\n").append(a.getComment()).append("\n\n");
        if (a.getLabel() != null || a.getScore() != null) {
            sb.append("> 人工标注：").append(a.getLabel() == null ? "" : LABEL_CN.getOrDefault(a.getLabel(), a.getLabel()))
                    .append(a.getScore() == null ? "" : "（" + a.getScore() + " 分）").append("\n");
        }
        String content = sb.toString().trim();
        List<String> tags = Json.strings(a.getTags());
        String operator = UserContext.username();
        String ref = "annotation:" + a.getId();
        try {
            if (a.getMemoryDocId() != null) {
                try {
                    MemoryDoc d = memoryService.doc(spaceId, a.getMemoryDocId());
                    memoryService.updateDoc(d, new DocInput(title, null, content, "correction", tags, null, null, null, "active", null, null),
                            "update", "人工打标更新", operator, ref);
                    return d.getId();
                } catch (BizException notFound) {
                    // 原条目已被删除，重新创建
                }
            }
            MemoryDoc d = memoryService.createDoc(memoryService.defaultStore(spaceId, MemoryService.KIND_USER),
                    new DocInput(title, null, content, "correction", tags, "annotation", null, null, null, null, null), operator, ref);
            return d.getId();
        } catch (Exception e) {
            log.warn("annotation {} to memory failed: {}", a.getId(), e.getMessage());
            throw new BizException("标注已保存，但沉淀到用户记忆库失败：" + e.getMessage());
        }
    }

    /** 把人工修正的 SQL 加入评测集（source=annotation），供 benchmark 评测与 RSI 使用 */
    private void toCase(String spaceId, EvalAnnotation a, ChatTurn turn) {
        String ref = String.valueOf(a.getId());
        EvalCase c = caseMapper.selectOne(new LambdaQueryWrapper<EvalCase>()
                .eq(EvalCase::getSpaceId, spaceId).eq(EvalCase::getSource, "annotation").eq(EvalCase::getSourceRef, ref).last("limit 1"));
        boolean create = c == null;
        if (create) {
            c = new EvalCase();
            c.setSpaceId(spaceId);
            c.setSource("annotation");
            c.setSourceRef(ref);
            c.setEnabled(true);
            c.setCreatedBy(UserContext.userId());
            ToolPlugin p = mcpService.defaultServer(spaceId);
            c.setPluginId(p == null ? null : p.getId());
        }
        c.setQuestion(question(turn));
        c.setExpectedIntent(turn.getIntent() != null && BI_INTENTS.contains(turn.getIntent()) ? turn.getIntent() : null);
        c.setExpectedSql(a.getCorrectedSql());
        String notes = a.getCorrectedReply() != null ? a.getCorrectedReply() : a.getComment();
        List<String> problems = markLines(a.getMarks(), true);
        if (!problems.isEmpty()) {
            notes = (notes == null ? "" : notes + "\n\n") + "原回复里被指出的问题：\n- " + String.join("\n- ", problems);
        }
        c.setExpectedNotes(notes);
        c.setTags(a.getTags() == null ? Json.arr() : a.getTags());
        if (create) caseMapper.insert(c);
        else caseMapper.updateById(c);
    }

    /** 评测集与记忆里用“补全上下文后的问题”，没有则用原问题 */
    private static String question(ChatTurn t) {
        String q = notBlank(t.getRewritten()) ? t.getRewritten() : t.getQuestion();
        return q == null ? "" : q.trim();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static String tail(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(s.length() - max);
    }
}
