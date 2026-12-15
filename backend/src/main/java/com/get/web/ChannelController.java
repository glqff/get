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
import com.get.entity.ChatSession;
import com.get.entity.ChatTurn;
import com.get.entity.OpsEntities.MessageChannel;
import com.get.mapper.Mappers.ChatSessionMapper;
import com.get.mapper.Mappers.MessageChannelMapper;
import com.get.service.ChannelService;
import com.get.service.ExecutorClient;
import com.get.service.RunService;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * 消息通道：配置（飞书 / 企业微信 / 钉钉 / Webhook，可插拔）、凭据校验、主动推送、入站监听，
 * 以及两个入站入口：执行器回调（/api/internal/...）与免登录 Webhook（/api/webhooks/...）。
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class ChannelController {
    private static final Pattern TYPE = Pattern.compile("^[a-z][a-z0-9_-]{1,15}$");
    private static final Duration ASK_TIMEOUT = Duration.ofMinutes(8);

    private final ChannelService channelService;
    private final MessageChannelMapper channelMapper;
    private final ChatSessionMapper sessionMapper;
    private final RunService runService;
    private final ExecutorClient executor;
    private final com.get.config.AppProperties props;

    /** Webhook 入站的异步应答线程池（先回执，查完再通过通道推送结果） */
    private final ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "channel-inbound");
        t.setDaemon(true);
        return t;
    });

    @PreDestroy
    void shutdown() {
        pool.shutdownNow();
    }

    // ------------------------------------------------------------------ 配置

    /** 通道适配器描述（可插拔，前端表单按它渲染） */
    @GetMapping("/api/channels/types")
    @RequirePerm(Perm.CHANNEL_VIEW)
    public R<JsonNode> types() {
        return R.ok(executor.call("GET", "/channels/types", null, 15));
    }

    @GetMapping("/api/channels")
    @RequirePerm(Perm.CHANNEL_VIEW)
    public R<List<ObjectNode>> list() {
        boolean canEdit = UserContext.has(Perm.CHANNEL_EDIT);
        List<ObjectNode> out = new ArrayList<>();
        for (MessageChannel c : channelService.list(UserContext.spaceId())) out.add(channelService.view(c, canEdit));
        return R.ok(out);
    }

    /** 下拉选项（推送时选择通道） */
    @GetMapping("/api/channels/options")
    public R<List<ObjectNode>> options() {
        List<ObjectNode> out = new ArrayList<>();
        for (MessageChannel c : channelService.list(UserContext.spaceId())) {
            ObjectNode o = Json.obj();
            o.put("id", c.getId());
            o.put("name", c.getName());
            o.put("type", c.getType());
            o.put("status", c.getStatus());
            o.put("isDefault", Boolean.TRUE.equals(c.getIsDefault()));
            o.put("defaultChatId", c.getSettings() == null ? "" : c.getSettings().path("defaultChatId").asText(""));
            out.add(o);
        }
        return R.ok(out);
    }

    @PostMapping("/api/channels")
    @RequirePerm(Perm.CHANNEL_EDIT)
    public R<ObjectNode> create(@RequestBody JsonNode b) {
        String spaceId = UserContext.spaceId();
        String type = text(b, "type");
        BizException.check(type != null && TYPE.matcher(type).matches(), "通道类型不合法（如 feishu / wecom / dingtalk / webhook）");
        String name = text(b, "name");
        BizException.check(name != null && !name.isEmpty() && name.length() <= 128, "通道名称不能为空且最长 128 个字符");
        MessageChannel c = new MessageChannel();
        c.setId(Json.uuid());
        c.setSpaceId(spaceId);
        c.setType(type);
        c.setName(name);
        c.setAppId(nz(text(b, "appId")));
        channelService.setAppSecret(c, text(b, "appSecret"));
        channelService.applySettings(c, b.get("settings"));
        c.setWebhookToken(channelService.newWebhookToken());
        c.setStatus("active");
        c.setCreatedBy(UserContext.userId());
        // 空间里的第一个通道自动成为默认通道
        boolean makeDefault = b.path("isDefault").asBoolean(false) || channelService.list(spaceId).isEmpty();
        c.setIsDefault(false);
        channelMapper.insert(c);
        if (makeDefault) channelService.markDefault(c);
        return R.ok(channelService.view(channelMapper.selectById(c.getId()), true));
    }

    @PutMapping("/api/channels/{id}")
    @RequirePerm(Perm.CHANNEL_EDIT)
    public R<ObjectNode> update(@PathVariable String id, @RequestBody JsonNode b) {
        MessageChannel c = channelService.get(UserContext.spaceId(), id);
        String name = text(b, "name");
        if (name != null && !name.isEmpty()) {
            BizException.check(name.length() <= 128, "通道名称最长 128 个字符");
            c.setName(name);
        }
        if (b.has("appId")) c.setAppId(nz(text(b, "appId")));
        // 密钥：留空 = 不修改
        channelService.setAppSecret(c, text(b, "appSecret"));
        if (b.has("settings")) channelService.applySettings(c, b.get("settings"));
        String status = text(b, "status");
        if (status != null && !status.isEmpty()) {
            BizException.check(status.equals("active") || status.equals("disabled"), "状态只能是 active / disabled");
            c.setStatus(status);
            if ("active".equals(status)) c.setStatusMessage(null);
        }
        channelMapper.updateById(c);
        if (b.path("isDefault").asBoolean(false)) channelService.markDefault(c);
        if ("disabled".equals(c.getStatus())) {
            try {
                channelService.stopInbound(c.getId());
            } catch (Exception ignored) {
            }
        }
        return R.ok(channelService.view(channelMapper.selectById(c.getId()), true));
    }

    @DeleteMapping("/api/channels/{id}")
    @RequirePerm(Perm.CHANNEL_EDIT)
    public R<Void> delete(@PathVariable String id) {
        MessageChannel c = channelService.get(UserContext.spaceId(), id);
        try {
            channelService.stopInbound(c.getId());
        } catch (Exception ignored) {
        }
        channelMapper.deleteById(c.getId());
        return R.ok();
    }

    // ------------------------------------------------------------------ 校验 / 发送 / 入站监听

    /** 只校验凭据（如飞书取机器人信息），不发送任何消息 */
    @PostMapping("/api/channels/{id}/test")
    @RequirePerm(Perm.CHANNEL_EDIT)
    public R<ObjectNode> test(@PathVariable String id) {
        MessageChannel c = channelService.get(UserContext.spaceId(), id);
        ObjectNode out = Json.obj();
        boolean ok;
        String error = null;
        String botName = null;
        try {
            JsonNode r = executor.post("/channels/test", Json.obj().set("channel", channelService.executorChannel(c)), 30);
            ok = r.path("ok").asBoolean(false);
            if (r.path("chat").isObject()) out.set("chat", r.get("chat"));
            if (ok) botName = r.path("bot_name").asText("");
            else error = r.path("error").asText("凭据校验失败");
        } catch (BizException e) {
            ok = false;
            error = e.getMessage();
        }
        if (ok) {
            if (botName != null && !botName.isEmpty()) c.setBotName(botName.length() > 128 ? botName.substring(0, 128) : botName);
            if ("error".equals(c.getStatus())) c.setStatus("active");
            c.setStatusMessage(null);
        } else {
            if (!"disabled".equals(c.getStatus())) c.setStatus("error");
            c.setStatusMessage(error != null && error.length() > 500 ? error.substring(0, 500) : error);
        }
        channelMapper.updateById(c);
        out.put("ok", ok);
        out.put("botName", c.getBotName());
        out.put("error", error);
        out.put("status", c.getStatus());
        return R.ok(out);
    }

    /** 主动发送一条消息（用户显式操作） */
    @PostMapping("/api/channels/{id}/send")
    @RequirePerm(Perm.CHANNEL_EDIT)
    public R<ObjectNode> send(@PathVariable String id, @RequestBody JsonNode b) {
        MessageChannel c = channelService.get(UserContext.spaceId(), id);
        String msg = b.hasNonNull("text") ? b.get("text").asText() : "";
        BizException.check(!msg.isBlank(), "消息内容不能为空");
        BizException.check(msg.length() <= 20000, "消息内容过长");
        return R.ok(channelService.send(c, text(b, "chatId"), text(b, "title"), msg, text(b, "link")));
    }

    /** 开启入站监听（如飞书长连接）：之后在群里 @机器人 即可问数 */
    @PostMapping("/api/channels/{id}/start")
    @RequirePerm(Perm.CHANNEL_EDIT)
    public R<JsonNode> start(@PathVariable String id) {
        MessageChannel c = channelService.get(UserContext.spaceId(), id);
        BizException.check(!"disabled".equals(c.getStatus()), "通道已停用，请先启用");
        JsonNode r = channelService.startInbound(c);
        setInbound(c, true);
        return R.ok(r);
    }

    @PostMapping("/api/channels/{id}/stop")
    @RequirePerm(Perm.CHANNEL_EDIT)
    public R<JsonNode> stop(@PathVariable String id) {
        MessageChannel c = channelService.get(UserContext.spaceId(), id);
        setInbound(c, false);
        return R.ok(channelService.stopInbound(c.getId()));
    }

    /** 当前空间各通道入站监听的运行状态：{channels: {id: {state, error}}} */
    @GetMapping("/api/channels/status")
    @RequirePerm(Perm.CHANNEL_VIEW)
    public R<ObjectNode> status() {
        ObjectNode channels = Json.obj();
        ObjectNode out = Json.obj();
        try {
            JsonNode all = channelService.inboundStatus();
            for (MessageChannel c : channelService.list(UserContext.spaceId())) {
                if (all.has(c.getId())) channels.set(c.getId(), all.get(c.getId()));
            }
        } catch (BizException e) {
            out.put("error", e.getMessage());
        }
        out.set("channels", channels);
        return R.ok(out);
    }

    private void setInbound(MessageChannel c, boolean inbound) {
        ObjectNode patch = Json.obj().put("inbound", inbound);
        channelService.applySettings(c, patch);
        channelMapper.updateById(c);
    }

    // ------------------------------------------------------------------ 入站：执行器回调

    /**
     * 执行器收到通道消息（如飞书群里 @机器人）后回调：执行一轮问数并返回回复内容，由执行器发回通道。
     * 入参 {chat_id, chat_type, message_id, thread_id, text, sender_id, sender_name}
     */
    @PostMapping("/api/internal/channels/{id}/message")
    public R<ObjectNode> inbound(@PathVariable String id, @RequestBody JsonNode b) {
        MessageChannel c = channelMapper.selectById(id);
        if (c == null) throw BizException.notFound("消息通道");
        String chatId = b.path("chat_id").asText("");
        String threadId = b.path("thread_id").asText("");
        String ref = (chatId.isEmpty() ? "default" : chatId) + (threadId.isEmpty() ? "" : ":" + threadId);
        return R.ok(handle(c, ref, b.path("text").asText(""), b.path("sender_name").asText(""), b.path("sender_id").asText("")));
    }

    // ------------------------------------------------------------------ 入站：免登录 Webhook

    /**
     * 通用 / 钉钉 Outgoing 入站。URL 中的 token 即凭证（创建通道时随机生成）。
     * body：{text: "问题", user?: "张三"} 或钉钉格式 {text: {content: "问题"}, senderNick, conversationId}。
     * 通道配置了机器人 Webhook 地址时默认异步应答（立即回执，结果稍后推送到群里）；加 ?sync=1 强制同步等待。
     * 该路径不经过登录拦截器，没有 UserContext，所有查询显式使用通道所属空间。
     */
    @PostMapping("/api/webhooks/{channelId}/{token}")
    public ObjectNode webhook(@PathVariable String channelId, @PathVariable String token,
                              @RequestParam(required = false) String sync,
                              @RequestBody(required = false) JsonNode b) {
        MessageChannel c = channelMapper.selectById(channelId);
        String expected = c == null ? null : c.getWebhookToken();
        if (c == null || expected == null || expected.isEmpty()
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            throw new BizException(404, "Webhook 不存在");
        }
        BizException.check(!"disabled".equals(c.getStatus()), "该消息通道已停用");
        String msg = inboundText(b).trim();
        BizException.check(!msg.isEmpty(), "消息内容为空");
        String sender = b == null ? "" : b.path("user").asText(b.path("senderNick").asText(""));
        String conv = b == null ? "" : b.path("conversationId").asText(b.path("chat_id").asText(b.path("chatId").asText("")));
        String ref = !conv.isEmpty() ? conv : (!sender.isEmpty() ? "user:" + sender : "default");

        JsonNode settings = c.getSettings();
        boolean hasOutbound = settings != null && !settings.path("webhookUrlEnc").asText("").isEmpty();
        boolean async = !"1".equals(sync) && hasOutbound && settings.path("asyncReply").asBoolean(true);
        if (async) {
            String question = msg;
            pool.submit(() -> {
                ObjectNode r = handle(c, ref, question, sender, sender);
                try {
                    channelService.send(c, null, "GET 问数 · " + limit(question, 30), r.path("reply").asText(""), null);
                } catch (Exception e) {
                    log.warn("push async reply to channel {} failed: {}", c.getId(), e.getMessage());
                }
            });
            return reply("收到，正在查询「" + limit(msg, 40) + "」，结果稍后发到这里。", Json.obj().put("async", true));
        }
        ObjectNode r = handle(c, ref, msg, sender, sender);
        return reply(r.path("reply").asText(""), r);
    }

    private static ObjectNode reply(String content, ObjectNode extra) {
        ObjectNode out = Json.obj();
        out.put("msgtype", "text");
        out.set("text", Json.obj().put("content", content));
        if (extra != null) {
            extra.fields().forEachRemaining(f -> {
                if (!out.has(f.getKey())) out.set(f.getKey(), f.getValue());
            });
        }
        return out;
    }

    private static String inboundText(JsonNode b) {
        if (b == null) return "";
        JsonNode t = b.get("text");
        if (t != null && t.isTextual()) return t.asText();
        if (t != null && t.isObject()) return t.path("content").asText("");
        if (b.path("content").isTextual()) return b.get("content").asText();
        if (b.path("question").isTextual()) return b.get("question").asText();
        return "";
    }

    // ------------------------------------------------------------------ 入站：执行一轮问数

    /**
     * 同一通道 + 同一会话来源（群 / 话题 / 用户）复用最近的会话，保证多轮上下文连续。
     * 返回 {reply, sessionId, status, footer}；任何失败都转成可读的回复文本，不向通道抛异常。
     */
    private ObjectNode handle(MessageChannel c, String sourceRef, String text, String senderName, String senderId) {
        ObjectNode out = Json.obj();
        String spaceId = c.getSpaceId();
        String ref = limit(sourceRef, 250);
        String reply;
        String status = "failed";
        String footer = "GET";
        try {
            BizException.check(text != null && !text.isBlank(), "消息内容为空");
            BizException.check(!"disabled".equals(c.getStatus()), "该消息通道已停用");
            String question = limit(text.trim(), 4000);
            ChatSession s = sessionMapper.selectOne(new LambdaQueryWrapper<ChatSession>()
                    .eq(ChatSession::getSpaceId, spaceId).eq(ChatSession::getSource, c.getType())
                    .eq(ChatSession::getSourceRef, ref)
                    .orderByDesc(ChatSession::getCreatedAt).last("limit 1"));
            if (s == null) {
                String who = senderName == null || senderName.isBlank() ? "" : senderName.trim() + " · ";
                String title = limit(c.getName() + "：" + who + question.replaceAll("\\s+", " "), 120);
                s = runService.createSession(spaceId, null, title, c.getType(), ref);
            }
            out.put("sessionId", s.getId());
            // 群里几个人同时 @机器人 会落在同一个会话上：排队等前一个问完，而不是直接报「会话正在执行中」
            ChatTurn turn = null;
            for (int attempt = 0; attempt < 4 && turn == null; attempt++) {
                long deadline = System.currentTimeMillis() + 180_000;
                while (runService.isRunning(s.getId()) && System.currentTimeMillis() < deadline) Thread.sleep(1500);
                try {
                    turn = runService.askAndWait(s, question, null, c.getType(), null, askerOptions(c, senderId, senderName, ref), ASK_TIMEOUT);
                } catch (BizException busy) {
                    if (!String.valueOf(busy.getMessage()).contains("正在执行中") || attempt == 3) throw busy;
                }
            }
            if (turn == null) {
                reply = "执行失败：没有返回结果";
            } else {
                status = turn.getStatus() == null ? "failed" : turn.getStatus();
                footer = "GET · " + intentLabel(turn.getIntent());
                if ("success".equals(status)) {
                    String answer = turn.getAnswer();
                    StringBuilder sb = new StringBuilder(answer == null || answer.isBlank()
                            ? "已完成查询，但没有生成文字结论，请到 GET 里查看图表与明细。" : answer.trim());
                    JsonNode result = turn.getResult() == null ? Json.obj() : turn.getResult();
                    List<String> kpis = new ArrayList<>();
                    for (JsonNode k : result.path("kpis")) {
                        kpis.add(k.path("label").asText() + " " + k.path("value").asText() + k.path("unit").asText("")
                                + (k.hasNonNull("sub") ? "（" + k.get("sub").asText() + "）" : ""));
                    }
                    if (!kpis.isEmpty()) sb.append("\n\n**关键数字**：").append(String.join("；", kpis));
                    JsonNode table = result.path("table");
                    if (table.isObject() && table.path("total").asLong() > 0) {
                        sb.append("\n\n明细共 ").append(table.path("total").asLong()).append(" 行，这里只给结论；完整表格和 CSV 在 GET 平台查看。");
                    }
                    String insight = result.path("insight").path("text").asText("");
                    if (!insight.isBlank()) sb.append("\n\n**分析建议**\n").append(limit(insight.trim(), 1500));
                    int n = 0;
                    StringBuilder guess = new StringBuilder();
                    for (JsonNode g : result.path("guess")) {
                        if (!g.asText("").isBlank() && n < 3) guess.append("\n").append(++n).append(". ").append(g.asText().trim());
                    }
                    if (n > 0) sb.append("\n\n**还可以问**（@我 后直接发）").append(guess);
                    reply = sb.toString();
                    // 回链只在配置了别人能访问到的地址时才带，本机地址（localhost）对群成员没有意义
                    String base = props.getPublicUrl() == null ? "" : props.getPublicUrl().trim();
                    if (!base.isEmpty() && !base.contains("localhost") && !base.contains("127.0.0.1")) {
                        out.put("link", base.replaceAll("/+$", "") + "/chat/" + s.getId());
                    }
                } else {
                    reply = "执行失败：" + (turn.getError() == null || turn.getError().isBlank() ? "未知错误" : turn.getError());
                }
            }
        } catch (BizException e) {
            reply = "处理失败：" + e.getMessage();
        } catch (Exception e) {
            log.warn("handle inbound message of channel {} failed", c.getId(), e);
            reply = "处理失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
        out.put("reply", reply);
        out.put("status", status);
        out.put("footer", footer);
        return out;
    }

    private static String intentLabel(String intent) {
        if (intent == null) return "问数";
        return switch (intent) {
            case "metric" -> "指标";
            case "detail" -> "明细";
            case "analysis" -> "分析";
            case "summary" -> "总结";
            case "chat" -> "对话";
            default -> intent;
        };
    }

    // ------------------------------------------------------------------ 辅助

    private static String text(JsonNode b, String field) {
        JsonNode v = b == null ? null : b.get(field);
        return v == null || v.isNull() ? null : v.asText().trim();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    /** 通道里的提问没有登录用户：用「通道类型:发送人」区分提问人（指标自动解析统计提问人数时用） */
    private static ObjectNode askerOptions(MessageChannel c, String senderId, String senderName, String ref) {
        String who = senderId != null && !senderId.isBlank() ? senderId.trim()
                : senderName != null && !senderName.isBlank() ? senderName.trim() : "ref:" + ref;
        return Json.obj().put("asker", limit(c.getType() + ":" + who, 160));
    }

    private static String limit(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
