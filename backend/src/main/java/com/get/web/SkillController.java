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
import com.get.entity.PluginEntities.Skill;
import com.get.entity.PluginEntities.SkillVersion;
import com.get.service.SkillService;
import com.get.service.SkillService.SkillInput;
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
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Skills：分析方法说明（SKILL.md）的增删改查、启停与上传（.md / .zip） */
@RestController
@RequestMapping("/api/skills")
@RequiredArgsConstructor
public class SkillController {
    private static final long MAX_MD_BYTES = 2L * 1024 * 1024;
    private static final long MAX_UNZIPPED_BYTES = 50L * 1024 * 1024;
    private static final int MAX_ZIP_ENTRIES = 500;

    private final SkillService skillService;
    private final SpaceService spaceService;

    @GetMapping
    @RequirePerm(Perm.SKILL_VIEW)
    public R<List<ObjectNode>> list(@RequestParam(defaultValue = "") String q) {
        Map<Long, ObjectNode> authors = new HashMap<>();
        List<ObjectNode> out = new ArrayList<>();
        for (Skill s : skillService.list(UserContext.spaceId(), q)) out.add(view(s, authors));
        return R.ok(out);
    }

    @GetMapping("/{id}")
    @RequirePerm(Perm.SKILL_VIEW)
    public R<ObjectNode> detail(@PathVariable String id) {
        return R.ok(detailView(skillService.get(UserContext.spaceId(), id)));
    }

    @PostMapping
    @RequirePerm(Perm.SKILL_EDIT)
    public R<ObjectNode> create(@RequestBody JsonNode b) {
        SkillInput in = new SkillInput(text(b, "name"), text(b, "description"), text(b, "category"),
                Json.strings(b.get("tags")), Json.strings(b.get("triggerWords")), raw(b, "content"));
        Skill s = skillService.create(UserContext.spaceId(), UserContext.userId(), in, false);
        return R.ok(detailView(s));
    }

    @PutMapping("/{id}")
    @RequirePerm(Perm.SKILL_EDIT)
    public R<ObjectNode> update(@PathVariable String id, @RequestBody JsonNode b) {
        Skill s = skillService.get(UserContext.spaceId(), id);
        SkillInput in = new SkillInput(text(b, "name"),
                b.has("description") ? nz(text(b, "description")) : null,
                b.has("category") ? nz(text(b, "category")) : null,
                b.has("tags") ? Json.strings(b.get("tags")) : null,
                b.has("triggerWords") ? Json.strings(b.get("triggerWords")) : null,
                raw(b, "content"));
        s = skillService.update(s, in, UserContext.userId());
        if (b.hasNonNull("enabled") && b.get("enabled").asBoolean() != Boolean.TRUE.equals(s.getEnabled())) {
            s = skillService.setEnabled(s, b.get("enabled").asBoolean());
        }
        return R.ok(detailView(s));
    }

    @DeleteMapping("/{id}")
    @RequirePerm(Perm.SKILL_EDIT)
    public R<Void> delete(@PathVariable String id) {
        skillService.delete(skillService.get(UserContext.spaceId(), id));
        return R.ok();
    }

    @PutMapping("/{id}/enabled")
    @RequirePerm(Perm.SKILL_EDIT)
    public R<ObjectNode> setEnabled(@PathVariable String id, @RequestBody JsonNode b) {
        BizException.check(b.hasNonNull("enabled"), "缺少 enabled");
        Skill s = skillService.setEnabled(skillService.get(UserContext.spaceId(), id), b.get("enabled").asBoolean());
        return R.ok(view(s, new HashMap<>()));
    }

