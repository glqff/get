package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.OpsEntities.MemoryDoc;
import com.get.entity.OpsEntities.MemoryFolder;
import com.get.entity.OpsEntities.MemoryRevision;
import com.get.entity.OpsEntities.MemoryStore;
import com.get.mapper.Mappers.MemoryDocMapper;
import com.get.mapper.Mappers.MemoryFolderMapper;
import com.get.mapper.Mappers.MemoryRevisionMapper;
import com.get.mapper.Mappers.MemoryStoreMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 记忆库核心操作。两类库：
 * - user：用户记忆库，人工维护（录入 / 上传 / 人工打标沉淀）；
 * - llm ：大模型记忆库，先拷贝用户库，再由记忆 Agent 自迭代。任何改动都写 memory_revision，可回滚。
 * 这里只做存储与机械拷贝；需要模型参与的反思 / 合并 / RSI 在 MemoryAgentService。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryService {
    public static final String KIND_USER = "user";
    public static final String KIND_LLM = "llm";
    public static final String AGENT_OPERATOR = "memory-agent";

    private final MemoryStoreMapper storeMapper;
    private final MemoryDocMapper docMapper;
    private final MemoryFolderMapper folderMapper;
    private final MemoryRevisionMapper revisionMapper;
    private final IndexService indexService;
    private final Storage storage;

    /** 新建/修改条目的入参；null 字段表示“不修改”（新建时取默认值） */
    public record DocInput(String title, String path, String content, String category, List<String> tags, String source,
                           Long scopeUserId, BigDecimal confidence, String status, Long originDocId, Integer originVersion) {
        public static DocInput of(String title, String content, String category, List<String> tags, String source) {
            return new DocInput(title, null, content, category, tags, source, null, null, null, null, null);
        }
    }

    /** 用户库 → 大模型库的拷贝结果；diverged 为双方都改过、需要记忆 Agent 用模型合并的 [userDocId, llmDocId] */
    public record SyncResult(int copied, int refreshed, int archived, List<long[]> diverged) {}

    // ------------------------------------------------------------------ 库

    public MemoryStore store(String spaceId, String id) {
        MemoryStore s = id == null ? null : storeMapper.selectById(id);
        if (s == null || !s.getSpaceId().equals(spaceId)) throw BizException.notFound("记忆库");
        return s;
    }

    public List<MemoryStore> stores(String spaceId, String kind) {
        LambdaQueryWrapper<MemoryStore> w = new LambdaQueryWrapper<MemoryStore>()
                .eq(MemoryStore::getSpaceId, spaceId).eq(MemoryStore::getStatus, "active");
        if (kind != null) w.eq(MemoryStore::getKind, kind);
        return storeMapper.selectList(w.orderByDesc(MemoryStore::getIsDefault).orderByAsc(MemoryStore::getCreatedAt));
    }

    public List<String> storeIds(String spaceId, String kind) {
        return stores(spaceId, kind).stream().map(MemoryStore::getId).toList();
    }

    public MemoryStore defaultStore(String spaceId, String kind) {
        List<MemoryStore> l = stores(spaceId, kind);
        if (l.isEmpty()) {
            ensureDefaults(spaceId, null);
            l = stores(spaceId, kind);
        }
        return l.get(0);
    }

    public synchronized void ensureDefaults(String spaceId, Long userId) {
        if (stores(spaceId, KIND_USER).isEmpty()) {
            insertStore(spaceId, userId, "用户记忆库", KIND_USER,
                    "人工维护的业务知识：术语、指标口径、SQL 范式、筛选规则、个人偏好。人工打标的修正也沉淀在这里。");
        }
        if (stores(spaceId, KIND_LLM).isEmpty()) {
            insertStore(spaceId, userId, "大模型记忆库", KIND_LLM,
                    "由记忆 Agent 维护：先拷贝用户记忆库，再根据每轮问数的反思与 RSI 评测结果自迭代。问数时与用户记忆库一起检索，冲突以人工为准。");
        }
    }

    private void insertStore(String spaceId, Long userId, String name, String kind, String desc) {
        MemoryStore s = new MemoryStore();
        s.setId(Json.uuid());
        s.setSpaceId(spaceId);
        s.setName(name);
        s.setDescription(desc);
        s.setKind(kind);
        s.setIsDefault(true);
        s.setStatus("active");
        s.setCreatedBy(userId);
        storeMapper.insert(s);
    }

    @EventListener
    public void onSpaceCreated(SpaceCreatedEvent e) {
        try {
            ensureDefaults(e.spaceId(), e.ownerId());
        } catch (Exception ex) {
            log.warn("seed memory stores failed: {}", ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ 条目

    public MemoryDoc doc(String spaceId, Long id) {
        MemoryDoc d = id == null ? null : docMapper.selectById(id);
        if (d == null || !d.getSpaceId().equals(spaceId)) throw BizException.notFound("记忆条目");
        return d;
    }

    public MemoryDoc createDoc(MemoryStore store, DocInput in, String operator, String sourceRef) {
        return createDoc(store, in, 0L, operator, sourceRef);
    }

    /** folderId：放进用户记忆库的哪个文件夹（0 = 根目录）。没指定路径时，用户记忆库的库内路径按文件夹生成：/文件夹/标题.md */
    public MemoryDoc createDoc(MemoryStore store, DocInput in, long folderId, String operator, String sourceRef) {
        BizException.check(in.title() != null && !in.title().isBlank(), "标题不能为空");
        MemoryDoc d = new MemoryDoc();
        d.setStoreId(store.getId());
        d.setSpaceId(store.getSpaceId());
        d.setTitle(in.title().trim());
        d.setContent(in.content() == null ? "" : in.content());
        d.setCategory(in.category() == null || in.category().isBlank() ? "note" : in.category());
        d.setTags(Json.arr(in.tags()));
        d.setSource(in.source() == null ? "manual" : in.source());
        d.setScopeUserId(in.scopeUserId());
        d.setConfidence(in.confidence());
        d.setOriginDocId(in.originDocId());
        d.setOriginVersion(in.originVersion());
        d.setVersion(1);
        d.setStatus(in.status() == null ? "active" : in.status());
        d.setSize((long) d.getContent().getBytes(StandardCharsets.UTF_8).length);
        d.setIndexStatus("pending");
        d.setChunkCount(0);
        d.setHitCount(0);
        d.setUpdatedBy(operator);
        long folder = KIND_USER.equals(store.getKind()) ? checkFolder(store, folderId) : 0L;
        d.setFolderId(folder);
        String wanted = in.path();
        if ((wanted == null || wanted.isBlank()) && KIND_USER.equals(store.getKind())) {
            wanted = (folder > 0 ? folderPaths(store.getId()).getOrDefault(folder, "") : "") + "/" + Storage.safe(d.getTitle()) + ".md";
        }
        d.setPath(uniquePath(store.getId(), wanted, d.getCategory(), d.getTitle(), null));
        docMapper.insert(d);
        revision(d, "copied".equals(d.getSource()) ? "copy" : "create", null, operator, sourceRef);
        writeFile(d);
        indexService.indexMemory(d, store);
        if (KIND_USER.equals(store.getKind())) copyOne(d);
        return d;
    }

    /** 更新条目（标题/内容/分类/标签等任一变化即版本 +1 并留痕） */
    public MemoryDoc updateDoc(MemoryDoc d, DocInput in, String changeType, String reason, String operator, String sourceRef) {
        MemoryStore store = storeMapper.selectById(d.getStoreId());
        String oldPath = d.getPath();
        if (in.title() != null && !in.title().isBlank()) d.setTitle(in.title().trim());
        if (in.content() != null) d.setContent(in.content());
        if (in.category() != null && !in.category().isBlank()) d.setCategory(in.category());
        if (in.tags() != null) d.setTags(Json.arr(in.tags()));
        if (in.source() != null) d.setSource(in.source());
        if (in.confidence() != null) d.setConfidence(in.confidence());
        if (in.status() != null) d.setStatus(in.status());
        if (in.originVersion() != null) d.setOriginVersion(in.originVersion());
        if (in.scopeUserId() != null) d.setScopeUserId(in.scopeUserId() <= 0 ? null : in.scopeUserId());
        if (in.path() != null && !in.path().isBlank() && !in.path().equals(oldPath)) {
            d.setPath(uniquePath(d.getStoreId(), in.path(), d.getCategory(), d.getTitle(), d.getId()));
        }
        d.setVersion(d.getVersion() == null ? 2 : d.getVersion() + 1);
        d.setSize((long) (d.getContent() == null ? 0 : d.getContent().getBytes(StandardCharsets.UTF_8).length));
        d.setUpdatedBy(operator);
        docMapper.updateById(d);
        revision(d, changeType == null ? "update" : changeType, reason, operator, sourceRef);
        if (!d.getPath().equals(oldPath)) deleteFile(d.getSpaceId(), d.getStoreId(), oldPath);
        writeFile(d);
        indexService.indexMemory(d, store, oldPath);
        if (store != null && KIND_USER.equals(store.getKind())) copyOne(d);
        return d;
    }

    /** 只改状态：active=生效 / candidate=RSI 候选 / rejected=被否决 / archived=归档 */
    public void setStatus(MemoryDoc d, String status, String changeType, String reason, String operator, String sourceRef) {
        MemoryStore store = storeMapper.selectById(d.getStoreId());
        d.setStatus(status);
        d.setUpdatedBy(operator);
        docMapper.updateById(d);
        revision(d, changeType, reason, operator, sourceRef);
        indexService.indexMemory(d, store);
        if (store != null && KIND_USER.equals(store.getKind())) copyOne(d);
    }

    public void deleteDoc(MemoryDoc d, String operator) {
        MemoryStore store = storeMapper.selectById(d.getStoreId());
        revision(d, "delete", null, operator, null);
        indexService.deleteMemory(d);
        deleteFile(d.getSpaceId(), d.getStoreId(), d.getPath());
        docMapper.deleteById(d.getId());
        if (store != null && KIND_USER.equals(store.getKind())) {
            // 用户删除了条目：大模型库里未改动过的拷贝一并归档
            for (MemoryDoc copy : docMapper.selectList(new LambdaQueryWrapper<MemoryDoc>().eq(MemoryDoc::getOriginDocId, d.getId()))) {
                if ("copied".equals(copy.getSource()) && !"archived".equals(copy.getStatus())) {
                    setStatus(copy, "archived", "delete", "用户记忆库中的原条目已删除", AGENT_OPERATOR, "user-doc:" + d.getId());
                }
            }
        }
    }

    public List<MemoryRevision> revisions(Long docId) {
        return revisionMapper.selectList(new LambdaQueryWrapper<MemoryRevision>()
                .eq(MemoryRevision::getDocId, docId).orderByDesc(MemoryRevision::getId));
    }

    /** 回滚到某个历史版本的标题与内容（生成一个新版本） */
    public MemoryDoc rollback(MemoryDoc d, int version, String operator) {
        MemoryRevision r = revisionMapper.selectOne(new LambdaQueryWrapper<MemoryRevision>()
                .eq(MemoryRevision::getDocId, d.getId()).eq(MemoryRevision::getVersion, version)
                .orderByDesc(MemoryRevision::getId).last("limit 1"));
        if (r == null) throw BizException.notFound("版本 v" + version);
        return updateDoc(d, new DocInput(r.getTitle(), null, r.getContent(), null, null, null, null, null, "active", null, null),
                "rollback", "回滚到 v" + version, operator, null);
    }

    // ------------------------------------------------------------------ 文件夹（用户记忆库用来归类存放条目，可以多层）

    public static final int FOLDER_MAX_DEPTH = 6;

    public List<MemoryFolder> folders(String storeId) {
        return folderMapper.selectList(new LambdaQueryWrapper<MemoryFolder>().eq(MemoryFolder::getStoreId, storeId)
                .orderByAsc(MemoryFolder::getName).orderByAsc(MemoryFolder::getId));
    }

    public MemoryFolder folder(String spaceId, Long id) {
        MemoryFolder f = id == null ? null : folderMapper.selectById(id);
        if (f == null || !f.getSpaceId().equals(spaceId)) throw BizException.notFound("文件夹");
        return f;
    }

    /** 删库时把它的文件夹一起删掉 */
    public void dropFolders(String storeId) {
        folderMapper.delete(new LambdaQueryWrapper<MemoryFolder>().eq(MemoryFolder::getStoreId, storeId));
    }

    /** 校验文件夹属于这个库；0 表示库的根目录 */
    public long checkFolder(MemoryStore store, Long folderId) {
        if (folderId == null || folderId <= 0) return 0L;
        MemoryFolder f = folderMapper.selectById(folderId);
        BizException.check(f != null && f.getStoreId().equals(store.getId()), "文件夹不存在，可能已被删除");
        return folderId;
    }

    /** 每个文件夹在库内的路径（如 /客服域/工单），一次查出整库 */
    public Map<Long, String> folderPaths(String storeId) {
        Map<Long, MemoryFolder> byId = new HashMap<>();
        for (MemoryFolder f : folders(storeId)) byId.put(f.getId(), f);
        Map<Long, String> out = new HashMap<>();
        for (MemoryFolder f : byId.values()) {
            List<String> names = new ArrayList<>();
            MemoryFolder cur = f;
            for (int i = 0; cur != null && i < 32; i++) {
                names.add(0, Storage.safe(cur.getName()));
                cur = cur.getParentId() == null || cur.getParentId() <= 0 ? null : byId.get(cur.getParentId());
            }
            out.put(f.getId(), "/" + String.join("/", names));
        }
        return out;
    }

    /** 文件夹及其所有子孙文件夹的 id */
    public Set<Long> subtree(String storeId, long rootId) {
        Map<Long, List<Long>> children = new HashMap<>();
        for (MemoryFolder f : folders(storeId)) children.computeIfAbsent(f.getParentId() == null ? 0L : f.getParentId(), k -> new ArrayList<>()).add(f.getId());
        Set<Long> out = new LinkedHashSet<>();
        ArrayDeque<Long> q = new ArrayDeque<>(List.of(rootId));
        while (!q.isEmpty()) {
            Long id = q.poll();
            if (!out.add(id)) continue;
            q.addAll(children.getOrDefault(id, List.of()));
        }
        return out;
    }

    public MemoryFolder createFolder(MemoryStore store, long parentId, String name, Long userId) {
        BizException.check(KIND_USER.equals(store.getKind()), "大模型记忆库不能建文件夹");
        String n = folderName(name);
        long parent = checkFolder(store, parentId);
        BizException.check(depth(store.getId(), parent) < FOLDER_MAX_DEPTH, "文件夹最多 " + FOLDER_MAX_DEPTH + " 层");
        BizException.check(!siblingExists(store.getId(), parent, n, null), "这一层已经有叫「" + n + "」的文件夹了");
        MemoryFolder f = new MemoryFolder();
        f.setStoreId(store.getId());
        f.setSpaceId(store.getSpaceId());
        f.setParentId(parent);
        f.setName(n);
        f.setCreatedBy(userId);
        folderMapper.insert(f);
        return f;
    }

    /** 改名，或移到别的文件夹下（parentId 为 null 表示不移动）；里面所有条目的库内路径跟着变 */
    public MemoryFolder updateFolder(MemoryStore store, MemoryFolder f, String name, Long parentId) {
        String n = name == null ? f.getName() : folderName(name);
        long parent = parentId == null ? (f.getParentId() == null ? 0L : f.getParentId()) : checkFolder(store, parentId);
        if (parent > 0) {
            BizException.check(!subtree(store.getId(), f.getId()).contains(parent), "不能把文件夹移到它自己或它的子文件夹里");
            BizException.check(depth(store.getId(), parent) + height(store.getId(), f.getId()) <= FOLDER_MAX_DEPTH, "移过去会超过 " + FOLDER_MAX_DEPTH + " 层");
        }
        if (n.equals(f.getName()) && parent == (f.getParentId() == null ? 0L : f.getParentId())) return f;
        BizException.check(!siblingExists(store.getId(), parent, n, f.getId()), "目标位置已经有叫「" + n + "」的文件夹了");
        f.setName(n);
        f.setParentId(parent);
        folderMapper.updateById(f);
        relocate(store, subtree(store.getId(), f.getId()));
        return f;
    }

    /** 删除文件夹：里面的条目和子文件夹移到上一级（重名的子文件夹自动加编号），不删除任何条目。返回 {条目数, 子文件夹数} */
    public int[] deleteFolder(MemoryStore store, MemoryFolder f) {
        long parent = f.getParentId() == null ? 0L : f.getParentId();
        Set<Long> moved = new LinkedHashSet<>(subtree(store.getId(), f.getId()));
        moved.remove(f.getId());
        List<MemoryFolder> children = folderMapper.selectList(new LambdaQueryWrapper<MemoryFolder>()
                .eq(MemoryFolder::getStoreId, store.getId()).eq(MemoryFolder::getParentId, f.getId()));
        folderMapper.deleteById(f.getId());
        for (MemoryFolder c : children) {
            c.setName(freeName(store.getId(), parent, c.getName(), c.getId()));
            c.setParentId(parent);
            folderMapper.updateById(c);
        }
        List<MemoryDoc> docs = docMapper.selectList(new LambdaQueryWrapper<MemoryDoc>()
                .eq(MemoryDoc::getStoreId, store.getId()).eq(MemoryDoc::getFolderId, f.getId()));
        Map<Long, String> paths = folderPaths(store.getId());
        for (MemoryDoc d : docs) moveDoc(store, d, parent, paths);
        relocate(store, moved);
        return new int[]{docs.size(), children.size()};
    }

    /** 把条目移到某个文件夹（0 = 根目录）。返回实际移动了几条 */
    public int moveDocs(MemoryStore store, List<MemoryDoc> docs, long folderId) {
        long target = checkFolder(store, folderId);
        Map<Long, String> paths = folderPaths(store.getId());
        int n = 0;
        for (MemoryDoc d : docs) if (moveDoc(store, d, target, paths)) n++;
        return n;
    }

    /** 这些文件夹里的条目按文件夹现在的位置重算库内路径（文件夹改名 / 移动之后） */
    private void relocate(MemoryStore store, Set<Long> folderIds) {
        if (folderIds.isEmpty()) return;
        Map<Long, String> paths = folderPaths(store.getId());
        for (MemoryDoc d : docMapper.selectList(new LambdaQueryWrapper<MemoryDoc>()
                .eq(MemoryDoc::getStoreId, store.getId()).in(MemoryDoc::getFolderId, folderIds))) {
            moveDoc(store, d, d.getFolderId(), paths);
        }
    }

    /**
     * 移动一条：改 folder_id 和库内路径（文件名不变），挪磁盘上的 .md，重建索引好让检索结果里的路径跟着变。
     * 不算内容修改：不加版本、不留版本记录，也不改「更新时间」。
     */
    private boolean moveDoc(MemoryStore store, MemoryDoc d, long folderId, Map<Long, String> paths) {
        String oldPath = d.getPath() == null ? "" : d.getPath();
        String fileName = oldPath.isEmpty() ? Storage.safe(d.getTitle()) + ".md" : oldPath.substring(oldPath.lastIndexOf('/') + 1);
        String wanted = (folderId > 0 ? paths.getOrDefault(folderId, "") : "") + "/" + fileName;
        long curFolder = d.getFolderId() == null ? 0L : d.getFolderId();
        if (curFolder == folderId && wanted.equals(oldPath)) return false;
        String newPath = wanted.equals(oldPath) ? oldPath : uniquePath(d.getStoreId(), wanted, d.getCategory(), d.getTitle(), d.getId());
        docMapper.update(null, new LambdaUpdateWrapper<MemoryDoc>().eq(MemoryDoc::getId, d.getId())
                .set(MemoryDoc::getFolderId, folderId).set(MemoryDoc::getPath, newPath).setSql("updated_at = updated_at"));
        d.setFolderId(folderId);
        if (!newPath.equals(oldPath)) {
            MemoryDoc full = d.getContent() == null ? docMapper.selectById(d.getId()) : d;
            full.setFolderId(folderId);
            full.setPath(newPath);
            d.setPath(newPath);
            deleteFile(d.getSpaceId(), d.getStoreId(), oldPath);
            writeFile(full);
            indexService.indexMemory(full, store, oldPath);
            d.setIndexStatus(full.getIndexStatus());
            d.setChunkCount(full.getChunkCount());
        }
        return true;
    }

    private static String folderName(String name) {
        String n = name == null ? "" : name.trim().replaceAll("\\s+", " ");
        BizException.check(!n.isEmpty(), "请填写文件夹名称");
        BizException.check(n.length() <= 64, "文件夹名称最多 64 个字");
        BizException.check(!n.matches(".*[/\\\\\\p{Cntrl}].*"), "文件夹名称里不能有 / 或 \\");
        BizException.check(!n.equals(".") && !n.equals(".."), "文件夹名称不能是 . 或 ..");
        return n;
    }

    private boolean siblingExists(String storeId, long parentId, String name, Long selfId) {
        LambdaQueryWrapper<MemoryFolder> w = new LambdaQueryWrapper<MemoryFolder>()
                .eq(MemoryFolder::getStoreId, storeId).eq(MemoryFolder::getParentId, parentId).eq(MemoryFolder::getName, name);
        if (selfId != null) w.ne(MemoryFolder::getId, selfId);
        return folderMapper.selectCount(w) > 0;
    }

    private String freeName(String storeId, long parentId, String name, Long selfId) {
        if (!siblingExists(storeId, parentId, name, selfId)) return name;
        for (int i = 2; i < 1000; i++) {
            String suffix = "（" + i + "）";
            String c = (name.length() + suffix.length() > 64 ? name.substring(0, 64 - suffix.length()) : name) + suffix;
            if (!siblingExists(storeId, parentId, c, selfId)) return c;
        }
        return name + System.currentTimeMillis() % 100000;
    }

    /** 第几层：根目录下的文件夹是 1；0 = 根目录本身 */
    private int depth(String storeId, long folderId) {
        Map<Long, Long> parentOf = new HashMap<>();
        for (MemoryFolder f : folders(storeId)) parentOf.put(f.getId(), f.getParentId() == null ? 0L : f.getParentId());
        int d = 0;
        Long cur = folderId;
        while (cur != null && cur > 0 && d < 64) {
            d++;
            cur = parentOf.get(cur);
        }
        return d;
    }

    /** 文件夹自己加上最深一层子文件夹，一共几层（没有子文件夹 = 1） */
    private int height(String storeId, long folderId) {
        Map<Long, List<Long>> children = new HashMap<>();
        for (MemoryFolder f : folders(storeId)) children.computeIfAbsent(f.getParentId() == null ? 0L : f.getParentId(), k -> new ArrayList<>()).add(f.getId());
        return heightOf(children, folderId, 0);
    }

    private static int heightOf(Map<Long, List<Long>> children, long id, int guard) {
        if (guard > 64) return 1;
        int h = 0;
        for (Long c : children.getOrDefault(id, List.of())) h = Math.max(h, heightOf(children, c, guard + 1));
        return h + 1;
    }

    // ------------------------------------------------------------------ 用户库 → 大模型库

    /** 全量对账：把用户记忆库拷贝到大模型记忆库。纯机械拷贝，不调用模型。 */
    public SyncResult syncUserToLlm(String spaceId) {
        int copied = 0, refreshed = 0, archived = 0;
        List<long[]> diverged = new ArrayList<>();
        List<String> userStores = storeIds(spaceId, KIND_USER);
        if (userStores.isEmpty()) return new SyncResult(0, 0, 0, diverged);
        List<MemoryDoc> userDocs = docMapper.selectList(new LambdaQueryWrapper<MemoryDoc>()
                .eq(MemoryDoc::getSpaceId, spaceId).in(MemoryDoc::getStoreId, userStores));
        for (MemoryDoc u : userDocs) {
            int r = copyOne(u);
            if (r == 1) copied++;
            else if (r == 2) refreshed++;
            else if (r == 3) archived++;
            else if (r == 4) {
                MemoryDoc l = llmCopy(u);
                if (l != null) diverged.add(new long[]{u.getId(), l.getId()});
            }
        }
        return new SyncResult(copied, refreshed, archived, diverged);
    }

    private MemoryDoc llmCopy(MemoryDoc userDoc) {
        return docMapper.selectOne(new LambdaQueryWrapper<MemoryDoc>()
                .eq(MemoryDoc::getOriginDocId, userDoc.getId()).ne(MemoryDoc::getStatus, "rejected")
                .orderByDesc(MemoryDoc::getId).last("limit 1"));
    }

    /**
     * 把一条用户记忆同步到大模型库。返回 0=无需处理 1=新拷贝 2=刷新了未改动的拷贝 3=归档 4=双方都改过（需模型合并）
     */
    private int copyOne(MemoryDoc u) {
        try {
            MemoryStore llm = defaultStore(u.getSpaceId(), KIND_LLM);
            MemoryDoc l = llmCopy(u);
            boolean userActive = "active".equals(u.getStatus());
            if (l == null) {
                if (!userActive) return 0;
                createDoc(llm, new DocInput(u.getTitle(), u.getPath(), u.getContent(), u.getCategory(), Json.strings(u.getTags()),
                        "copied", u.getScopeUserId(), BigDecimal.ONE, "active", u.getId(), u.getVersion()), AGENT_OPERATOR, "user-doc:" + u.getId());
                return 1;
            }
            boolean untouched = "copied".equals(l.getSource());
            if (!userActive) {
                if (untouched && !"archived".equals(l.getStatus())) {
                    setStatus(l, "archived", "update", "用户记忆库中的原条目已停用", AGENT_OPERATOR, "user-doc:" + u.getId());
                    return 3;
                }
                return 0;
            }
            if (l.getOriginVersion() != null && l.getOriginVersion().equals(u.getVersion()) && !"archived".equals(l.getStatus())) return 0;
            if (untouched) {
                updateDoc(l, new DocInput(u.getTitle(), null, u.getContent(), u.getCategory(), Json.strings(u.getTags()), "copied",
                        null, null, "active", null, u.getVersion()), "copy", "用户记忆库条目更新，刷新拷贝", AGENT_OPERATOR, "user-doc:" + u.getId());
                return 2;
            }
            return 4;
        } catch (Exception e) {
            log.warn("copy user memory {} to llm store failed: {}", u.getId(), e.getMessage());
            return 0;
        }
    }

    // ------------------------------------------------------------------ 辅助

    private void revision(MemoryDoc d, String changeType, String reason, String operator, String sourceRef) {
        MemoryRevision r = new MemoryRevision();
        r.setDocId(d.getId());
        r.setStoreId(d.getStoreId());
        r.setVersion(d.getVersion());
        r.setTitle(d.getTitle());
        r.setContent(d.getContent());
        r.setChangeType(changeType);
        r.setReason(reason == null ? null : (reason.length() > 1000 ? reason.substring(0, 1000) : reason));
        r.setSourceRef(sourceRef);
        r.setOperator(operator);
        revisionMapper.insert(r);
    }

    private String uniquePath(String storeId, String wanted, String category, String title, Long selfId) {
        String p = wanted == null || wanted.isBlank() ? "/" + category + "/" + Storage.safe(title) + ".md" : wanted.trim().replace('\\', '/');
        if (!p.startsWith("/")) p = "/" + p;
        if (p.length() > 480) p = p.substring(0, 480);
        String base = p, ext = "";
        int dot = p.lastIndexOf('.');
        if (dot > p.lastIndexOf('/')) {
            base = p.substring(0, dot);
            ext = p.substring(dot);
        }
        String candidate = p;
        for (int i = 2; i < 200; i++) {
            LambdaQueryWrapper<MemoryDoc> w = new LambdaQueryWrapper<MemoryDoc>()
                    .eq(MemoryDoc::getStoreId, storeId).eq(MemoryDoc::getPath, candidate);
            if (selfId != null) w.ne(MemoryDoc::getId, selfId);
            if (docMapper.selectCount(w) == 0) return candidate;
            candidate = base + "-" + i + ext;
        }
        return base + "-" + System.currentTimeMillis() + ext;
    }

    /** 同时落一份 .md 到 data/memory/<space>/<store>/，便于导出与关键词索引 */
    private void writeFile(MemoryDoc d) {
        try {
            Path f = Storage.within(storage.memoryDir(d.getSpaceId(), d.getStoreId()), d.getPath());
            Files.createDirectories(f.getParent());
            Files.writeString(f, d.getContent() == null ? "" : d.getContent(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.debug("write memory file failed: {}", e.getMessage());
        }
    }

    private void deleteFile(String spaceId, String storeId, String path) {
        try {
            Files.deleteIfExists(Storage.within(storage.memoryDir(spaceId, storeId), path));
        } catch (Exception ignored) {
        }
    }
}
