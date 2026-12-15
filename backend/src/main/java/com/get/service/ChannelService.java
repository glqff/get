package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Crypto;
import com.get.common.Json;
import com.get.config.AppProperties;
import com.get.entity.OpsEntities.MessageChannel;
import com.get.mapper.Mappers.MessageChannelMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 消息通道（可插拔）：飞书 / 企业微信 / 钉钉 / 通用 Webhook。
 * 具体的收发由执行器里的通道适配器完成，这里负责配置、密钥加解密与调用。
 * 敏感字段：app_secret → app_secret_enc；settings.webhookUrl / signSecret → settings.webhookUrlEnc / signSecretEnc。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChannelService {
    /** settings 中由后端维护、不接受前端直接写入的键 */
    private static final Set<String> RESERVED = Set.of("webhookUrlEnc", "signSecretEnc", "webhookUrlMasked",
            "hasWebhookUrl", "hasSignSecret");

    private final MessageChannelMapper channelMapper;
    private final Crypto crypto;
    private final ExecutorClient executor;
    private final AppProperties props;
    /** 入站长连接的自动拉起：记录上次尝试时间，失败的通道隔一段时间再试 */
    private final Map<String, Long> lastStartAttempt = new ConcurrentHashMap<>();

    // ------------------------------------------------------------------ 查询

    public MessageChannel get(String spaceId, String id) {
        MessageChannel c = id == null ? null : channelMapper.selectById(id);
        if (c == null || !c.getSpaceId().equals(spaceId)) throw BizException.notFound("消息通道");
        return c;
    }

    public List<MessageChannel> list(String spaceId) {
        return channelMapper.selectList(new LambdaQueryWrapper<MessageChannel>()
                .eq(MessageChannel::getSpaceId, spaceId)
                .orderByDesc(MessageChannel::getIsDefault).orderByAsc(MessageChannel::getCreatedAt));
    }

    /** 默认通道：is_default 优先，其次第一个可用通道；没有则返回 null */
    public MessageChannel defaultChannel(String spaceId) {
        return channelMapper.selectOne(new LambdaQueryWrapper<MessageChannel>()
                .eq(MessageChannel::getSpaceId, spaceId).eq(MessageChannel::getStatus, "active")
                .orderByDesc(MessageChannel::getIsDefault).orderByAsc(MessageChannel::getCreatedAt).last("limit 1"));
    }

    // ------------------------------------------------------------------ 执行器调用

    /** 给执行器的通道参数（含解密后的密钥） */
    public ObjectNode executorChannel(MessageChannel ch) {
        ObjectNode n = Json.obj();
        n.put("channel_id", ch.getId());
        n.put("space_id", ch.getSpaceId());
        n.put("type", ch.getType());
        n.put("name", ch.getName());
        n.put("app_id", ch.getAppId() == null ? "" : ch.getAppId());
        n.put("app_secret", isBlank(ch.getAppSecretEnc()) ? "" : crypto.decrypt(ch.getAppSecretEnc()));
        ObjectNode settings = Json.obj();
        if (ch.getSettings() != null && ch.getSettings().isObject()) {
            ch.getSettings().fields().forEachRemaining(f -> {
                switch (f.getKey()) {
                    case "signSecretEnc" -> settings.put("sign_secret", crypto.decrypt(f.getValue().asText()));
                    case "webhookUrlEnc" -> settings.put("webhook_url", crypto.decrypt(f.getValue().asText()));
                    default -> settings.set(f.getKey(), f.getValue());
                }
            });
        }
        n.set("settings", settings);
        return n;
    }

    /**
     * 发送一条消息。chatId 为空时取通道设置里的 defaultChatId（群机器人 Webhook 类通道不需要 chatId）。
     * 发送失败抛 BizException。
     */
    public ObjectNode send(MessageChannel ch, String chatId, String title, String markdown, String link) {
        BizException.check(ch != null, "没有可用的消息通道，请先在「消息通道」中配置");
        BizException.check(!"disabled".equals(ch.getStatus()), "消息通道已停用: " + ch.getName());
        BizException.check(markdown != null && !markdown.isBlank(), "消息内容不能为空");
        String target = chatId == null || chatId.isBlank()
                ? (ch.getSettings() == null ? "" : ch.getSettings().path("defaultChatId").asText(""))
                : chatId.trim();
        ObjectNode body = Json.obj();
        body.set("channel", executorChannel(ch));
        body.put("chat_id", target);
        body.put("title", title == null ? "" : title);
        body.put("text", markdown);
        body.put("link", link == null ? "" : link);
        JsonNode r = executor.post("/channels/send", body, 60);
        if (r.has("ok") && !r.path("ok").asBoolean()) {
            throw new BizException("消息发送失败：" + r.path("error").asText("未知错误"));
        }
        return r.isObject() ? (ObjectNode) r : Json.obj().put("ok", true);
    }

    /**
     * 推送一张卡片（摘要 + 表格 + 图表），各通道的消息格式由执行器渲染：飞书用卡片的表格 / 图表组件，
     * 企业微信发 markdown_v2 + 图表图片，钉钉发 Markdown（GET 有公网地址时附图表图片，否则用字符迷你走势）。
     */
    public ObjectNode sendCard(MessageChannel ch, String chatId, ObjectNode card) {
        BizException.check(ch != null, "没有可用的消息通道，请先在「消息通道」中配置");
        BizException.check(!"disabled".equals(ch.getStatus()), "消息通道已停用: " + ch.getName());
        ObjectNode c = card.deepCopy();
        if ("dingtalk".equals(ch.getType()) && c.path("chart").path("series").size() > 0) {
            try {
                String url = chartImageUrl(c.get("chart"));
                if (url != null) c.put("image_url", url);
            } catch (Exception e) {
                log.debug("chart image for dingtalk skipped: {}", e.getMessage());
            }
        }
        String target = chatId == null || chatId.isBlank()
                ? (ch.getSettings() == null ? "" : ch.getSettings().path("defaultChatId").asText(""))
                : chatId.trim();
        ObjectNode body = Json.obj();
        body.set("channel", executorChannel(ch));
        body.put("chat_id", target);
        body.set("card", c);
        JsonNode r = executor.post("/channels/send-card", body, 120);
        if (r.has("ok") && !r.path("ok").asBoolean()) {
            throw new BizException("推送失败：" + r.path("error").asText("未知错误"));
        }
        return r.isObject() ? (ObjectNode) r : Json.obj().put("ok", true);
    }

    /** 不发送：返回某类通道实际会发出的消息体（预览），企业微信 / 钉钉附图表图片的 data URL */
    public JsonNode renderCard(String type, ObjectNode card) {
        ObjectNode c = card.deepCopy();
        if ("dingtalk".equals(type) && publicBase() != null) c.put("image_url", publicBase() + "/api/public/charts/（推送时生成）.png");
        return executor.post("/channels/render-card", Json.obj().put("type", type).set("card", c), 90);
    }

    /** GET 的对外地址是公网可访问的地址时返回它（去掉结尾的 /），本机 / 内网地址返回 null：钉钉这类只认图片 URL 的通道拉不到 */
    public String publicBase() {
        String u = props.getPublicUrl() == null ? "" : props.getPublicUrl().trim().replaceAll("/+$", "");
        if (!u.matches("^https?://.+")) return null;
        String host = u.replaceFirst("^https?://", "").replaceFirst("[:/].*$", "").toLowerCase();
        if (host.equals("localhost") || host.endsWith(".local") || host.endsWith(".localhost") || host.equals("0.0.0.0")
                || host.startsWith("127.") || host.startsWith("10.") || host.startsWith("192.168.") || host.matches("^172\\.(1[6-9]|2\\d|3[01])\\..*")
                || !host.contains(".")) return null;
        return u;
    }

    /** 把图表画成 PNG 存到 data/charts，返回公网地址（/api/public/charts/{随机名}.png，30 天后清理）；没有公网地址时返回 null */
    public String chartImageUrl(JsonNode chart) {
        String base = publicBase();
        if (base == null) return null;
        JsonNode r = executor.post("/charts/render", Json.obj().set("chart", chart), 60);
        byte[] png = java.util.Base64.getDecoder().decode(r.path("png_base64").asText(""));
        if (png.length == 0) return null;
        String name = crypto.randomToken(24).replaceAll("[^A-Za-z0-9_-]", "") + ".png";
        try {
            java.nio.file.Path dir = props.dataRoot().resolve("charts");
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Files.write(dir.resolve(name), png);
        } catch (java.io.IOException e) {
            throw new BizException("图表图片保存失败：" + e.getMessage());
        }
        return base + "/api/public/charts/" + name;
    }

    /** 推送用的图表图片保留 30 天 */
    @Scheduled(initialDelay = 300_000, fixedDelay = 6 * 3600_000L)
    public void cleanChartImages() {
        java.nio.file.Path dir = props.dataRoot().resolve("charts");
        if (!java.nio.file.Files.isDirectory(dir)) return;
        long cutoff = System.currentTimeMillis() - 30L * 24 * 3600_000;
        try (var files = java.nio.file.Files.list(dir)) {
            files.filter(p -> p.toFile().lastModified() < cutoff).forEach(p -> p.toFile().delete());
        } catch (Exception e) {
            log.debug("clean chart images failed: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 配置读写

    public void setAppSecret(MessageChannel ch, String plain) {
        if (plain != null && !plain.isEmpty()) ch.setAppSecretEnc(crypto.encrypt(plain));
    }

    /**
     * 合并写入 settings：webhookUrl / signSecret 加密保存（空字符串 = 不修改，null = 清除），
     * 其余键原样保存（null = 删除）。
     */
    public void applySettings(MessageChannel ch, JsonNode incoming) {
        ObjectNode cur = ch.getSettings() != null && ch.getSettings().isObject() ? (ObjectNode) ch.getSettings().deepCopy() : Json.obj();
        if (incoming != null && incoming.isObject()) {
            incoming.fields().forEachRemaining(f -> {
                String k = f.getKey();
                JsonNode v = f.getValue();
                if ("webhookUrl".equals(k) || "signSecret".equals(k)) {
                    String encKey = k + "Enc";
                    if (v == null || v.isNull()) {
                        cur.remove(encKey);
                    } else if (!v.asText().isBlank()) {
                        String plain = v.asText().trim();
                        if ("webhookUrl".equals(k)) {
                            BizException.check(plain.startsWith("https://") || plain.startsWith("http://"), "Webhook 地址必须以 http:// 或 https:// 开头");
                        }
                        cur.put(encKey, crypto.encrypt(plain));
                    }
                } else if (!RESERVED.contains(k)) {
                    if (v == null || v.isNull()) cur.remove(k);
                    else cur.set(k, v);
                }
            });
        }
        ch.setSettings(cur);
    }

    /** 设为空间默认通道（同空间其他通道取消默认） */
    public void markDefault(MessageChannel ch) {
        channelMapper.update(null, new LambdaUpdateWrapper<MessageChannel>()
                .eq(MessageChannel::getSpaceId, ch.getSpaceId()).ne(MessageChannel::getId, ch.getId())
                .set(MessageChannel::getIsDefault, false));
        channelMapper.update(null, new LambdaUpdateWrapper<MessageChannel>()
                .eq(MessageChannel::getId, ch.getId()).set(MessageChannel::getIsDefault, true));
        ch.setIsDefault(true);
    }

    /** 给前端的视图：密钥只给掩码 / 是否已设置；canEdit 时附带入站 Webhook 地址 */
    public ObjectNode view(MessageChannel ch, boolean canEdit) {
        ObjectNode o = (ObjectNode) Json.tree(ch);
        o.put("hasAppSecret", !isBlank(ch.getAppSecretEnc()));
        ObjectNode settings = Json.obj();
        boolean hasWebhook = false, hasSign = false;
        String webhookMasked = "";
        if (ch.getSettings() != null && ch.getSettings().isObject()) {
            var it = ch.getSettings().fields();
            while (it.hasNext()) {
                var f = it.next();
                if ("webhookUrlEnc".equals(f.getKey())) {
                    hasWebhook = !f.getValue().asText("").isEmpty();
                    try {
                        webhookMasked = hasWebhook ? maskUrl(crypto.decrypt(f.getValue().asText())) : "";
                    } catch (Exception e) {
                        webhookMasked = "（无法解密，请重新填写）";
                    }
                } else if ("signSecretEnc".equals(f.getKey())) {
                    hasSign = !f.getValue().asText("").isEmpty();
                } else {
                    settings.set(f.getKey(), f.getValue());
                }
            }
        }
        settings.put("hasWebhookUrl", hasWebhook);
        settings.put("webhookUrlMasked", webhookMasked);
        settings.put("hasSignSecret", hasSign);
        o.set("settings", settings);
        o.remove("webhookToken");
        if (canEdit && !isBlank(ch.getWebhookToken())) {
            String base = props.getPublicUrl() == null ? "" : props.getPublicUrl().replaceAll("/+$", "");
            o.put("inboundWebhook", base + "/api/webhooks/" + ch.getId() + "/" + ch.getWebhookToken());
        }
        return o;
    }

    public String newWebhookToken() {
        return crypto.randomToken(18);
    }

    // ------------------------------------------------------------------ 入站长连接（如飞书 WebSocket）

    public JsonNode startInbound(MessageChannel ch) {
        lastStartAttempt.put(ch.getId(), System.currentTimeMillis());
        return executor.post("/channels/start", executorChannel(ch), 30);
    }

    public JsonNode stopInbound(String channelId) {
        lastStartAttempt.remove(channelId);
        return executor.post("/channels/stop", Json.obj().put("channel_id", channelId), 15);
    }

    /** 执行器里各通道长连接的运行状态：{channelId: {state, error}} */
    public JsonNode inboundStatus() {
        return executor.call("GET", "/channels/status", null, 10).path("channels");
    }

    /**
     * 后端或执行器重启后，把设置了 inbound=true 的通道重新拉起。
     * 状态为 error 的通道 10 分钟内不重复尝试，避免凭据错误时反复重连。
     */
    @Scheduled(initialDelay = 30_000, fixedDelay = 60_000)
    public void ensureInbound() {
        try {
            List<MessageChannel> wanted = channelMapper.selectList(new LambdaQueryWrapper<MessageChannel>()
                            .eq(MessageChannel::getStatus, "active")).stream()
                    .filter(c -> c.getSettings() != null && c.getSettings().path("inbound").asBoolean(false)).toList();
            if (wanted.isEmpty()) return;
            JsonNode states = inboundStatus();
            long now = System.currentTimeMillis();
            for (MessageChannel c : wanted) {
                String state = states.path(c.getId()).path("state").asText("");
                if ("running".equals(state) || "starting".equals(state)) continue;
                Long last = lastStartAttempt.get(c.getId());
                if ("error".equals(state) && last != null && now - last < 600_000) continue;
                try {
                    startInbound(c);
                    log.info("restarted inbound listener for channel {} ({})", c.getName(), c.getType());
                } catch (Exception e) {
                    log.debug("start inbound for channel {} failed: {}", c.getId(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.debug("ensure inbound channels skipped: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 默认通道

    /** 第一个空间：把环境变量里的飞书应用写成默认通道 */
    @EventListener
    public void onSpaceCreated(SpaceCreatedEvent e) {
        try {
            AppProperties.Seed seed = props.getSeed();
            if (!e.first() || isBlank(seed.getFeishuAppId())) return;
            MessageChannel ch = new MessageChannel();
            ch.setId(Json.uuid());
            ch.setSpaceId(e.spaceId());
            ch.setType("feishu");
            ch.setName("飞书（默认）");
            ch.setAppId(seed.getFeishuAppId().trim());
            if (!isBlank(seed.getFeishuAppSecret())) ch.setAppSecretEnc(crypto.encrypt(seed.getFeishuAppSecret().trim()));
            ObjectNode settings = Json.obj();
            settings.put("defaultChatId", seed.getFeishuChatId() == null ? "" : seed.getFeishuChatId().trim());
            settings.put("inbound", false);
            settings.put("requireMention", true);
            ch.setSettings(settings);
            ch.setWebhookToken(newWebhookToken());
            ch.setIsDefault(true);
            ch.setStatus("active");
            ch.setCreatedBy(e.ownerId());
            channelMapper.insert(ch);
            log.info("seeded default feishu channel for space {}", e.spaceId());
        } catch (Exception ex) {
            log.warn("seed feishu channel failed: {}", ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ 辅助

    /** 机器人 Webhook 地址打码：保留域名与路径，查询串（含 key / access_token）打码 */
    private static String maskUrl(String url) {
        if (url == null || url.isEmpty()) return "";
        int q = url.indexOf('?');
        if (q < 0) {
            int slash = url.lastIndexOf('/');
            return slash > 8 ? url.substring(0, slash + 1) + Crypto.mask(url.substring(slash + 1)) : Crypto.mask(url);
        }
        return url.substring(0, q + 1) + Crypto.mask(url.substring(q + 1));
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
