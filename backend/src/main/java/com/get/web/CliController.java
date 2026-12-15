package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.R;
import com.get.entity.OpenEntities.CliTool;
import com.get.entity.OpsEntities.MessageChannel;
import com.get.mapper.Mappers.MessageChannelMapper;
import com.get.mapper.OpenMappers.CliToolMapper;
import com.get.service.CliService;
import com.get.service.ExecutorClient;
import com.get.service.Storage;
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
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * CLI 工具（数据源 · MCP 页面的「CLI 工具」）：登记命令行程序，设定允许执行到哪一级，做连通性检查和试运行。
 * 自定义 CLI 有三种来源：执行器镜像里已有的程序、上传的程序文件、在线写的脚本；都在单独的沙箱容器里运行（见执行器 app/cli_sandbox.py）。
 * 查看需要数据源查看权限；登记、修改、执行命令需要数据源编辑权限。
 */
@RestController
@RequestMapping("/api/cli")
@RequiredArgsConstructor
public class CliController {
    private static final Pattern KEY = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_-]{1,62}$");
    private static final Pattern COMMAND = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$");
    private static final Pattern ENV_NAME = Pattern.compile("^[A-Z_][A-Z0-9_]{0,63}$");
    private static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    private static final List<String> SOURCES = List.of("system", "upload", "script");
    private static final List<String> RUNNERS = List.of("bash", "sh", "python3", "perl");
    private static final long MAX_PROGRAM = 32L * 1024 * 1024;
    private static final int MAX_SCRIPT = 64 * 1024;

    private final CliToolMapper mapper;
    private final MessageChannelMapper channelMapper;
    private final CliService cliService;
    private final ExecutorClient executor;
    private final Storage storage;

    /** 可登记的 CLI：预置项（装没装、版本）、部署时放行的自定义程序，以及可以沿用凭据的飞书消息通道 */
    @GetMapping("/presets")
    @RequirePerm(Perm.DATASOURCE_VIEW)
    public R<ObjectNode> presets() {
        ObjectNode out = Json.obj();
        JsonNode p;
        try {
            p = executor.call("GET", "/cli/presets", null, 30);
        } catch (BizException e) {
            p = Json.obj();
            out.put("error", e.getMessage());
        }
        out.set("presets", p.path("presets").isArray() ? p.get("presets") : Json.arr());
        out.set("customAllowed", p.path("custom_allowed").isArray() ? p.get("custom_allowed") : Json.arr());
        out.set("custom", p.path("custom").isObject() ? p.get("custom") : Json.obj());
        ArrayNode channels = Json.arr();
        for (MessageChannel ch : channelMapper.selectList(new LambdaQueryWrapper<MessageChannel>()
                .eq(MessageChannel::getSpaceId, UserContext.spaceId()).eq(MessageChannel::getType, "feishu").orderByAsc(MessageChannel::getCreatedAt))) {
            if (ch.getAppId() == null || ch.getAppId().isBlank()) continue;
            channels.add(Json.obj().put("id", ch.getId()).put("name", ch.getName()).put("appId", ch.getAppId()));
        }
        out.set("feishuChannels", channels);
        return R.ok(out);
    }

    @GetMapping("/tools")
    @RequirePerm(Perm.DATASOURCE_VIEW)
    public R<List<ObjectNode>> tools() {
        List<ObjectNode> out = new ArrayList<>();
        for (CliTool t : cliService.list(UserContext.spaceId())) out.add(view(t));
        return R.ok(out);
    }

    @PostMapping("/tools")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<ObjectNode> create(@RequestBody JsonNode b) {
        String spaceId = UserContext.spaceId();
        String key = text(b, "toolKey");
        BizException.check(key != null && KEY.matcher(key).matches(), "键名须以字母开头，只能包含字母、数字、下划线、横线（2-63 位）");
        BizException.check(mapper.selectCount(new LambdaQueryWrapper<CliTool>().eq(CliTool::getSpaceId, spaceId).eq(CliTool::getToolKey, key)) == 0,
                "键名已存在: " + key);
        CliTool t = new CliTool();
        t.setSpaceId(spaceId);
        t.setToolKey(key);
        t.setPreset("lark".equals(text(b, "preset")) ? "lark" : "custom");
        t.setEnabled(true);
        t.setStatus("unknown");
        t.setMaxRisk("read");
        t.setCreatedBy(UserContext.userId());
        apply(t, b);
        if (b.path("secret").isObject()) cliService.writeSecret(t, sanitizeSecret(b.get("secret")));
        validate(t);
        mapper.insert(t);
        return R.ok(view(mapper.selectById(t.getId())));
    }

    @PutMapping("/tools/{id}")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<ObjectNode> update(@PathVariable Long id, @RequestBody JsonNode b) {
        CliTool t = cliService.get(UserContext.spaceId(), id);
        String key = text(b, "toolKey");
        BizException.check(key == null || key.isEmpty() || key.equals(t.getToolKey()), "键名创建后不可修改（AI 调用时用它指代这个工具）");
        String before = Json.write(t.getConfig()) + "|" + t.getCommand();
        apply(t, b);
        boolean secretChanged = b.path("secret").isObject() && b.get("secret").size() > 0;
        if (secretChanged) cliService.writeSecret(t, sanitizeSecret(b.get("secret")));
        validate(t);
        // 凭据或程序变了，之前的检查结论作废
        if (secretChanged || !before.equals(Json.write(t.getConfig()) + "|" + t.getCommand())) {
            t.setStatus("unknown");
            t.setStatusMessage(null);
        }
        mapper.updateById(t);
        return R.ok(view(mapper.selectById(t.getId())));
    }

    @DeleteMapping("/tools/{id}")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<Void> delete(@PathVariable Long id) {
        CliTool t = cliService.get(UserContext.spaceId(), id);
        mapper.deleteById(t.getId());
        cliService.forget(t);
        return R.ok();
    }

    @PostMapping("/tools/{id}/test")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<ObjectNode> test(@PathVariable Long id) {
        CliTool t = cliService.get(UserContext.spaceId(), id);
        JsonNode r = cliService.test(t);
        ObjectNode out = Json.obj();
        out.set("result", r);
        out.set("tool", view(mapper.selectById(t.getId())));
        return R.ok(out);
    }

    public record RunReq(JsonNode args, Boolean confirm) {}

    /** 试运行一条命令。超过允许级别、或不在清单里的命令会被拦下（blocked=true），不会执行 */
    @PostMapping("/tools/{id}/run")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<JsonNode> run(@PathVariable Long id, @RequestBody RunReq req) {
        CliTool t = cliService.get(UserContext.spaceId(), id);
        return R.ok(cliService.run(t, req.args(), Boolean.TRUE.equals(req.confirm()), "user:" + UserContext.userId()));
    }

    @PostMapping("/tools/{id}/help")
    @RequirePerm(Perm.DATASOURCE_VIEW)
    public R<JsonNode> help(@PathVariable Long id, @RequestBody(required = false) RunReq req) {
        CliTool t = cliService.get(UserContext.spaceId(), id);
        return R.ok(cliService.help(t, req == null ? null : req.args()));
    }

    /**
     * 上传自定义 CLI 的程序文件（Linux 可执行程序或脚本，最大 32 MB）。按内容哈希存在 data/cli/<空间>/_programs/ 下，
     * 第一次运行时由执行器转交给沙箱；返回的 {sha256, name, size} 填进工具配置的 program 里。
     */
    @PostMapping("/programs")
    @RequirePerm(Perm.DATASOURCE_EDIT)
    public R<ObjectNode> uploadProgram(@RequestParam("file") MultipartFile file) throws IOException {
        BizException.check(file != null && !file.isEmpty(), "请选择程序文件");
        BizException.check(file.getSize() <= MAX_PROGRAM, "程序文件不能超过 32 MB");
        byte[] data = file.getBytes();
        String sha;
        try {
            sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        Path dir = programDir(UserContext.spaceId());
        Files.createDirectories(dir);
        Path target = dir.resolve(sha);
        if (!Files.exists(target)) {
            Path tmp = dir.resolve(".tmp-" + sha + "-" + Thread.currentThread().getId());
            Files.write(tmp, data);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        return R.ok(Json.obj().put("sha256", sha).put("name", programName(file.getOriginalFilename())).put("size", data.length));
    }

    // ------------------------------------------------------------------ 辅助

    private void apply(CliTool t, JsonNode b) {
        String name = text(b, "name");
        if (name != null && !name.isBlank()) t.setName(limit(name.trim(), 120));
        if (b.has("description")) t.setDescription(limit(b.path("description").asText("").trim(), 1000));
        if (b.has("enabled")) t.setEnabled(b.path("enabled").asBoolean(true));
        String risk = text(b, "maxRisk");
        if (risk != null && !risk.isBlank()) {
            BizException.check(CliService.RISKS.contains(risk), "允许级别只能是 read / write / high-risk-write");
            t.setMaxRisk(risk);
        }
        if ("lark".equals(t.getPreset())) t.setCommand("lark-cli");
        else if (b.has("command")) t.setCommand(b.path("command").asText("").trim());
        if (b.path("config").isObject()) t.setConfig(sanitizeConfig(t, b.get("config")));
        else if (t.getConfig() == null) t.setConfig(Json.obj());
        if (!"lark".equals(t.getPreset())) {
            String source = t.getConfig().path("source").asText("system");
            if ("script".equals(source)) t.setCommand(t.getToolKey());
            else if ("upload".equals(source) && t.getConfig().path("program").has("name")) t.setCommand(t.getConfig().path("program").path("name").asText());
        }
    }

    private void validate(CliTool t) {
        BizException.check(t.getName() != null && !t.getName().isBlank(), "请填写名称");
        BizException.check(t.getCommand() != null && COMMAND.matcher(t.getCommand()).matches(), "程序名只能是不带路径的文件名，例如 lark-cli");
        if ("lark".equals(t.getPreset())) {
            JsonNode cfg = t.getConfig();
            if (cfg.path("channelId").asText("").isBlank()) {
                BizException.check(!cfg.path("appId").asText("").isBlank(), "请填写飞书应用的 App ID，或者选择沿用一个飞书消息通道的应用");
                BizException.check(!cliService.readSecret(t).path("appSecret").asText("").isBlank(), "请填写飞书应用的 App Secret");
            } else {
                cliService.boundChannel(t);
            }
        } else {
            JsonNode cfg = t.getConfig();
            String source = cfg.path("source").asText("system");
            if ("script".equals(source)) BizException.check(!cfg.path("script").asText("").isBlank(), "请写好脚本内容");
            if ("upload".equals(source)) {
                String sha = cfg.path("program").path("sha256").asText("");
                BizException.check(SHA256.matcher(sha).matches(), "请上传程序文件");
                BizException.check(Files.isRegularFile(programDir(t.getSpaceId()).resolve(sha)), "上传的程序文件找不到了，请重新上传");
            }
        }
    }

    /** 配置只保留约定字段，并限制长度 */
    private ObjectNode sanitizeConfig(CliTool t, JsonNode in) {
        ObjectNode o = Json.obj();
        if ("lark".equals(t.getPreset())) {
            String channelId = in.path("channelId").asText("").trim();
            if (!channelId.isEmpty()) o.put("channelId", limit(channelId, 64));
            else o.put("appId", limit(in.path("appId").asText("").trim(), 64));
            o.put("brand", "lark".equals(in.path("brand").asText("")) ? "lark" : "feishu");
        } else {
            ArrayNode base = Json.arr();
            for (JsonNode a : in.path("baseArgs")) {
                if (base.size() >= 16) break;
                String v = a.asText("");
                if (!v.isEmpty()) base.add(limit(v, 200));
            }
            o.set("baseArgs", base);
            ObjectNode env = Json.obj();
            if (in.path("env").isObject()) {
                in.get("env").fields().forEachRemaining(f -> {
                    if (env.size() < 32 && ENV_NAME.matcher(f.getKey()).matches()) env.put(f.getKey(), limit(f.getValue().asText(""), 2000));
                });
            }
            o.set("env", env);
            ArrayNode rules = Json.arr();
            for (JsonNode r : in.path("rules")) {
                if (rules.size() >= 100) break;
                String prefix = r.path("prefix").asText("").trim().replaceAll("\\s+", " ");
                if (prefix.isEmpty()) continue;
                String risk = r.path("risk").asText("read");
                rules.add(Json.obj().put("prefix", limit(prefix, 200)).put("risk", CliService.RISKS.contains(risk) ? risk : "read")
                        .put("note", limit(r.path("note").asText("").trim(), 200)));
            }
            o.set("rules", rules);
            // 程序来源：system = 镜像里已有的程序；upload = 上传的程序文件；script = 在线写的脚本
            String source = in.path("source").asText("system");
            if (!SOURCES.contains(source)) source = "system";
            o.put("source", source);
            String runner = in.path("runner").asText("");
            if ("script".equals(source)) {
                o.put("runner", RUNNERS.contains(runner) ? runner : "bash");
                String script = in.path("script").asText("").replace("\r\n", "\n");
                BizException.check(script.length() <= MAX_SCRIPT, "脚本不能超过 64K 个字符；更大的程序请用「上传程序文件」");
                o.put("script", script);
            } else if ("upload".equals(source)) {
                o.put("runner", RUNNERS.contains(runner) ? runner : "");
                JsonNode p = in.path("program");
                String sha = p.path("sha256").asText("");
                if (SHA256.matcher(sha).matches()) {
                    o.set("program", Json.obj().put("sha256", sha).put("name", programName(p.path("name").asText("")))
                            .put("size", Math.max(0, p.path("size").asLong(0))));
                }
            }
            // 清单以外的命令：空 = 不执行；否则按这个级别执行（仍受「允许到」的限制）
            String fallback = in.path("defaultRisk").asText("");
            o.put("defaultRisk", CliService.RISKS.contains(fallback) ? fallback : "");
        }
        int timeout = in.path("timeout").asInt(60);
        o.put("timeout", Math.max(5, Math.min(timeout, 300)));
        return o;
    }

    private ObjectNode sanitizeSecret(JsonNode in) {
        ObjectNode o = Json.obj();
        if (in.has("appSecret")) {
            if (in.get("appSecret").isNull()) o.putNull("appSecret");
            else o.put("appSecret", limit(in.get("appSecret").asText(""), 512));
        }
        if (in.path("env").isObject()) {
            ObjectNode env = Json.obj();
            in.get("env").fields().forEachRemaining(f -> {
                if (!ENV_NAME.matcher(f.getKey()).matches()) return;
                if (f.getValue().isNull()) env.putNull(f.getKey());
                else env.put(f.getKey(), limit(f.getValue().asText(""), 4000));
            });
            o.set("env", env);
        }
        return o;
    }

    /** 展示用：不带密钥，只说明有没有填 */
    private ObjectNode view(CliTool t) {
        ObjectNode o = (ObjectNode) Json.tree(t);
        if (t.getConfig() == null) o.set("config", Json.obj());
        ObjectNode info = Json.obj();
        try {
            ObjectNode secret = cliService.readSecret(t);
            info.put("appSecret", !secret.path("appSecret").asText("").isEmpty());
            ArrayNode envKeys = Json.arr();
            if (secret.path("env").isObject()) secret.get("env").fieldNames().forEachRemaining(envKeys::add);
            info.set("env", envKeys);
        } catch (Exception e) {
            o.put("secretError", e.getMessage());
        }
        o.set("secretInfo", info);
        String channelId = t.getConfig() == null ? "" : t.getConfig().path("channelId").asText("");
        if (!channelId.isBlank()) {
            MessageChannel ch = channelMapper.selectById(channelId);
            boolean ok = ch != null && t.getSpaceId().equals(ch.getSpaceId());
            o.put("channelName", ok ? ch.getName() : null);
            o.put("channelAppId", ok ? ch.getAppId() : null);
        }
        return o;
    }

    private Path programDir(String spaceId) {
        return storage.root().resolve("cli").resolve(Storage.safe(spaceId)).resolve("_programs");
    }

    /** 上传的文件名 → 沙箱里的程序名：只留字母、数字、点、下划线、横线 */
    private static String programName(String original) {
        String base = original == null ? "" : original.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._-]", "-").replaceAll("^[^A-Za-z0-9]+", "");
        if (base.length() > 64) base = base.substring(0, 64);
        return base.isEmpty() || base.matches("main\\.(sh|py|pl)") ? "program" : base;
    }

    private static String text(JsonNode b, String field) {
        JsonNode n = b == null ? null : b.get(field);
        return n == null || n.isNull() ? null : n.asText();
    }

    private static String limit(String s, int max) {
        return s == null ? null : s.length() <= max ? s : s.substring(0, max);
    }
}
