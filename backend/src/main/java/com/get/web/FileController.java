package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.PageResult;
import com.get.common.R;
import com.get.entity.OpsEntities.FileInfo;
import com.get.mapper.Mappers.FileInfoMapper;
import com.get.service.SpaceService;
import com.get.service.Storage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** 文件中心：用户上传的文件（upload）与问数产物（artifact：CSV 明细、总结报告等） */
@Slf4j
@RestController
@RequestMapping("/api/files")
@RequiredArgsConstructor
public class FileController {
    private static final long MAX_TEXT_BYTES = 2L * 1024 * 1024;
    /** 允许浏览器内联预览的类型；其余一律按附件下载，避免上传的 HTML/SVG 在站内执行脚本 */
    private static final Set<String> INLINE_SAFE = Set.of("image/png", "image/jpeg", "image/gif", "application/pdf",
            "text/plain", "text/csv", "text/markdown", "application/json");

    private final FileInfoMapper fileMapper;
    private final Storage storage;
    private final SpaceService spaceService;

    @GetMapping
    @RequirePerm(Perm.FILE_VIEW)
    public R<PageResult<ObjectNode>> list(@RequestParam(defaultValue = "") String category,
                                          @RequestParam(defaultValue = "") String q,
                                          @RequestParam(required = false) String sessionId,
                                          @RequestParam(defaultValue = "1") long page,
                                          @RequestParam(defaultValue = "20") long size) {
        LambdaQueryWrapper<FileInfo> w = new LambdaQueryWrapper<FileInfo>().eq(FileInfo::getSpaceId, UserContext.spaceId());
        if (!category.isBlank()) w.eq(FileInfo::getCategory, category.trim());
        if (sessionId != null && !sessionId.isBlank()) w.eq(FileInfo::getSessionId, sessionId.trim());
        String kw = q.trim();
        if (!kw.isEmpty()) w.and(x -> x.like(FileInfo::getName, kw).or().like(FileInfo::getFileName, kw));
        w.orderByDesc(FileInfo::getCreatedAt);
        Map<Long, ObjectNode> uploaders = new HashMap<>();
        Page<FileInfo> pg = fileMapper.selectPage(new Page<FileInfo>(Math.max(1, page), Math.min(Math.max(1, size), 200)), w);
        PageResult<ObjectNode> result = PageResult.of(pg, f -> view(f, uploaders));
        return R.ok(result);
    }

    @PostMapping
    @RequirePerm(Perm.FILE_EDIT)
    public R<ObjectNode> upload(@RequestParam("file") MultipartFile file,
                                @RequestParam(required = false) String name,
                                @RequestParam(required = false) String source,
                                @RequestParam(required = false) String sessionId) throws IOException {
        BizException.check(file != null && !file.isEmpty(), "文件为空");
        String spaceId = UserContext.spaceId();
        String original = file.getOriginalFilename() == null ? "file" : file.getOriginalFilename().replace('\\', '/');
        if (original.contains("/")) original = original.substring(original.lastIndexOf('/') + 1);
        if (original.isBlank()) original = "file";
        if (original.length() > 200) original = original.substring(original.length() - 200);

        Path dir = storage.filesDir(spaceId, "upload");
        Files.createDirectories(dir);
        // 文件名加随机前缀，避免同名文件互相覆盖
        Path dst = dir.resolve(Json.uuid().substring(0, 8) + "_" + Storage.safe(original));
        try (InputStream in = file.getInputStream()) {
            Files.copy(in, dst, StandardCopyOption.REPLACE_EXISTING);
        }

        FileInfo f = new FileInfo();
        f.setId(Json.uuid());
        f.setSpaceId(spaceId);
        f.setName(name == null || name.isBlank() ? original : (name.length() > 250 ? name.substring(0, 250) : name.trim()));
        f.setFileName(original);
        f.setCategory("upload");
        f.setSource("chat".equals(source) ? "chat" : "manual");
        f.setSize(Files.size(dst));
        String guessed = Storage.guessMime(original);
        f.setMimeType("application/octet-stream".equals(guessed) && file.getContentType() != null ? file.getContentType() : guessed);
        f.setDirPath(storage.rel(dir));
        f.setStoragePath(storage.rel(dst));
        f.setSessionId(sessionId == null || sessionId.isBlank() ? null : sessionId.trim());
        f.setUploaderId(UserContext.userId());
        fileMapper.insert(f);
        return R.ok(view(fileMapper.selectById(f.getId()), new HashMap<>()));
    }

