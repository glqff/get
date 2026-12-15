package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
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
import com.get.entity.Agent;
import com.get.entity.AgentRun;
import com.get.entity.ChatSession;
import com.get.entity.OpsEntities.MemoryDoc;
import com.get.entity.OpsEntities.MemoryFolder;
import com.get.entity.OpsEntities.MemoryRevision;
import com.get.entity.OpsEntities.MemoryStore;
import com.get.mapper.Mappers.AgentRunMapper;
import com.get.mapper.Mappers.ChatSessionMapper;
import com.get.mapper.Mappers.MemoryDocMapper;
import com.get.mapper.Mappers.MemoryStoreMapper;
import com.get.service.AgentService;
import com.get.service.ExecutorClient;
import com.get.service.IndexService;
import com.get.service.MemoryAgentService;
import com.get.service.MemoryService;
import com.get.service.MemoryService.DocInput;
import com.get.service.Storage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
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

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 记忆库：用户记忆库（人工维护）+ 大模型记忆库（只能由记忆 Agent 写入，这里只读 + 回滚/归档）。
 * 向量检索接口同时覆盖记忆、指标、数据表、Skill 四类索引。
 */
@Slf4j
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class MemoryController {
    private static final String LLM_READONLY = "大模型记忆库只能由记忆 Agent 写入，可在此回滚或归档";
    private static final Set<String> CATEGORIES = Set.of("term", "caliber", "sql_pattern", "filter_rule", "preference",
            "correction", "schema_note", "note");
    private static final Set<String> TEXT_EXT = Set.of("md", "markdown", "txt", "json", "sql", "yaml", "yml", "log");
    private static final Set<String> TABLE_EXT = Set.of("csv", "xlsx", "xls");
    private static final int MAX_TEXT_BYTES = 5 * 1024 * 1024;

    private final MemoryStoreMapper storeMapper;
    private final MemoryDocMapper docMapper;
    private final AgentRunMapper runMapper;
    private final ChatSessionMapper sessionMapper;
    private final MemoryService memoryService;
    private final MemoryAgentService memoryAgentService;
    private final AgentService agentService;
    private final IndexService indexService;
    private final ExecutorClient executor;
    private final Storage storage;
    private final JdbcTemplate jdbc;

    // ------------------------------------------------------------------ 记忆库

    @GetMapping("/memory-stores")
    @RequirePerm(Perm.MEMORY_VIEW)
    public R<List<Map<String, Object>>> stores() {
        String spaceId = UserContext.spaceId();
        memoryService.ensureDefaults(spaceId, UserContext.userId());
        List<MemoryStore> list = storeMapper.selectList(new LambdaQueryWrapper<MemoryStore>()
                .eq(MemoryStore::getSpaceId, spaceId)
                .orderByDesc(MemoryStore::getKind).orderByDesc(MemoryStore::getIsDefault).orderByAsc(MemoryStore::getCreatedAt));
        Map<String, long[]> counts = counts(spaceId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (MemoryStore s : list) out.add(view(s, counts));
        return R.ok(out);
    }

    @GetMapping("/memory-stores/options")
    @RequirePerm(Perm.MEMORY_VIEW)
    public R<List<Map<String, Object>>> storeOptions() {
        String spaceId = UserContext.spaceId();
        memoryService.ensureDefaults(spaceId, UserContext.userId());
        List<Map<String, Object>> out = new ArrayList<>();
        for (MemoryStore s : memoryService.stores(spaceId, null)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.getId());
            m.put("name", s.getName());
            m.put("description", s.getDescription());
            m.put("kind", s.getKind());
            m.put("isDefault", Boolean.TRUE.equals(s.getIsDefault()));
            m.put("status", s.getStatus());
            out.add(m);
        }
        return R.ok(out);
    }

    @GetMapping("/memory-stores/{id}")
    @RequirePerm(Perm.MEMORY_VIEW)
    public R<Map<String, Object>> store(@PathVariable String id) {
        String spaceId = UserContext.spaceId();
        return R.ok(view(memoryService.store(spaceId, id), counts(spaceId)));
    }

    @PostMapping("/memory-stores")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<MemoryStore> createStore(@RequestBody JsonNode body) {
        String name = body.path("name").asText("").trim();
        BizException.check(!name.isEmpty(), "记忆库名称不能为空");
        String kind = body.path("kind").asText("user");
        BizException.check(MemoryService.KIND_USER.equals(kind) || MemoryService.KIND_LLM.equals(kind), "kind 只能是 user 或 llm");
        MemoryStore s = new MemoryStore();
        s.setId(Json.uuid());
        s.setSpaceId(UserContext.spaceId());
        s.setName(cut(name, 128));
        s.setDescription(cut(body.path("description").asText(""), 1000));
        s.setKind(kind);
        s.setIsDefault(false);
        s.setStatus("active");
        s.setCreatedBy(UserContext.userId());
        storeMapper.insert(s);
        return R.ok(s);
    }

    @PutMapping("/memory-stores/{id}")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<MemoryStore> updateStore(@PathVariable String id, @RequestBody JsonNode body) {
        MemoryStore s = memoryService.store(UserContext.spaceId(), id);
        if (body.hasNonNull("name")) {
            String name = body.get("name").asText("").trim();
            BizException.check(!name.isEmpty(), "记忆库名称不能为空");
            s.setName(cut(name, 128));
        }
        if (body.has("description")) s.setDescription(body.get("description").isNull() ? "" : cut(body.get("description").asText(""), 1000));
        if (body.hasNonNull("status")) {
            String status = body.get("status").asText();
            BizException.check("active".equals(status) || "archived".equals(status), "status 只能是 active 或 archived");
            BizException.check(!"archived".equals(status) || !Boolean.TRUE.equals(s.getIsDefault()), "默认记忆库不能归档");
            s.setStatus(status);
        }
        storeMapper.updateById(s);
        return R.ok(s);
    }

    @DeleteMapping("/memory-stores/{id}")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<Void> deleteStore(@PathVariable String id) {
        String spaceId = UserContext.spaceId();
        MemoryStore s = memoryService.store(spaceId, id);
        BizException.check(!Boolean.TRUE.equals(s.getIsDefault()), "默认记忆库不能删除");
        String operator = UserContext.username();
        List<MemoryDoc> docs = docMapper.selectList(new LambdaQueryWrapper<MemoryDoc>().eq(MemoryDoc::getStoreId, s.getId()));
        for (MemoryDoc d : docs) memoryService.deleteDoc(d, operator);
        memoryService.dropFolders(s.getId());
        storeMapper.deleteById(s.getId());
        Storage.deleteRecursively(storage.memoryDir(spaceId, s.getId()));
        return R.ok();
    }

    /** 整库重建向量索引 */
    @PostMapping("/memory-stores/{id}/reindex")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<Map<String, Object>> reindexStore(@PathVariable String id) {
        MemoryStore s = memoryService.store(UserContext.spaceId(), id);
        List<MemoryDoc> docs = docMapper.selectList(new LambdaQueryWrapper<MemoryDoc>().eq(MemoryDoc::getStoreId, s.getId()));
        int indexed = 0, failed = 0, skipped = 0;
        for (MemoryDoc d : docs) {
            indexService.indexMemory(d, s);
            if ("failed".equals(d.getIndexStatus())) failed++;
            else if ("skipped".equals(d.getIndexStatus())) skipped++;
            else indexed++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("count", docs.size());
        out.put("indexed", indexed);
        out.put("skipped", skipped);
        out.put("failed", failed);
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 文件夹（只有用户记忆库有）

    /** 整库的文件夹（平铺，前端自己拼成树），带每个文件夹里直接放着的条目数 */
    @GetMapping("/memory-stores/{id}/folders")
    @RequirePerm(Perm.MEMORY_VIEW)
    public R<List<ObjectNode>> folders(@PathVariable String id) {
        MemoryStore store = memoryService.store(UserContext.spaceId(), id);
        Map<Long, Long> counts = new HashMap<>();
        for (Map<String, Object> m : docMapper.selectMaps(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<MemoryDoc>()
                .select("folder_id AS fid", "COUNT(*) AS n").eq("store_id", store.getId()).groupBy("folder_id"))) {
            Object fid = m.get("fid"), n = m.get("n");
            if (fid != null && n != null) counts.put(((Number) fid).longValue(), ((Number) n).longValue());
        }
        Map<Long, String> paths = memoryService.folderPaths(store.getId());
        List<ObjectNode> out = new ArrayList<>();
        for (MemoryFolder f : memoryService.folders(store.getId())) {
            ObjectNode o = (ObjectNode) Json.tree(f);
            o.put("docCount", counts.getOrDefault(f.getId(), 0L));
            o.put("path", paths.get(f.getId()));
            out.add(o);
        }
        return R.ok(out);
    }

    @PostMapping("/memory-stores/{id}/folders")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<MemoryFolder> createFolder(@PathVariable String id, @RequestBody JsonNode body) {
        MemoryStore store = writable(memoryService.store(UserContext.spaceId(), id));
        return R.ok(memoryService.createFolder(store, body.path("parentId").asLong(0), body.path("name").asText(""), UserContext.userId()));
    }

    /** 改名（name）或移到别的文件夹下（parentId，0 = 根目录）；里面条目的库内路径跟着变 */
    @PutMapping("/memory-folders/{folderId}")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<MemoryFolder> updateFolder(@PathVariable Long folderId, @RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        MemoryFolder f = memoryService.folder(spaceId, folderId);
        MemoryStore store = writable(memoryService.store(spaceId, f.getStoreId()));
        String name = body.hasNonNull("name") ? body.get("name").asText("") : null;
        Long parentId = body.hasNonNull("parentId") ? Long.valueOf(body.get("parentId").asLong(0)) : null;
        return R.ok(memoryService.updateFolder(store, f, name, parentId));
    }

    /** 删除文件夹：里面的条目和子文件夹移到上一级，不删除条目 */
    @DeleteMapping("/memory-folders/{folderId}")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<Map<String, Object>> deleteFolder(@PathVariable Long folderId) {
        String spaceId = UserContext.spaceId();
        MemoryFolder f = memoryService.folder(spaceId, folderId);
        MemoryStore store = writable(memoryService.store(spaceId, f.getStoreId()));
        int[] r = memoryService.deleteFolder(store, f);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("docs", r[0]);
        out.put("folders", r[1]);
        out.put("parentId", f.getParentId());
        return R.ok(out);
    }

    /** 把条目移到某个文件夹（folderId = 0 表示根目录） */
    @PostMapping("/memory-stores/{id}/docs/move")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<Map<String, Object>> moveDocs(@PathVariable String id, @RequestBody JsonNode body) {
        MemoryStore store = writable(memoryService.store(UserContext.spaceId(), id));
        List<Long> ids = new ArrayList<>();
        for (JsonNode n : body.path("ids")) if (n.asLong(0) > 0) ids.add(n.asLong());
        BizException.check(!ids.isEmpty(), "请选择要移动的条目");
        BizException.check(ids.size() <= 500, "一次最多移动 500 条");
        List<MemoryDoc> docs = docMapper.selectList(new LambdaQueryWrapper<MemoryDoc>()
                .select(MemoryDoc.class, f -> !"content".equals(f.getColumn()))
                .eq(MemoryDoc::getStoreId, store.getId()).in(MemoryDoc::getId, ids));
        BizException.check(docs.size() == ids.size(), "有条目不在这个记忆库里，或已被删除");
        int moved = memoryService.moveDocs(store, docs, body.path("folderId").asLong(0));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("moved", moved);
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 条目

    /** 条目分页（不含 content） */
    @GetMapping("/memory-stores/{id}/docs")
    @RequirePerm(Perm.MEMORY_VIEW)
    public R<PageResult<MemoryDoc>> docs(@PathVariable String id,
                                         @RequestParam(defaultValue = "") String q,
                                         @RequestParam(required = false) String category,
                                         @RequestParam(required = false) String status,
                                         @RequestParam(required = false) String source,
                                         @RequestParam(required = false) Long folderId,
                                         @RequestParam(defaultValue = "false") boolean deep,
                                         @RequestParam(defaultValue = "1") long page,
                                         @RequestParam(defaultValue = "20") long size) {
        MemoryStore store = memoryService.store(UserContext.spaceId(), id);
        LambdaQueryWrapper<MemoryDoc> w = new LambdaQueryWrapper<MemoryDoc>();
        w.select(MemoryDoc.class, f -> !"content".equals(f.getColumn()));
        w.eq(MemoryDoc::getStoreId, store.getId());
        if (!q.isBlank()) {
            String kw = q.trim();
            w.and(x -> x.like(MemoryDoc::getTitle, kw).or().like(MemoryDoc::getContent, kw));
        }
        if (notBlank(category)) w.eq(MemoryDoc::getCategory, category);
        if (notBlank(status)) w.eq(MemoryDoc::getStatus, status);
        if (notBlank(source)) w.eq(MemoryDoc::getSource, source);
        // 文件夹：只看直接放在里面的；deep = 连同所有子文件夹（搜索、筛选时用）。folderId = 0 是根目录
        if (folderId != null) {
            if (!deep) w.eq(MemoryDoc::getFolderId, Math.max(0L, folderId));
            else if (folderId > 0) w.in(MemoryDoc::getFolderId, memoryService.subtree(store.getId(), folderId));
        }
        w.orderByDesc(MemoryDoc::getUpdatedAt).orderByDesc(MemoryDoc::getId);
        Page<MemoryDoc> p = docMapper.selectPage(new Page<MemoryDoc>(Math.max(1, page), Math.max(1, Math.min(size, 200))), w);
        return R.ok(PageResult.of(p));
    }

    @PostMapping("/memory-stores/{id}/docs")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<MemoryDoc> createDoc(@PathVariable String id, @RequestBody JsonNode body) {
        MemoryStore store = writable(memoryService.store(UserContext.spaceId(), id));
        String title = body.path("title").asText("").trim();
        BizException.check(!title.isEmpty(), "标题不能为空");
        String content = body.path("content").asText("");
        BizException.check(content.getBytes(StandardCharsets.UTF_8).length <= MAX_TEXT_BYTES, "内容超过 5MB 限制");
        long scope = body.path("scopeUserId").asLong(0);
        MemoryDoc d = memoryService.createDoc(store, new DocInput(cut(title, 250), blankToNull(body.path("path").asText("")), content,
                category(body.path("category").asText("")), Json.strings(body.get("tags")), "manual",
                scope > 0 ? scope : null, null, null, null, null), body.path("folderId").asLong(0), UserContext.username(), null);
        return R.ok(d);
    }

    /** 条目详情（含 content），并附带 storeKind / storeName / readonly */
    @GetMapping("/memory-docs/{docId}")
    @RequirePerm(Perm.MEMORY_VIEW)
    public R<ObjectNode> doc(@PathVariable Long docId) {
        String spaceId = UserContext.spaceId();
        MemoryDoc d = memoryService.doc(spaceId, docId);
        MemoryStore store = memoryService.store(spaceId, d.getStoreId());
        ObjectNode o = (ObjectNode) Json.tree(d);
        o.put("storeKind", store.getKind());
        o.put("storeName", store.getName());
        o.put("readonly", MemoryService.KIND_LLM.equals(store.getKind()));
        long fid = d.getFolderId() == null ? 0L : d.getFolderId();
        o.put("folderPath", fid > 0 ? memoryService.folderPaths(store.getId()).getOrDefault(fid, "") : "");
        return R.ok(o);
    }

    @PutMapping("/memory-docs/{docId}")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<MemoryDoc> updateDoc(@PathVariable Long docId, @RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        MemoryDoc d = memoryService.doc(spaceId, docId);
        writable(memoryService.store(spaceId, d.getStoreId()));

        String title = null;
        if (body.has("title")) {
            title = body.path("title").asText("").trim();
            BizException.check(!title.isEmpty(), "标题不能为空");
            title = cut(title, 250);
        }
        String content = body.hasNonNull("content") ? body.get("content").asText("") : null;
        if (content != null) BizException.check(content.getBytes(StandardCharsets.UTF_8).length <= MAX_TEXT_BYTES, "内容超过 5MB 限制");
        String category = body.hasNonNull("category") ? category(body.get("category").asText("")) : null;
        List<String> tags = body.has("tags") ? Json.strings(body.get("tags")) : null;
        String path = body.hasNonNull("path") ? blankToNull(body.get("path").asText("")) : null;
        // scopeUserId：字段出现且为 null/0 表示改回全员；字段缺失表示不修改
        Long scope = body.has("scopeUserId") ? Long.valueOf(body.get("scopeUserId").asLong(0)) : null;

        boolean changed = (title != null && !title.equals(d.getTitle()))
                || (content != null && !content.equals(d.getContent()))
                || (category != null && !category.equals(d.getCategory()))
                || (tags != null && !tags.equals(Json.strings(d.getTags())))
                || (path != null && !path.equals(d.getPath()))
                || (scope != null && !Objects.equals(scope > 0 ? scope : null, d.getScopeUserId()));
        if (!changed) return R.ok(d);
        return R.ok(memoryService.updateDoc(d, new DocInput(title, path, content, category, tags, null, scope, null, null, null, null),
                "update", blankToNull(body.path("reason").asText("")), UserContext.username(), null));
    }

    @DeleteMapping("/memory-docs/{docId}")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<Void> deleteDoc(@PathVariable Long docId) {
        String spaceId = UserContext.spaceId();
        MemoryDoc d = memoryService.doc(spaceId, docId);
        writable(memoryService.store(spaceId, d.getStoreId()));
        memoryService.deleteDoc(d, UserContext.username());
        return R.ok();
    }

    /** 上传 .md/.txt/.json/.sql（直接读文本）或 .csv/.xlsx/.xls（经执行器转成 Markdown 表格）生成条目 */
    @PostMapping("/memory-stores/{id}/upload")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<Map<String, Object>> upload(@PathVariable String id,
                                         @RequestParam(value = "files", required = false) MultipartFile[] multi,
                                         @RequestParam(value = "file", required = false) MultipartFile[] single,
                                         @RequestParam(required = false) String category,
                                         @RequestParam(required = false) Long folderId) {
        String spaceId = UserContext.spaceId();
        MemoryStore store = writable(memoryService.store(spaceId, id));
        // 表单字段名约定为 files，同时兼容 file
        List<MultipartFile> files = new ArrayList<>();
        if (multi != null) files.addAll(List.of(multi));
        if (single != null) files.addAll(List.of(single));
        BizException.check(!files.isEmpty(), "请选择要上传的文件");
        BizException.check(files.size() <= 50, "一次最多上传 50 个文件");
        String cat = category(category);
        long folder = memoryService.checkFolder(store, folderId);
        String operator = UserContext.username();
        List<MemoryDoc> created = new ArrayList<>();
        List<Map<String, Object>> failed = new ArrayList<>();
        for (MultipartFile file : files) {
            String original = file.getOriginalFilename() == null ? "未命名" : file.getOriginalFilename();
            String name = original.replace('\\', '/');
            name = name.substring(name.lastIndexOf('/') + 1);
            try {
                String text = readUpload(spaceId, file, name);
                BizException.check(!text.isBlank(), "文件内容为空");
                BizException.check(text.getBytes(StandardCharsets.UTF_8).length <= MAX_TEXT_BYTES, "文本内容超过 5MB 限制");
                int dot = name.lastIndexOf('.');
                String title = dot > 0 ? name.substring(0, dot) : name;
                MemoryDoc d = memoryService.createDoc(store, new DocInput(cut(title, 250), null, text, cat, List.of(), "upload",
                        null, null, null, null, null), folder, operator, null);
                d.setContent(null);
                created.add(d);
            } catch (Exception e) {
                Map<String, Object> f = new LinkedHashMap<>();
                f.put("name", name);
                f.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                failed.add(f);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("created", created);
        out.put("failed", failed);
        return R.ok(out);
    }

    @GetMapping("/memory-docs/{docId}/revisions")
    @RequirePerm(Perm.MEMORY_VIEW)
    public R<List<MemoryRevision>> revisions(@PathVariable Long docId) {
        MemoryDoc d = memoryService.doc(UserContext.spaceId(), docId);
        return R.ok(memoryService.revisions(d.getId()));
    }

    /** 回滚到历史版本（两类库都允许，生成一个新版本） */
    @PostMapping("/memory-docs/{docId}/rollback")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<MemoryDoc> rollback(@PathVariable Long docId, @RequestBody JsonNode body) {
        MemoryDoc d = memoryService.doc(UserContext.spaceId(), docId);
        int version = body.path("version").asInt(0);
        BizException.check(version > 0, "请选择要回滚到的版本");
        return R.ok(memoryService.rollback(d, version, UserContext.username()));
    }

    @PostMapping("/memory-docs/{docId}/reindex")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<MemoryDoc> reindex(@PathVariable Long docId) {
        String spaceId = UserContext.spaceId();
        MemoryDoc d = memoryService.doc(spaceId, docId);
        indexService.indexMemory(d, memoryService.store(spaceId, d.getStoreId()));
        d.setContent(null);
        return R.ok(d);
    }

    /** 归档 / 恢复：只允许 active ↔ archived（RSI 候选与已否决条目由 RSI 流程决定） */
    @PutMapping("/memory-docs/{docId}/status")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<MemoryDoc> status(@PathVariable Long docId, @RequestBody JsonNode body) {
        MemoryDoc d = memoryService.doc(UserContext.spaceId(), docId);
        String target = body.path("status").asText("");
        BizException.check("active".equals(target) || "archived".equals(target), "只能在「生效」与「归档」之间切换");
        BizException.check("active".equals(d.getStatus()) || "archived".equals(d.getStatus()), "RSI 候选或已否决的条目不能手动修改状态");
        if (!target.equals(d.getStatus())) {
            memoryService.setStatus(d, target, "update", "archived".equals(target) ? "手动归档" : "恢复生效", UserContext.username(), null);
        }
        d.setContent(null);
        return R.ok(d);
    }

    // ------------------------------------------------------------------ 记忆 Agent

    /** 触发记忆 Agent：把用户记忆库拷贝/合并到大模型记忆库 → {copied, refreshed, archived, merged} */
    @PostMapping("/memory/sync")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<ObjectNode> sync() {
        return R.ok(memoryAgentService.syncNow(UserContext.spaceId(), UserContext.userId()));
    }

    /** 手动触发记忆 Agent 对最近回合做反思 → {turns, ops} */
    @PostMapping("/memory/reflect")
    @RequirePerm(Perm.MEMORY_EDIT)
    public R<ObjectNode> reflect(@RequestBody(required = false) JsonNode body) {
        String spaceId = UserContext.spaceId();
        String sessionId = body == null ? null : blankToNull(body.path("sessionId").asText(""));
        if (sessionId != null) {
            ChatSession s = sessionMapper.selectById(sessionId);
            if (s == null || !spaceId.equals(s.getSpaceId())) throw BizException.notFound("会话");
        }
        return R.ok(memoryAgentService.reflectNow(spaceId, sessionId, UserContext.userId()));
    }

    /** 记忆 Agent 执行记录（agent_run，detail 里含 ops） */
    @GetMapping("/memory/agent-runs")
    @RequirePerm(Perm.MEMORY_VIEW)
    public R<PageResult<AgentRun>> agentRuns(@RequestParam(defaultValue = "1") long page,
                                             @RequestParam(defaultValue = "20") long size) {
        String spaceId = UserContext.spaceId();
        Agent mem = agentService.memory(spaceId);
        Page<AgentRun> p = runMapper.selectPage(new Page<AgentRun>(Math.max(1, page), Math.max(1, Math.min(size, 100))),
                new LambdaQueryWrapper<AgentRun>().eq(AgentRun::getSpaceId, spaceId).eq(AgentRun::getAgentId, mem.getId())
                        .orderByDesc(AgentRun::getId));
        return R.ok(PageResult.of(p));
    }

    // ------------------------------------------------------------------ 向量检索

    /** 向量检索：{query, kinds?, storeIds?, statuses?, topK} → {model, dim, results:[...]} */
    @PostMapping("/memory/search")
    @RequirePerm(Perm.MEMORY_VIEW)
    public R<ObjectNode> search(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        String query = body.path("query").asText("").trim();
        BizException.check(!query.isEmpty(), "请输入检索内容");
        int topK = Math.max(1, Math.min(50, body.path("topK").asInt(8)));
        JsonNode resp = indexService.search(spaceId, query, Json.strings(body.get("kinds")), Json.strings(body.get("storeIds")),
                Json.strings(body.get("statuses")), topK);

        Map<String, String> names = new HashMap<>();
        for (MemoryStore s : storeMapper.selectList(new LambdaQueryWrapper<MemoryStore>().eq(MemoryStore::getSpaceId, spaceId))) {
            names.put(s.getId(), s.getName());
        }
        ArrayNode results = Json.arr();
        for (JsonNode r : resp.path("results")) {
            String kind = r.path("kind").asText("");
            String storeId = r.path("store_id").asText("");
            String storeName = switch (kind) {
                case "metric" -> "指标库";
                case "table" -> "数据表";
                case "skill" -> "Skills";
                default -> names.getOrDefault(storeId, "记忆库");
            };
            ObjectNode o = Json.obj();
            o.put("kind", kind);
            o.put("owner", r.path("owner").asText(""));
            o.put("storeId", storeId);
            o.put("storeName", storeName);
            o.put("refId", r.path("ref_id").asText(""));
            o.put("title", r.path("title").asText(""));
            o.put("path", r.path("path").asText(""));
            o.put("chunkIndex", r.path("chunk_index").asInt(0));
            o.put("text", r.path("text").asText(""));
            o.put("score", r.path("score").asDouble(0));
            o.put("status", r.path("status").asText(""));
            if (r.has("meta")) o.set("meta", r.get("meta"));
            results.add(o);
        }
        ObjectNode out = Json.obj();
        out.put("model", resp.path("model").asText(""));
        out.put("dim", resp.path("dim").asInt(0));
        out.set("results", results);
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 辅助

    private MemoryStore writable(MemoryStore store) {
        if (MemoryService.KIND_LLM.equals(store.getKind())) throw new BizException(LLM_READONLY);
        return store;
    }

    private String readUpload(String spaceId, MultipartFile file, String name) throws Exception {
        int dot = name.lastIndexOf('.');
        String ext = dot >= 0 ? name.substring(dot + 1).toLowerCase() : "";
        if (TEXT_EXT.contains(ext)) {
            BizException.check(file.getSize() <= MAX_TEXT_BYTES, "文件超过 5MB 限制");
            return new String(file.getBytes(), StandardCharsets.UTF_8);
        }
        if (TABLE_EXT.contains(ext)) {
            BizException.check(file.getSize() <= 20L * 1024 * 1024, "表格文件超过 20MB 限制");
            Path dir = storage.filesDir(spaceId, "upload");
            Files.createDirectories(dir);
            Path tmp = dir.resolve("memory_" + Json.uuid().substring(0, 8) + "_" + Storage.safe(name));
            try {
                file.transferTo(tmp);
                return executor.post("/docs/convert", Json.obj().put("file_path", tmp.toString()), 120).path("text").asText("");
            } finally {
                try {
                    Files.deleteIfExists(tmp);
                } catch (Exception e) {
                    log.debug("delete temp upload failed: {}", e.getMessage());
                }
            }
        }
        throw new BizException("不支持的文件类型（支持 .md .txt .json .sql .csv .xlsx .xls）");
    }

    private Map<String, Object> view(MemoryStore s, Map<String, long[]> counts) {
        long[] c = counts.getOrDefault(s.getId(), new long[3]);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.getId());
        m.put("name", s.getName());
        m.put("description", s.getDescription());
        m.put("kind", s.getKind());
        m.put("isDefault", Boolean.TRUE.equals(s.getIsDefault()));
        m.put("status", s.getStatus());
        m.put("docCount", c[0]);
        m.put("activeCount", c[1]);
        m.put("candidateCount", c[2]);
        m.put("createdAt", s.getCreatedAt());
        m.put("updatedAt", s.getUpdatedAt());
        return m;
    }

    /** storeId -> [总数, 生效数, 候选数] */
    private Map<String, long[]> counts(String spaceId) {
        Map<String, long[]> out = new HashMap<>();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT store_id, status, COUNT(*) AS c FROM memory_doc WHERE space_id = ? GROUP BY store_id, status", spaceId);
        for (Map<String, Object> row : rows) {
            long[] c = out.computeIfAbsent(String.valueOf(row.get("store_id")), k -> new long[3]);
            long n = row.get("c") instanceof Number num ? num.longValue() : 0L;
            String status = String.valueOf(row.get("status"));
            c[0] += n;
            if ("active".equals(status)) c[1] += n;
            if ("candidate".equals(status)) c[2] += n;
        }
        return out;
    }

    private static String category(String c) {
        return c != null && CATEGORIES.contains(c) ? c : "note";
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