    /** 上传 Skill：.md 直接作为 SKILL.md；.zip 解压后取其中的 SKILL.md，其余文件一并保存。同名 Skill 追加新版本。 */
    @PostMapping("/upload")
    @RequirePerm(Perm.SKILL_EDIT)
    public R<ObjectNode> upload(@RequestParam("file") MultipartFile file) throws IOException {
        BizException.check(file != null && !file.isEmpty(), "文件为空");
        String fileName = file.getOriginalFilename() == null ? "SKILL.md" : file.getOriginalFilename().replace('\\', '/');
        if (fileName.contains("/")) fileName = fileName.substring(fileName.lastIndexOf('/') + 1);
        String lower = fileName.toLowerCase();
        String base = fileName.contains(".") ? fileName.substring(0, fileName.lastIndexOf('.')) : fileName;
        String spaceId = UserContext.spaceId();
        Long userId = UserContext.userId();

        if (lower.endsWith(".md") || lower.endsWith(".markdown") || lower.endsWith(".txt")) {
            BizException.check(file.getSize() <= MAX_MD_BYTES, "SKILL.md 不能超过 2MB");
            String content = decode(file.getBytes());
            Map<String, String> fm = SkillService.frontmatter(content);
            String name = fm.get("name");
            if (name == null && !"SKILL".equalsIgnoreCase(base)) name = base;
            BizException.check(name != null && !name.isBlank(), "无法确定 Skill 名称：请在 SKILL.md 的 frontmatter 中声明 name，或把文件改名为 <名称>.md");
            Skill s = skillService.importPackage(spaceId, userId, name, fm.get("description"), triggers(fm), content, null);
            return R.ok(detailView(s));
        }

        if (lower.endsWith(".zip")) {
            Map<String, byte[]> entries = unzip(file.getBytes());
            // 找层级最浅的 SKILL.md，它所在目录就是 Skill 包的根
            String mdPath = null;
            for (String p : entries.keySet()) {
                String leaf = p.contains("/") ? p.substring(p.lastIndexOf('/') + 1) : p;
                if (!leaf.equalsIgnoreCase("SKILL.md")) continue;
                if (mdPath == null || depth(p) < depth(mdPath)) mdPath = p;
            }
            BizException.check(mdPath != null, "压缩包中没有找到 SKILL.md");
            String prefix = mdPath.contains("/") ? mdPath.substring(0, mdPath.lastIndexOf('/') + 1) : "";
            BizException.check(entries.get(mdPath).length <= MAX_MD_BYTES, "SKILL.md 不能超过 2MB");
            String content = decode(entries.get(mdPath));
            Map<String, byte[]> files = new LinkedHashMap<>();
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                if (!e.getKey().startsWith(prefix)) continue;
                String rel = e.getKey().substring(prefix.length());
                if (!rel.isEmpty()) files.put(rel, e.getValue());
            }
            Map<String, String> fm = SkillService.frontmatter(content);
            String name = fm.get("name");
            if (name == null && !prefix.isEmpty()) {
                String dir = prefix.substring(0, prefix.length() - 1);
                name = dir.contains("/") ? dir.substring(dir.lastIndexOf('/') + 1) : dir;
            }
            if (name == null || name.isBlank()) name = base;
            Skill s = skillService.importPackage(spaceId, userId, name, fm.get("description"), triggers(fm), content, files);
            return R.ok(detailView(s));
        }
        throw new BizException("仅支持上传 .md 或 .zip 文件");
    }

    // ------------------------------------------------------------------ 辅助

    private ObjectNode view(Skill s, Map<Long, ObjectNode> authors) {
        ObjectNode o = (ObjectNode) Json.tree(s);
        if (s.getTags() == null) o.set("tags", Json.arr());
        if (s.getTriggerWords() == null) o.set("triggerWords", Json.arr());
        if (s.getAuthorId() != null) {
            ObjectNode author = authors.computeIfAbsent(s.getAuthorId(), spaceService::userBrief);
            if (author != null) o.set("author", author);
        }
        return o;
    }

    private ObjectNode detailView(Skill s) {
        ObjectNode o = view(s, new HashMap<>());
        o.put("content", skillService.content(s));
        ArrayNode versions = Json.arr();
        for (SkillVersion v : skillService.versions(s.getId())) {
            ObjectNode n = Json.obj();
            n.put("id", v.getId());
            n.put("version", v.getVersion());
            n.put("fileCount", v.getFileCount());
            n.put("totalSize", v.getTotalSize());
            n.put("dirPath", v.getDirPath());
            n.put("createdBy", v.getCreatedBy());
            n.set("createdAt", Json.tree(v.getCreatedAt()));
            n.put("current", v.getVersion() != null && v.getVersion().equals(s.getCurrentVersion()));
            versions.add(n);
        }
        o.set("versions", versions);
        return o;
    }

    /** frontmatter 里的 triggers / trigger_words（逗号或顿号分隔）→ 触发词列表 */
    private static List<String> triggers(Map<String, String> fm) {
        String raw = fm.getOrDefault("trigger_words", fm.getOrDefault("triggers", ""));
        List<String> out = new ArrayList<>();
        for (String s : raw.replace("[", "").replace("]", "").split("[,，、]")) {
            String t = s.trim().replaceAll("^[\"']|[\"']$", "");
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static int depth(String path) {
        int d = 0;
        for (int i = 0; i < path.length(); i++) if (path.charAt(i) == '/') d++;
        return d;
    }

    /** 读取 zip 全部文件到内存（限制条目数与解压后总大小，防止压缩炸弹）；文件名先按 UTF-8，失败再按 GBK */
    private static Map<String, byte[]> unzip(byte[] data) throws IOException {
        try {
            return unzip(data, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return unzip(data, Charset.forName("GBK"));
        }
    }

    private static Map<String, byte[]> unzip(byte[] data, Charset charset) throws IOException {
        Map<String, byte[]> out = new LinkedHashMap<>();
        long total = 0;
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(data), charset)) {
            ZipEntry e;
            byte[] buf = new byte[8192];
            while ((e = zis.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName().replace('\\', '/');
                while (name.startsWith("/")) name = name.substring(1);
                if (name.isEmpty() || name.startsWith("__MACOSX/") || name.endsWith(".DS_Store")) continue;
                BizException.check(out.size() < MAX_ZIP_ENTRIES, "压缩包内文件过多（上限 " + MAX_ZIP_ENTRIES + " 个）");
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                int n;
                while ((n = zis.read(buf)) > 0) {
                    total += n;
                    BizException.check(total <= MAX_UNZIPPED_BYTES, "压缩包解压后超过 50MB 限制");
                    bos.write(buf, 0, n);
                }
                out.put(name, bos.toByteArray());
            }
        }
        BizException.check(!out.isEmpty(), "压缩包是空的");
        return out;
    }

    private static String decode(byte[] bytes) {
        String s = new String(bytes, StandardCharsets.UTF_8);
        return s.startsWith("﻿") ? s.substring(1) : s;
    }

    private static String text(JsonNode b, String field) {
        JsonNode v = b == null ? null : b.get(field);
        return v == null || v.isNull() ? null : v.asText().trim();
    }

    /** 正文不做 trim，保持原样 */
    private static String raw(JsonNode b, String field) {
        JsonNode v = b == null ? null : b.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