    /** 下载 / 预览。浏览器直接打开时 token 与 spaceId 走 query 参数；inline=1 时对安全类型内联展示。 */
    @GetMapping("/{id}/download")
    public ResponseEntity<Resource> download(@PathVariable String id, @RequestParam(defaultValue = "0") String inline) {
        FileInfo f = readable(id);
        Path p = storage.abs(f.getStoragePath());
        if (!Files.isRegularFile(p)) throw BizException.notFound("文件");
        String mime = f.getMimeType() == null || f.getMimeType().isBlank() ? Storage.guessMime(f.getFileName()) : f.getMimeType();
        String baseMime = mime.contains(";") ? mime.substring(0, mime.indexOf(';')).trim() : mime.trim();
        boolean asInline = "1".equals(inline) && INLINE_SAFE.contains(baseMime.toLowerCase());
        String downloadName = f.getFileName() == null || f.getFileName().isBlank() ? f.getName() : f.getFileName();

        HttpHeaders h = new HttpHeaders();
        MediaType type;
        try {
            type = asInline ? MediaType.parseMediaType(baseMime) : MediaType.APPLICATION_OCTET_STREAM;
            if (asInline && baseMime.startsWith("text/")) type = new MediaType(type, StandardCharsets.UTF_8);
        } catch (Exception e) {
            type = MediaType.APPLICATION_OCTET_STREAM;
        }
        h.setContentType(type);
        h.setContentDisposition((asInline ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(downloadName, StandardCharsets.UTF_8).build());
        h.set("X-Content-Type-Options", "nosniff");
        // PDF 由浏览器内置阅读器渲染，sandbox 会把它拦掉；其余类型一律沙箱化
        if (!"application/pdf".equalsIgnoreCase(baseMime)) h.set("Content-Security-Policy", "sandbox");
        h.setCacheControl("private, no-store");
        try {
            h.setContentLength(Files.size(p));
        } catch (IOException ignored) {
        }
        return ResponseEntity.ok().headers(h).body(new FileSystemResource(p));
    }

    /** 文本预览（≤ 2MB）：{name, mimeType, content} */
    @GetMapping("/{id}/text")
    public R<ObjectNode> text(@PathVariable String id) throws IOException {
        FileInfo f = readable(id);
        Path p = storage.abs(f.getStoragePath());
        if (!Files.isRegularFile(p)) throw BizException.notFound("文件");
        BizException.check(Files.size(p) <= MAX_TEXT_BYTES, "文件超过 2MB，无法在线预览，请下载后查看");
        String content = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
        if (content.startsWith("﻿")) content = content.substring(1);
        ObjectNode o = Json.obj();
        o.put("id", f.getId());
        o.put("name", f.getName());
        o.put("fileName", f.getFileName());
        o.put("mimeType", f.getMimeType());
        o.put("content", content);
        return R.ok(o);
    }

    @DeleteMapping("/{id}")
    @RequirePerm(Perm.FILE_EDIT)
    public R<Void> delete(@PathVariable String id) {
        FileInfo f = get(id);
        try {
            Files.deleteIfExists(storage.abs(f.getStoragePath()));
        } catch (Exception e) {
            log.warn("delete file {} failed: {}", f.getStoragePath(), e.getMessage());
        }
        fileMapper.deleteById(f.getId());
        return R.ok();
    }

    // ------------------------------------------------------------------ 辅助

    private FileInfo get(String id) {
        FileInfo f = id == null ? null : fileMapper.selectById(id);
        if (f == null || !f.getSpaceId().equals(UserContext.spaceId())) throw BizException.notFound("文件");
        return f;
    }

    /** 读取权限：有文件中心查看权限；或文件是问数产物且用户可以问数（聊天页下载 CSV 明细） */
    private FileInfo readable(String id) {
        FileInfo f = get(id);
        boolean ok = UserContext.has(Perm.FILE_VIEW) || ("artifact".equals(f.getCategory()) && UserContext.has(Perm.CHAT_USE));
        if (!ok) throw BizException.forbidden();
        return f;
    }

    private ObjectNode view(FileInfo f, Map<Long, ObjectNode> uploaders) {
        ObjectNode o = (ObjectNode) Json.tree(f);
        if (f.getUploaderId() != null) {
            ObjectNode u = uploaders.computeIfAbsent(f.getUploaderId(), spaceService::userBrief);
            if (u != null) o.set("uploader", u);
        }
        return o;
    }
}
