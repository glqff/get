package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Crypto;
import com.get.common.Json;
import com.get.entity.OpenEntities.CliTool;
import com.get.entity.OpsEntities.MessageChannel;
import com.get.mapper.Mappers.MessageChannelMapper;
import com.get.mapper.OpenMappers.CliToolMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

/**
 * CLI 工具：登记在空间里、可供 AI 调用的命令行程序（例如飞书官方的 lark-cli）。
 * 后端只负责登记、保管密钥、把「工具 + 参数」交给执行器；命令怎么判级、能不能执行，由执行器的 app/cli_tools.py 决定。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CliService {
    public static final List<String> RISKS = List.of("read", "write", "high-risk-write");

    private final CliToolMapper mapper;
    private final MessageChannelMapper channelMapper;
    private final Crypto crypto;
    private final ExecutorClient executor;

    public CliTool get(String spaceId, Long id) {
        CliTool t = id == null ? null : mapper.selectById(id);
        if (t == null || !t.getSpaceId().equals(spaceId)) throw BizException.notFound("CLI 工具");
        return t;
    }

    public CliTool byKey(String spaceId, String key) {
        CliTool t = key == null || key.isBlank() ? null : mapper.selectOne(new LambdaQueryWrapper<CliTool>()
                .eq(CliTool::getSpaceId, spaceId).eq(CliTool::getToolKey, key.trim()).last("limit 1"));
        if (t == null) throw BizException.notFound("CLI 工具「" + key + "」");
        return t;
    }

    public List<CliTool> list(String spaceId) {
        return mapper.selectList(new LambdaQueryWrapper<CliTool>().eq(CliTool::getSpaceId, spaceId).orderByAsc(CliTool::getId));
    }

    public ObjectNode readSecret(CliTool t) {
        JsonNode n = t.getSecretEnc() == null || t.getSecretEnc().isBlank() ? null : Json.readQuiet(crypto.decrypt(t.getSecretEnc()));
        return n != null && n.isObject() ? (ObjectNode) n : Json.obj();
    }

    /** 合并写入密钥：空字符串表示不修改，null 表示删除；env 按键合并 */
    public void writeSecret(CliTool t, JsonNode incoming) {
        if (incoming == null || !incoming.isObject()) return;
        ObjectNode cur = readSecret(t);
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
        t.setSecretEnc(cur.size() == 0 ? null : crypto.encrypt(Json.write(cur)));
    }

    /** 飞书 CLI 选了「沿用消息通道的应用」时，凭据取自的那个通道；没选返回 null */
    public MessageChannel boundChannel(CliTool t) {
        String channelId = t.getConfig() == null ? "" : t.getConfig().path("channelId").asText("");
        if (channelId.isBlank()) return null;
        MessageChannel ch = channelMapper.selectById(channelId);
        if (ch == null || !t.getSpaceId().equals(ch.getSpaceId()) || !"feishu".equals(ch.getType())) {
            throw new BizException("沿用的飞书消息通道不存在了，请在 CLI 设置里重新选择，或者直接填写应用凭据");
        }
        return ch;
    }

    /** 给执行器的工具说明（含解密后的密钥，只在服务之间传递） */
    public ObjectNode spec(CliTool t) {
        ObjectNode n = Json.obj();
        n.put("id", t.getId());
        n.put("space_id", t.getSpaceId());
        n.put("key", t.getToolKey());
        n.put("name", t.getName());
        n.put("preset", t.getPreset());
        n.put("command", t.getCommand());
        n.put("max_risk", t.getMaxRisk());
        ObjectNode cfg = t.getConfig() != null && t.getConfig().isObject() ? (ObjectNode) t.getConfig().deepCopy() : Json.obj();
        ObjectNode secret = readSecret(t);
        if ("lark".equals(t.getPreset())) {
            MessageChannel ch = boundChannel(t);
            if (ch != null) {
                cfg.put("appId", ch.getAppId() == null ? "" : ch.getAppId());
                secret.put("appSecret", ch.getAppSecretEnc() == null || ch.getAppSecretEnc().isBlank() ? "" : crypto.decrypt(ch.getAppSecretEnc()));
            }
        }
        n.set("config", cfg);
        n.set("secret", secret);
        return n;
    }

    /** 执行一条命令。被策略拦下时返回 blocked=true，不抛异常 */
    public JsonNode run(CliTool t, JsonNode args, boolean confirm, String who) {
        BizException.check(Boolean.TRUE.equals(t.getEnabled()), "这个 CLI 工具已停用");
        BizException.check(args != null && args.isArray(), "参数要按数组传，每个参数一项，例如 [\"im\", \"+chat-list\"]");
        ObjectNode body = Json.obj();
        body.set("tool", spec(t));
        body.set("args", args);
        body.put("confirm", confirm);
        JsonNode r = executor.post("/cli/run", body, 330);
        log.info("cli run: space={} tool={} by={} risk={} ok={} blocked={} cmd={}", t.getSpaceId(), t.getToolKey(), who,
                r.path("risk").asText(""), r.path("ok").asBoolean(false), r.path("blocked").asBoolean(false),
                RunService.truncate(r.path("command").asText(""), 300));
        return r;
    }

    public JsonNode help(CliTool t, JsonNode args) {
        ObjectNode body = Json.obj();
        body.set("tool", spec(t));
        body.set("args", args != null && args.isArray() ? args : Json.arr());
        return executor.post("/cli/help", body, 60);
    }

    /** 连通性检查（只读），并把结论记到工具上 */
    public JsonNode test(CliTool t) {
        JsonNode r;
        try {
            ObjectNode body = Json.obj();
            body.set("tool", spec(t));
            r = executor.post("/cli/test", body, 120);
        } catch (BizException e) {
            r = Json.obj().put("ok", false).put("error", e.getMessage());
        }
        boolean ok = r.path("ok").asBoolean(false);
        t.setStatus(ok ? "ok" : "error");
        t.setStatusMessage(ok ? null : RunService.truncate(r.path("error").asText("检查失败"), 1000));
        t.setLastCheckedAt(LocalDateTime.now());
        mapper.updateById(t);
        return r;
    }

    public void forget(CliTool t) {
        try {
            ObjectNode body = Json.obj();
            body.set("tool", Json.obj().put("id", t.getId()).put("space_id", t.getSpaceId()).put("key", t.getToolKey()));
            executor.post("/cli/forget", body, 30);
        } catch (Exception e) {
            log.warn("cli forget failed: {}", e.getMessage());
        }
    }
}
