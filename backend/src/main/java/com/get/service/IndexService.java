package com.get.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.Json;
import com.get.entity.BiEntities.MetricDef;
import com.get.entity.OpsEntities.MemoryDoc;
import com.get.entity.OpsEntities.MemoryStore;
import com.get.entity.PluginEntities.Skill;
import com.get.entity.PluginEntities.TableMeta;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.MemoryDocMapper;
import com.get.mapper.Mappers.MetricDefMapper;
import com.get.mapper.Mappers.SkillMapper;
import com.get.mapper.Mappers.TableMetaMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 向量索引：指标 / 数据表 / Skill / 记忆条目统一写入 Milvus 集合 get_knowledge（由执行器做 embedding）。
 * kind = metric | table | skill | memory；owner = user | llm | system；status = active | candidate。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IndexService {
    private final ExecutorClient executor;
    private final Storage storage;
    private final MetricDefMapper metricMapper;
    private final TableMetaMapper tableMapper;
    private final SkillMapper skillMapper;
    private final MemoryDocMapper docMapper;

    // ------------------------------------------------------------------ 指标

    public void indexMetric(MetricDef m) {
        String status = "indexed";
        try {
            if (!"active".equals(m.getStatus()) && !"draft".equals(m.getStatus())) {
                deleteQuiet("metric", "metric", String.valueOf(m.getId()));
                status = "skipped";
            } else {
                StringBuilder t = new StringBuilder();
                t.append("指标：").append(m.getName()).append("（").append(m.getCode()).append("）\n");
                List<String> syn = Json.strings(m.getSynonyms());
                if (!syn.isEmpty()) t.append("别名：").append(String.join("、", syn)).append("\n");
                if (notBlank(m.getCaliber())) t.append("业务口径：").append(m.getCaliber()).append("\n");
                if (notBlank(m.getDomain())) t.append("所属域：").append(m.getDomain()).append("\n");
                List<String> dims = Json.strings(m.getDimensions());
                if (!dims.isEmpty()) t.append("维度：").append(String.join("、", dims)).append("\n");
                List<String> tables = Json.strings(m.getSourceTables());
                if (!tables.isEmpty()) t.append("来源表：").append(String.join("、", tables)).append("\n");
                if (notBlank(m.getUnit())) t.append("单位：").append(m.getUnit()).append("\n");

                ObjectNode meta = (ObjectNode) Json.tree(m);
                meta.remove(List.of("spaceId", "indexStatus", "createdAt", "updatedAt", "createdBy", "updatedBy", "useCount"));
                String sql = m.getCaliberSql();
                if (sql != null && sql.length() > 8000) {
                    meta.put("caliberSql", sql.substring(0, 8000));
                    meta.put("caliberSqlTruncated", true);
                }
                ObjectNode body = base(m.getSpaceId(), "metric", "metric", "system", String.valueOf(m.getId()), m.getName(),
                        m.getCode(), t.toString(), "active");
                body.set("meta", meta);
                executor.post("/embed/index", body, 120);
            }
        } catch (Exception e) {
            log.warn("index metric {} failed: {}", m.getId(), e.getMessage());
            status = "failed";
        }
        metricMapper.update(null, new LambdaUpdateWrapper<MetricDef>().eq(MetricDef::getId, m.getId())
                .set(MetricDef::getIndexStatus, status));
        m.setIndexStatus(status);
    }

    public void deleteMetric(MetricDef m) {
        deleteQuiet("metric", "metric", String.valueOf(m.getId()));
    }

    // ------------------------------------------------------------------ 数据表

    public void indexTable(TableMeta t, ToolPlugin p) {
        String status = "indexed";
        try {
            if (!Boolean.TRUE.equals(t.getEnabled())) {
                deleteQuiet("table", String.valueOf(t.getPluginId()), String.valueOf(t.getId()));
                status = "skipped";
            } else {
                String full = t.getDbName() + "." + t.getTableName();
                StringBuilder sb = new StringBuilder("数据表 ").append(full);
                if (notBlank(t.getTableComment())) sb.append("：").append(t.getTableComment());
                sb.append("\n字段：");
                if (t.getColumnsJson() != null && t.getColumnsJson().isArray()) {
                    for (JsonNode c : t.getColumnsJson()) {
                        if (sb.length() > 3500) break;
                        sb.append(c.path("name").asText());
                        String cm = c.path("comment").asText("");
                        if (!cm.isBlank()) sb.append("(").append(cm.length() > 24 ? cm.substring(0, 24) : cm).append(")");
                        sb.append("、");
                    }
                }
                ObjectNode meta = Json.obj();
                meta.put("plugin_id", t.getPluginId());
                meta.put("server_key", p == null ? "" : p.getPluginKey());
                meta.put("database", t.getDbName());
                meta.put("table", t.getTableName());
                meta.put("comment", t.getTableComment());
                meta.put("time_column", t.getTimeColumn());
                meta.put("row_count", t.getRowCount());
                ObjectNode body = base(t.getSpaceId(), "table", String.valueOf(t.getPluginId()), "system", String.valueOf(t.getId()),
                        full, full, sb.toString(), "active");
                body.set("meta", meta);
                executor.post("/embed/index", body, 120);
            }
        } catch (Exception e) {
            log.warn("index table {} failed: {}", t.getId(), e.getMessage());
            status = "failed";
        }
        tableMapper.update(null, new LambdaUpdateWrapper<TableMeta>().eq(TableMeta::getId, t.getId())
                .set(TableMeta::getIndexStatus, status));
        t.setIndexStatus(status);
    }

    public void deleteTable(TableMeta t) {
        deleteQuiet("table", String.valueOf(t.getPluginId()), String.valueOf(t.getId()));
    }

    // ------------------------------------------------------------------ Skill

    public void indexSkill(Skill s, String content) {
        String status = "indexed";
        try {
            if (!Boolean.TRUE.equals(s.getEnabled())) {
                deleteQuiet("skill", "skill", s.getId());
                status = "skipped";
            } else {
                String text = "Skill：" + s.getName() + "\n适用场景：" + nz(s.getDescription())
                        + "\n触发词：" + String.join("、", Json.strings(s.getTriggerWords()))
                        + "\n" + (content == null ? "" : content.substring(0, Math.min(600, content.length())));
                ObjectNode body = base(s.getSpaceId(), "skill", "skill", "system", s.getId(), s.getName(), s.getName(), text, "active");
                body.set("meta", Json.obj().put("id", s.getId()).put("name", s.getName()).put("category", s.getCategory()));
                executor.post("/embed/index", body, 120);
            }
        } catch (Exception e) {
            log.warn("index skill {} failed: {}", s.getId(), e.getMessage());
            status = "failed";
        }
        skillMapper.update(null, new LambdaUpdateWrapper<Skill>().eq(Skill::getId, s.getId()).set(Skill::getIndexStatus, status));
        s.setIndexStatus(status);
    }

    public void deleteSkill(Skill s) {
        deleteQuiet("skill", "skill", s.getId());
    }

    // ------------------------------------------------------------------ 记忆条目

    /** active / candidate 状态的条目进入向量库；其余状态从向量库移除 */
    public void indexMemory(MemoryDoc d, MemoryStore store) {
        indexMemory(d, store, null);
    }

    /** oldPath：条目换了库内路径（改了路径、移到别的文件夹）时传旧路径，关键词索引里旧路径那一项一并去掉 */
    public void indexMemory(MemoryDoc d, MemoryStore store, String oldPath) {
        String status = "indexed";
        int chunks = 0;
        String err = null;
        try {
            boolean searchable = "active".equals(d.getStatus()) || "candidate".equals(d.getStatus());
            if (!searchable || d.getContent() == null || d.getContent().isBlank()) {
                deleteQuiet("memory", d.getStoreId(), String.valueOf(d.getId()));
                status = "skipped";
            } else {
                ObjectNode meta = Json.obj();
                meta.put("category", d.getCategory());
                meta.set("tags", d.getTags() == null ? Json.arr() : d.getTags());
                meta.put("source", d.getSource());
                meta.put("version", d.getVersion());
                meta.put("origin_doc_id", d.getOriginDocId());
                meta.put("scope_user_id", d.getScopeUserId());
                if (d.getConfidence() != null) meta.put("confidence", d.getConfidence());
                ObjectNode body = base(d.getSpaceId(), "memory", d.getStoreId(), store.getKind(), String.valueOf(d.getId()),
                        d.getTitle(), d.getPath(), d.getContent(), d.getStatus());
                body.set("meta", meta);
                body.put("store_dir", storage.memoryDir(d.getSpaceId(), d.getStoreId()).toString());
                if (oldPath != null && !oldPath.equals(d.getPath())) body.put("old_path", oldPath);
                chunks = executor.post("/embed/index", body, 180).path("chunks").asInt();
            }
        } catch (Exception e) {
            log.warn("index memory doc {} failed: {}", d.getId(), e.getMessage());
            status = "failed";
            err = e.getMessage() == null ? e.toString() : e.getMessage();
            if (err.length() > 1000) err = err.substring(0, 1000);
        }
        docMapper.update(null, new LambdaUpdateWrapper<MemoryDoc>().eq(MemoryDoc::getId, d.getId())
                .set(MemoryDoc::getIndexStatus, status).set(MemoryDoc::getChunkCount, chunks).set(MemoryDoc::getIndexError, err));
        d.setIndexStatus(status);
        d.setChunkCount(chunks);
        d.setIndexError(err);
    }

    public void deleteMemory(MemoryDoc d) {
        // 连同关键词索引里这条的路径一起去掉
        try {
            executor.post("/embed/delete", Json.obj().put("kind", "memory").put("store_id", d.getStoreId()).put("ref_id", String.valueOf(d.getId()))
                    .put("store_dir", storage.memoryDir(d.getSpaceId(), d.getStoreId()).toString()).put("path", d.getPath()), 30);
        } catch (Exception e) {
            log.warn("delete index memory:{} failed: {}", d.getId(), e.getMessage());
        }
    }

    // ------------------------------------------------------------------ 检索

    public JsonNode search(String spaceId, String query, List<String> kinds, List<String> storeIds, List<String> statuses, int topK) {
        ObjectNode body = Json.obj();
        body.put("space_id", spaceId);
        body.put("query", query);
        if (kinds != null && !kinds.isEmpty()) body.set("kinds", Json.arr(kinds));
        if (storeIds != null && !storeIds.isEmpty()) body.set("store_ids", Json.arr(storeIds));
        if (statuses != null && !statuses.isEmpty()) body.set("statuses", Json.arr(statuses));
        body.put("top_k", topK <= 0 ? 8 : topK);
        return executor.post("/embed/search", body, 60);
    }

    // ------------------------------------------------------------------ 辅助

    private ObjectNode base(String spaceId, String kind, String storeId, String owner, String refId, String title,
                            String path, String text, String status) {
        ObjectNode b = Json.obj();
        b.put("space_id", spaceId);
        b.put("kind", kind);
        b.put("store_id", storeId);
        b.put("owner", owner);
        b.put("ref_id", refId);
        b.put("title", title);
        b.put("path", path);
        b.put("text", text);
        b.put("status", status);
        return b;
    }

    private void deleteQuiet(String kind, String storeId, String refId) {
        try {
            executor.post("/embed/delete", Json.obj().put("kind", kind).put("store_id", storeId).put("ref_id", refId), 30);
        } catch (Exception e) {
            log.warn("delete index {}:{} failed: {}", kind, refId, e.getMessage());
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }
}
