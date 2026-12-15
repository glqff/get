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
import com.get.config.AppProperties;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.ChatSession;
import com.get.entity.ChatTurn;
import com.get.entity.EvalEntities.EvalAnnotation;
import com.get.entity.OpsEntities.MessageChannel;
import com.get.entity.PluginEntities.TableMeta;
import com.get.entity.SessionEvent;
import com.get.mapper.Mappers.ChatSessionMapper;
import com.get.mapper.Mappers.ChatTurnMapper;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.mapper.Mappers.SessionEventMapper;
import com.get.mapper.Mappers.TableMetaMapper;
import com.get.service.AnnotationService;
import com.get.service.ChannelService;
import com.get.service.ChatReportService;
import com.get.service.MemoryAgentService;
import com.get.service.RunService;
import com.get.service.SessionHub;
import com.get.service.SpaceService;
import com.get.service.TurnEditService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;

/** 问数会话：会话 CRUD、提问、执行轨迹、SSE、上下文总结、反馈、推送到消息通道 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
@RequirePerm(Perm.CHAT_USE)
public class SessionController {
    private final ChatSessionMapper sessionMapper;
    private final ChatTurnMapper turnMapper;
    private final SessionEventMapper eventMapper;
    private final MetricDefMapper metricMapper;
    private final TableMetaMapper tableMapper;
    private final RunService runService;
    private final MemoryAgentService memoryAgentService;
    private final ChannelService channelService;
    private final SpaceService spaceService;
    private final SessionHub hub;
    private final AppProperties props;
    private final TurnEditService turnEdit;
    private final AnnotationService annotations;
    private final ChatReportService chatReports;

    // ------------------------------------------------------------------ 会话

    @GetMapping("/sessions")
    public R<PageResult<ObjectNode>> list(@RequestParam(defaultValue = "") String q,
                                          @RequestParam(defaultValue = "1") int mine,
                                          @RequestParam(defaultValue = "") String source,
                                          @RequestParam(defaultValue = "1") long page,
                                          @RequestParam(defaultValue = "30") long size) {
        LambdaQueryWrapper<ChatSession> w = new LambdaQueryWrapper<ChatSession>().eq(ChatSession::getSpaceId, UserContext.spaceId());
        if (mine == 1 || !UserContext.has(Perm.CHAT_VIEW_ALL)) w.eq(ChatSession::getCreatorId, UserContext.userId());
        if (!source.isBlank()) w.eq(ChatSession::getSource, source);
        else if (mine == 1) w.in(ChatSession::getSource, "web", "mcp");   // 通过 MCP 服务提的问也算自己的会话，能在页面上接着看
        if (!q.isBlank()) w.like(ChatSession::getTitle, q.trim());
        w.orderByDesc(ChatSession::getLastEventAt);
        Page<ChatSession> p = sessionMapper.selectPage(new Page<>(page, size), w);
        return R.ok(PageResult.of(p, this::view));
    }

    private ObjectNode view(ChatSession s) {
        ObjectNode o = (ObjectNode) Json.tree(s);
        o.remove("summary");
        o.set("creator", spaceService.userBrief(s.getCreatorId()));
        o.put("running", runService.isRunning(s.getId()));
        return o;
    }

    public record CreateReq(String title) {}

    @PostMapping("/sessions")
    public R<ChatSession> create(@RequestBody(required = false) CreateReq req) {
        return R.ok(runService.createSession(UserContext.spaceId(), UserContext.userId(), req == null ? null : req.title(), "web", null));
    }

    @GetMapping("/sessions/{id}")
    public R<ObjectNode> get(@PathVariable String id) {
        return R.ok(view(session(id)));
    }

    @PutMapping("/sessions/{id}")
    public R<ChatSession> rename(@PathVariable String id, @RequestBody CreateReq req) {
        ChatSession s = session(id);
        BizException.check(req.title() != null && !req.title().isBlank(), "标题不能为空");
        s.setTitle(RunService.truncate(req.title().trim(), 120));
        sessionMapper.update(null, new LambdaUpdateWrapper<ChatSession>().eq(ChatSession::getId, id).set(ChatSession::getTitle, s.getTitle()));
        return R.ok(s);
    }

    @DeleteMapping("/sessions/{id}")
    public R<Void> delete(@PathVariable String id) {
        session(id);
        BizException.check(!runService.isRunning(id), "会话正在执行中，请先停止");
        eventMapper.delete(new LambdaQueryWrapper<SessionEvent>().eq(SessionEvent::getSessionId, id));
        turnMapper.delete(new LambdaQueryWrapper<ChatTurn>().eq(ChatTurn::getSessionId, id));
        sessionMapper.deleteById(id);
        return R.ok();
    }

    // ------------------------------------------------------------------ 回合

    @GetMapping("/sessions/{id}/turns")
    public R<List<ChatTurn>> turns(@PathVariable String id) {
        session(id);
        return R.ok(turnMapper.selectList(new LambdaQueryWrapper<ChatTurn>().eq(ChatTurn::getSessionId, id).orderByAsc(ChatTurn::getSeq)));
    }

    /** 单个回合（含结果），评测 / 打标页面也会用到，因此有评测查看权限的人也能看 */
    @GetMapping("/turns/{turnId}")
    @RequirePerm({Perm.CHAT_USE, Perm.EVAL_VIEW})
    public R<ChatTurn> getTurn(@PathVariable Long turnId) {
        ChatTurn t = turnMapper.selectById(turnId);
        if (t == null || !t.getSpaceId().equals(UserContext.spaceId())) throw BizException.notFound("问数回合");
        if (!UserContext.has(Perm.EVAL_VIEW)) session(t.getSessionId());
        return R.ok(t);
    }

    public record MessageReq(String content, JsonNode overrides) {}

    @PostMapping("/sessions/{id}/messages")
    public R<ObjectNode> send(@PathVariable String id, @RequestBody MessageReq req) {
        ChatSession s = session(id);
        ChatTurn t = runService.ask(s, req.content(), req.overrides(), "web", UserContext.userId(), null);
        return R.ok(Json.obj().put("turnId", t.getId()).put("runId", t.getRunId()));
    }

    @PostMapping("/sessions/{id}/stop")
    public R<Void> stop(@PathVariable String id) {
        session(id);
        runService.stop(id);
        return R.ok();
    }

    @GetMapping("/sessions/{id}/events")
    public R<List<SessionEvent>> events(@PathVariable String id, @RequestParam(required = false) Long turnId) {
        session(id);
        LambdaQueryWrapper<SessionEvent> w = new LambdaQueryWrapper<SessionEvent>().eq(SessionEvent::getSessionId, id);
        if (turnId != null) w.eq(SessionEvent::getTurnId, turnId);
        return R.ok(eventMapper.selectList(w.orderByAsc(SessionEvent::getSeq).last("limit 2000")));
    }

    @GetMapping(value = "/sessions/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable String id) {
        session(id);
        return hub.subscribe(id);
    }

    @PostMapping("/sessions/{id}/summary")
    public R<ChatTurn> summary(@PathVariable String id) {
        return R.ok(runService.summarize(session(id), UserContext.userId()));
    }

    public record ReportReq(String title, List<Long> turnIds, Boolean withTables, Boolean withInsights, Boolean withSummary) {}

    /**
     * 把会话整理成一张报表（草稿）：图表、明细表存成收藏（「对话报表」文件夹），按固定规则排版。不调用模型、不重新查数。
     * body: {title, turnIds?（不传 = 全部可用的回合）, withTables?, withInsights?, withSummary?（都默认 true）}
     * 返回 {reportId, turns, favorites, widgets, omitted}
     */
    @PostMapping("/sessions/{id}/report")
    public R<ObjectNode> toReport(@PathVariable String id, @RequestBody ReportReq req) {
        // 收藏和报表都要「收藏与报表」权限
        if (!UserContext.has(Perm.FAVORITE_USE)) throw BizException.forbidden();
        ChatSession s = session(id);
        return R.ok(chatReports.build(s, new ChatReportService.Options(req.title(), req.turnIds(),
                !Boolean.FALSE.equals(req.withTables()), !Boolean.FALSE.equals(req.withInsights()), !Boolean.FALSE.equals(req.withSummary()))));
    }

    public record FeedbackReq(Integer rating, String feedback) {}

    /** 点赞/点踩。差评或带文字反馈时，重新交给记忆 Agent 反思（这是最有价值的纠错信号） */
    @PostMapping("/turns/{turnId}/feedback")
    public R<ChatTurn> feedback(@PathVariable Long turnId, @RequestBody FeedbackReq req) {
        ChatTurn t = turn(turnId);
        Integer rating = req.rating() == null || req.rating() == 0 ? null : (req.rating() > 0 ? 1 : -1);
        String fb = req.feedback() == null || req.feedback().isBlank() ? null : RunService.truncate(req.feedback().trim(), 1000);
        turnMapper.update(null, new LambdaUpdateWrapper<ChatTurn>().eq(ChatTurn::getId, turnId)
                .set(ChatTurn::getRating, rating).set(ChatTurn::getFeedback, fb));
        t.setRating(rating);
        t.setFeedback(fb);
        if ("success".equals(t.getStatus()) && ((rating != null && rating < 0) || fb != null)) memoryAgentService.reflectAsync(turnId);
        return R.ok(t);
    }

    // ------------------------------------------------------------------ 在回复上打标（整体评价 + 划词标注片段）

    /** 会话里各回合的打标：{canAnnotate, items:{turnId:{mine, others}}}，只列有打标的回合 */
    @GetMapping("/sessions/{id}/annotations")
    public R<ObjectNode> sessionAnnotations(@PathVariable String id) {
        session(id);
        return R.ok(annotations.forSession(id));
    }

    /** 一个回合的打标：{canAnnotate, mine, others} */
    @GetMapping("/turns/{turnId}/annotation")
    public R<ObjectNode> annotation(@PathVariable Long turnId) {
        return R.ok(annotations.forTurn(turn(turnId)));
    }

    /**
     * 保存自己对这个回合的打标（每人每个回合一条）。body 字段同人工打标：label / tags / comment / correctedReply / correctedSql /
     * marks / toMemory / toCase，没出现的字段保持原值；全部清空时删除这条，返回 null
     */
    @PutMapping("/turns/{turnId}/annotation")
    @RequirePerm(Perm.EVAL_ANNOTATE)
    public R<EvalAnnotation> annotate(@PathVariable Long turnId, @RequestBody JsonNode body) {
        return R.ok(annotations.saveForTurn(turn(turnId), body));
    }

    /** 清除自己对这个回合的打标 */
    @DeleteMapping("/turns/{turnId}/annotation")
    @RequirePerm(Perm.EVAL_ANNOTATE)
    public R<Void> unannotate(@PathVariable Long turnId) {
        annotations.deleteForTurn(turn(turnId));
        return R.ok();
    }

    // ------------------------------------------------------------------ 二次编辑（在 AI 给出的图表 / 表格上改查询条件后重新查询）

    public record EditReq(String stepId, String chartId, JsonNode spec) {}

    /** 拆出这一步的查询条件（分组 / 计算 / 过滤 / 计算字段筛选 / 排序 / TopN / 时间范围）和可选的字段 */
    @GetMapping("/turns/{turnId}/edit")
    public R<ObjectNode> editSpec(@PathVariable Long turnId, @RequestParam String stepId) {
        return R.ok(turnEdit.spec(turn(turnId), stepId));
    }

    /** 按改过的条件重新查询（不经过大模型，同样过数据过滤 Harness），结果写回这个回合 */
    @PostMapping("/turns/{turnId}/edit")
    public R<ChatTurn> edit(@PathVariable Long turnId, @RequestBody EditReq req) {
        return R.ok(turnEdit.run(turn(turnId), req.stepId(), req.chartId(), req.spec(), UserContext.userId()));
    }

    /** 恢复 AI 原来的结果 */
    @DeleteMapping("/turns/{turnId}/edit")
    public R<ChatTurn> editReset(@PathVariable Long turnId, @RequestParam String stepId) {
        return R.ok(turnEdit.reset(turn(turnId), stepId));
    }

    /** 过滤条件取值的候选（出现次数最多的前 50 个） */
    @GetMapping("/turns/{turnId}/edit/values")
    public R<JsonNode> editValues(@PathVariable Long turnId, @RequestParam String stepId, @RequestParam String field,
                                  @RequestParam(required = false) String keyword) {
        return R.ok(turnEdit.values(turn(turnId), stepId, field, keyword));
    }

    public record PushReq(String channelId, String chatId) {}

    /** 把一个回合的结论推送到消息通道（默认通道：飞书） */
    @PostMapping("/turns/{turnId}/push")
    @RequirePerm(Perm.CHANNEL_EDIT)
    public R<ObjectNode> push(@PathVariable Long turnId, @RequestBody(required = false) PushReq req) {
        ChatTurn t = turn(turnId);
        BizException.check("success".equals(t.getStatus()), "只有执行成功的回合可以推送");
        String spaceId = UserContext.spaceId();
        MessageChannel ch = req != null && req.channelId() != null && !req.channelId().isBlank()
                ? channelService.get(spaceId, req.channelId()) : channelService.defaultChannel(spaceId);
        BizException.check(ch != null, "还没有可用的消息通道，请先在「消息通道」中配置");
        JsonNode r = t.getResult() == null ? Json.obj() : t.getResult();
        StringBuilder md = new StringBuilder();
        md.append("**问题**：").append(t.getQuestion()).append("\n\n");
        if (t.getAnswer() != null) md.append(t.getAnswer()).append("\n\n");
        JsonNode tr = r.path("time_range");
        if (tr.hasNonNull("start")) md.append("**时间范围**：").append(tr.path("start").asText()).append(" ~ ").append(tr.path("end").asText()).append("\n");
        List<String> kpis = new ArrayList<>();
        for (JsonNode k : r.path("kpis")) {
            kpis.add(k.path("label").asText() + " " + k.path("value").asText() + k.path("unit").asText("")
                    + (k.hasNonNull("sub") ? "（" + k.get("sub").asText() + "）" : ""));
        }
        if (!kpis.isEmpty()) md.append("**关键数字**：").append(String.join("；", kpis)).append("\n");
        String insight = r.path("insight").path("text").asText("");
        if (!insight.isBlank()) md.append("\n**分析建议**\n").append(RunService.truncate(insight, 1800)).append("\n");
        JsonNode table = r.path("table");
        if (table.isObject() && table.path("total").asLong() > 0) md.append("\n明细共 ").append(table.path("total").asLong()).append(" 行，可在 GET 中查看或下载 CSV。\n");
        String link = props.getPublicUrl() + "/chat/" + t.getSessionId();
        ObjectNode resp = channelService.send(ch, req == null ? null : req.chatId(), "GET 问数 · " + RunService.truncate(t.getQuestion(), 40), md.toString(), link);
        return R.ok(resp);
    }

    /** 空状态的示例问题：优先用已登记的指标，其次用数据表注释 */
    @GetMapping("/chat/suggestions")
    public R<ArrayNode> suggestions() {
        String spaceId = UserContext.spaceId();
        ArrayNode a = Json.arr();
        List<MetricDef> metrics = metricMapper.selectList(new LambdaQueryWrapper<MetricDef>().eq(MetricDef::getSpaceId, spaceId)
                .eq(MetricDef::getStatus, "active").orderByDesc(MetricDef::getUseCount).orderByDesc(MetricDef::getId).last("limit 3"));
        String[] tpl = {"最近7天%s是多少？", "最近30天%s的趋势和分布怎么样？", "分析一下最近两周%s的变化原因"};
        for (int i = 0; i < metrics.size(); i++) a.add(String.format(tpl[i % tpl.length], metrics.get(i).getName()));
        // 再用数据表的主题补足：优先行数多的事实表（维表、标签表不适合问「每天多少」）
        List<TableMeta> tables = tableMapper.selectList(new LambdaQueryWrapper<TableMeta>().eq(TableMeta::getSpaceId, spaceId)
                .eq(TableMeta::getEnabled, true).isNotNull(TableMeta::getTableComment)
                .select(TableMeta::getId, TableMeta::getTableName, TableMeta::getTableComment, TableMeta::getTimeColumn, TableMeta::getRowCount)
                .orderByDesc(TableMeta::getRowCount).last("limit 30"));
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (TableMeta t : tables) {
            if (a.size() >= 6) break;
            String name = t.getTableName() == null ? "" : t.getTableName().toLowerCase();
            if (name.startsWith("dim_") || name.startsWith("ads_") || t.getTimeColumn() == null || t.getTimeColumn().isBlank()) continue;
            String topic = topicOf(t.getTableComment());
            if (topic.isBlank() || !seen.add(topic)) continue;
            a.add(a.size() % 2 == 0 ? "最近7天每天有多少" + topic + "？" : "列出最近3天的" + topic + "明细");
        }
        return R.ok(a);
    }

    /** 从表注释里取业务主题：「dwm-客服域-工单域-明细宽表-增量表」→ 工单；「dwm-优惠券域-明细表-增量表」→ 优惠券 */
    static String topicOf(String comment) {
        if (comment == null || comment.isBlank()) return "";
        String[] parts = comment.trim().split("[-—_｜|/]+");
        String generic = "^(全流程)?(明细宽表|明细表|宽表|全量表|增量表|快照表|表)$";
        String topic = "";
        for (int i = parts.length - 1; i >= 0; i--) {
            String seg = parts[i].trim();
            if (seg.isEmpty() || seg.matches(generic) || seg.matches("(?i)^(ods|dwd|dwm|dws|dim|ads|dm|tmp)$")) continue;
            topic = seg;
            break;
        }
        topic = topic.replaceAll("(明细宽表|明细表|全量表|增量表|宽表|信息表|表)$", "").replaceAll("(全流程|域|系统)$", "");
        return topic.length() > 16 ? "" : topic;
    }

    // ------------------------------------------------------------------ 访问控制

    private ChatSession session(String id) {
        ChatSession s = sessionMapper.selectById(id);
        if (s == null || !s.getSpaceId().equals(UserContext.spaceId())) throw BizException.notFound("会话");
        boolean own = s.getCreatorId() != null && s.getCreatorId().equals(UserContext.userId());
        if (!own && !UserContext.has(Perm.CHAT_VIEW_ALL)) throw BizException.forbidden();
        return s;
    }

    private ChatTurn turn(Long turnId) {
        ChatTurn t = turnMapper.selectById(turnId);
        if (t == null || !t.getSpaceId().equals(UserContext.spaceId())) throw BizException.notFound("问数回合");
        session(t.getSessionId());
        return t;
    }
}
