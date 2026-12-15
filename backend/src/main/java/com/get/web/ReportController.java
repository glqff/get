package com.get.web;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.common.R;
import com.get.config.AppProperties;
import com.get.entity.BiEntities.Favorite;
import com.get.entity.BiEntities.Report;
import com.get.entity.BiEntities.ReportFolder;
import com.get.entity.OpsEntities.MessageChannel;
import com.get.mapper.Mappers.FavoriteMapper;
import com.get.mapper.Mappers.ReportFolderMapper;
import com.get.mapper.Mappers.ReportMapper;
import com.get.service.AgentService;
import com.get.service.ChannelService;
import com.get.service.ExecutorClient;
import com.get.service.ModelService;
import com.get.service.ReportFilters;
import com.get.service.ReportMetricService;
import com.get.service.SpaceService;
import com.get.service.UsageRecorder;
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

import java.text.Collator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 报表：用户把收藏夹里的图表 / 表格 / 文本自由组合。
 * 报表属于创建人；status=published 时空间内其他成员可只读查看。
 */
@RestController
@RequestMapping("/api/reports")
@RequiredArgsConstructor
@RequirePerm(Perm.FAVORITE_USE)
public class ReportController {
    /** 一个空间最多建多少个报表文件夹 */
    private static final int MAX_FOLDERS = 200;

    private final ReportMapper reportMapper;
    private final ReportFolderMapper folderMapper;
    private final FavoriteMapper favoriteMapper;
    private final ModelService modelService;
    private final AgentService agentService;
    private final ChannelService channelService;
    private final SpaceService spaceService;
    private final UsageRecorder usageRecorder;
    private final ExecutorClient executor;
    private final AppProperties props;
    private final ReportMetricService metricWidgets;

    /**
     * 报表列表：[{...report, owner, itemCount, mine}]。
     * scope=mine 只要自己的（我的报表、把收藏加入报表）；不传时是「自己的 + 空间内已发布的」（首页旧版、对外 MCP 沿用）。
     * scope=mine 时每项多一个 widgetNames：各组件显示的名字，「我的报表」页按组件名搜索用。
     */
    @GetMapping
    public R<List<ObjectNode>> list(@RequestParam(required = false) String scope) {
        Long userId = UserContext.userId();
        boolean onlyMine = "mine".equals(scope);
        LambdaQueryWrapper<Report> w = new LambdaQueryWrapper<Report>().eq(Report::getSpaceId, UserContext.spaceId());
        if (onlyMine) w.eq(Report::getOwnerId, userId);
        else w.and(x -> x.eq(Report::getOwnerId, userId).or().eq(Report::getStatus, "published"));
        List<Report> reports = reportMapper.selectList(w.orderByDesc(Report::getUpdatedAt).orderByDesc(Report::getId));
        Map<Long, String> favTitles = onlyMine ? favoriteTitles(reports, userId) : Map.of();
        List<ObjectNode> out = new ArrayList<>();
        Map<Long, ObjectNode> owners = new HashMap<>();
        for (Report r : reports) {
            ObjectNode o = (ObjectNode) Json.tree(r);
            o.remove("style");
            o.put("stylePreset", presetOf(r));
            o.set("owner", owners.computeIfAbsent(r.getOwnerId(), this::ownerBrief));
            o.put("itemCount", r.getLayout() != null && r.getLayout().isArray() ? r.getLayout().size() : 0);
            o.put("mine", Objects.equals(r.getOwnerId(), userId));
            if (onlyMine) o.set("widgetNames", Json.arr(widgetNames(r, favTitles)));
            out.add(o);
        }
        return R.ok(out);
    }

    /** 这些报表引用到的、属于这个人的收藏：id → 标题 */
    private Map<Long, String> favoriteTitles(List<Report> reports, Long userId) {
        Set<Long> ids = new HashSet<>();
        for (Report r : reports) {
            if (r.getLayout() == null || !r.getLayout().isArray()) continue;
            for (JsonNode it : r.getLayout()) {
                long fid = it.path("favoriteId").asLong(0);
                if (fid > 0) ids.add(fid);
            }
        }
        Map<Long, String> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        for (Favorite f : favoriteMapper.selectList(new LambdaQueryWrapper<Favorite>()
                .select(Favorite::getId, Favorite::getTitle)
                .eq(Favorite::getSpaceId, UserContext.spaceId()).eq(Favorite::getUserId, userId).in(Favorite::getId, ids))) {
            if (f.getTitle() != null) out.put(f.getId(), f.getTitle());
        }
        return out;
    }

    /** 报表里每个组件显示的名字：自己起的标题优先，没有就用收藏的标题 / 文本的第一行 / 放进来的指标名（最多 60 个） */
    private static List<String> widgetNames(Report r, Map<Long, String> favTitles) {
        List<String> out = new ArrayList<>();
        if (r.getLayout() == null || !r.getLayout().isArray()) return out;
        for (JsonNode it : r.getLayout()) {
            if (out.size() >= 60) break;
            String type = it.path("type").asText("favorite");
            String name = it.path("title").asText("").trim();
            if (name.isEmpty()) {
                if ("text".equals(type)) name = firstLine(it.path("options").path("text").asText(""));
                else if ("metric".equals(type)) name = metricNames(it);
                else if (!"section".equals(type)) name = favTitles.getOrDefault(it.path("favoriteId").asLong(0), "");
            }
            if (name != null && !name.isBlank()) out.add(cut(name.trim(), 80));
        }
        return out;
    }

    /**
     * 报表广场：空间里所有人已发布的报表（草稿只在作者自己的「我的报表」里）。
     * q 按空格拆成几个词，每个词都要在标题、描述、作者、组件标题 / 文本、AI 总结里至少出现一处；
     * who=mine / others 只看自己或别人发布的。按匹配程度排序，同分按更新时间。
     * folder=文件夹 id 时只看这个文件夹里的；不传时是广场首页：默认只列不在文件夹里的报表，
     * 搜索或按作者筛选时把文件夹里的也一起找出来（每项带 folder）。
     * 返回 {items, total（已发布总数）, authors:[{id, displayName, count}], scope:{total, mine}（当前范围的数量，给筛选按钮用）,
     * rootCount（不在文件夹里的报表数）, folders:[{id, name, count, mine, canEdit, creator}], folder（当前文件夹或 null）}。
     */
    @GetMapping("/plaza")
    public R<ObjectNode> plaza(@RequestParam(required = false) String q, @RequestParam(required = false) String who,
                               @RequestParam(required = false) Long folder) {
        Long userId = UserContext.userId();
        boolean manager = canManage();
        Map<Long, ReportFolder> folders = folderMap(UserContext.spaceId());
        ReportFolder cur = null;
        if (folder != null) {
            cur = folders.get(folder);
            if (cur == null) throw BizException.notFound("文件夹");
        }
        List<Report> reports = reportMapper.selectList(new LambdaQueryWrapper<Report>()
                .eq(Report::getSpaceId, UserContext.spaceId()).eq(Report::getStatus, "published")
                .orderByDesc(Report::getUpdatedAt).orderByDesc(Report::getId).last("limit 500"));

        // 组件引用的收藏：标题用来搜索，类型用来统计组成（只取作者自己的收藏，和详情页一致）
        Set<Long> favIds = new HashSet<>();
        for (Report r : reports) {
            if (r.getLayout() == null || !r.getLayout().isArray()) continue;
            for (JsonNode it : r.getLayout()) {
                long fid = it.path("favoriteId").asLong(0);
                if (fid > 0) favIds.add(fid);
            }
        }
        Map<Long, Favorite> favs = new HashMap<>();
        if (!favIds.isEmpty()) {
            for (Favorite f : favoriteMapper.selectList(new LambdaQueryWrapper<Favorite>()
                    .select(Favorite::getId, Favorite::getUserId, Favorite::getTitle, Favorite::getItemType)
                    .eq(Favorite::getSpaceId, UserContext.spaceId()).in(Favorite::getId, favIds))) {
                favs.put(f.getId(), f);
            }
        }

        List<String> terms = new ArrayList<>();
        if (q != null) {
            for (String t : q.trim().toLowerCase().split("\\s+")) {
                if (!t.isBlank() && terms.size() < 8) terms.add(cut(t, 50));
            }
        }
        Map<Long, ObjectNode> owners = new HashMap<>();
        Map<Long, int[]> authorCount = new LinkedHashMap<>();
        Map<Long, Integer> folderCount = new HashMap<>();
        int rootCount = 0, scopeTotal = 0, scopeMine = 0;
        // 广场首页搜索或按作者筛选时，文件夹里的报表也一起找
        boolean flat = cur == null && (!terms.isEmpty() || "mine".equals(who) || "others".equals(who));
        List<Object[]> hits = new ArrayList<>();
        for (Report r : reports) {
            boolean mine = Objects.equals(r.getOwnerId(), userId);
            ObjectNode owner = owners.computeIfAbsent(r.getOwnerId(), this::ownerBrief);
            authorCount.computeIfAbsent(r.getOwnerId(), k -> new int[1])[0]++;
            Long fid = r.getFolderId() != null && folders.containsKey(r.getFolderId()) ? r.getFolderId() : null;
            if (fid == null) rootCount++;
            else folderCount.merge(fid, 1, Integer::sum);
            // 范围：在文件夹里只看这个文件夹；首页的筛选按钮按全空间计数
            if (cur != null && !Objects.equals(fid, cur.getId())) continue;
            scopeTotal++;
            if (mine) scopeMine++;
            if (cur == null && !flat && fid != null) continue;
            if ("mine".equals(who) && !mine) continue;
            if ("others".equals(who) && mine) continue;

            List<String> widgetTitles = new ArrayList<>();
            StringBuilder widgetText = new StringBuilder();
            Map<String, Integer> comp = new LinkedHashMap<>();
            if (r.getLayout() != null && r.getLayout().isArray()) {
                for (JsonNode it : r.getLayout()) {
                    String type = it.path("type").asText("favorite");
                    String title = it.path("title").asText("").trim();
                    if ("text".equals(type)) {
                        comp.merge("text", 1, Integer::sum);
                        String text = it.path("options").path("text").asText("");
                        String head = firstLine(text);
                        if (!head.isBlank()) widgetTitles.add(head);
                        widgetText.append(cut(text, 400)).append('\n');
                        continue;
                    }
                    if ("section".equals(type)) {
                        // 层级目录的章节：标题和说明都能搜到
                        if (!title.isBlank()) widgetTitles.add(title);
                        widgetText.append(title).append(' ').append(cut(it.path("desc").asText(""), 200)).append('\n');
                        continue;
                    }
                    if ("metric".equals(type)) {
                        // 指标图表：标题和放进来的指标名都能搜到
                        comp.merge("metric", 1, Integer::sum);
                        String names = metricNames(it);
                        String t = title.isBlank() ? names : title;
                        if (!t.isBlank()) widgetTitles.add(t);
                        widgetText.append(title).append(' ').append(names).append('\n');
                        continue;
                    }
                    Favorite f = favs.get(it.path("favoriteId").asLong(0));
                    if (f == null || !Objects.equals(f.getUserId(), r.getOwnerId())) continue;
                    comp.merge("kpi".equals(type) ? "kpi" : f.getItemType(), 1, Integer::sum);
                    String t = title.isBlank() ? f.getTitle() : title;
                    if (t != null && !t.isBlank()) {
                        widgetTitles.add(t);
                        widgetText.append(t).append('\n');
                    }
                }
            }

            int score = 0;
            List<String> matched = new ArrayList<>();
            if (!terms.isEmpty()) {
                String title = lower(r.getTitle()), desc = lower(r.getDescription()), summary = lower(r.getSummary());
                String ownerText = lower(owner == null ? "" : owner.path("displayName").asText("") + " " + owner.path("username").asText(""));
                String widgets = widgetText.toString().toLowerCase();
                boolean all = true;
                for (String t : terms) {
                    int s = 0;
                    if (title.contains(t)) s += 8;
                    if (desc.contains(t)) s += 4;
                    if (ownerText.contains(t)) {
                        s += 4;
                        addOnce(matched, "作者");
                    }
                    if (widgets.contains(t)) {
                        s += 3;
                        String w = widgetTitles.stream().filter(x -> x.toLowerCase().contains(t)).findFirst().orElse(null);
                        if (w != null) addOnce(matched, "组件「" + cut(w, 30) + "」");
                        else addOnce(matched, "组件里的文字");
                    }
                    if (summary.contains(t)) {
                        s += 1;
                        if (s == 1) addOnce(matched, "AI 总结");
                    }
                    if (s == 0) {
                        all = false;
                        break;
                    }
                    score += s;
                }
                if (!all) continue;
            }

            ObjectNode o = Json.obj();
            o.put("id", r.getId());
            o.put("title", r.getTitle());
            o.put("description", r.getDescription());
            o.set("owner", owner);
            o.put("mine", mine);
            o.put("itemCount", r.getLayout() != null && r.getLayout().isArray() ? r.getLayout().size() : 0);
            ObjectNode c = Json.obj();
            comp.forEach(c::put);
            o.set("composition", c);
            o.set("widgetTitles", Json.arr(widgetTitles.stream().limit(8).toList()));
            o.put("hasSummary", r.getSummary() != null && !r.getSummary().isBlank());
            o.put("summaryPreview", preview(r.getSummary(), 140));
            o.put("stylePreset", presetOf(r));
            o.set("matched", Json.arr(matched));
            o.put("createdAt", r.getCreatedAt() == null ? null : r.getCreatedAt().toString());
            o.put("updatedAt", r.getUpdatedAt() == null ? null : r.getUpdatedAt().toString());
            if (fid == null) o.putNull("folder");
            else o.set("folder", Json.obj().put("id", fid).put("name", folders.get(fid).getName()));
            o.put("canMove", mine || manager);
            o.put("canDelete", mine || manager);
            // 打开记录（删除前的确认里给出，帮助判断还有没有人在用）
            o.put("viewCount", r.getViewCount() == null ? 0 : r.getViewCount());
            o.put("lastViewedAt", r.getLastViewedAt() == null ? null : r.getLastViewedAt().toString());
            hits.add(new Object[]{score, o});
        }
        // 稳定排序：同分保持按更新时间倒序
        hits.sort((a, b) -> Integer.compare((Integer) b[0], (Integer) a[0]));
        ArrayNode items = Json.arr();
        hits.forEach(h -> items.add((ObjectNode) h[1]));
        ArrayNode authors = Json.arr();
        authorCount.forEach((id, n) -> {
            ObjectNode ob = owners.get(id);
            authors.add(Json.obj().put("id", id).put("displayName", ob == null ? "已删除的用户" : ob.path("displayName").asText(""))
                    .put("count", n[0]).put("mine", Objects.equals(id, userId)));
        });
        ObjectNode out = Json.obj();
        out.set("items", items);
        out.put("total", reports.size());
        out.set("authors", authors);
        out.set("scope", Json.obj().put("total", scopeTotal).put("mine", scopeMine));
        out.put("rootCount", rootCount);
        out.put("canManage", manager);
        List<ReportFolder> sorted = new ArrayList<>(folders.values());
        Collator zh = Collator.getInstance(Locale.CHINA);
        sorted.sort((a, b) -> zh.compare(a.getName(), b.getName()));
        ArrayNode fl = Json.arr();
        for (ReportFolder f : sorted) fl.add(folderNode(f, folderCount.getOrDefault(f.getId(), 0), owners));
        out.set("folders", fl);
        if (cur == null) out.putNull("folder");
        else out.set("folder", folderNode(cur, folderCount.getOrDefault(cur.getId(), 0), owners));
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 报表广场的文件夹

    /** 新建文件夹 {name}：空间里能用报表的人都能建；文件夹在空间内共享 */
    @PostMapping("/folders")
    public R<ObjectNode> createFolder(@RequestBody JsonNode body) {
        String spaceId = UserContext.spaceId();
        String name = folderName(body);
        long n = folderMapper.selectCount(new LambdaQueryWrapper<ReportFolder>().eq(ReportFolder::getSpaceId, spaceId));
        BizException.check(n < MAX_FOLDERS, "一个空间最多建 " + MAX_FOLDERS + " 个文件夹");
        checkNameFree(spaceId, name, null);
        ReportFolder f = new ReportFolder();
        f.setSpaceId(spaceId);
        f.setName(name);
        f.setCreatedBy(UserContext.userId());
        folderMapper.insert(f);
        return R.ok(folderNode(f, 0, new HashMap<>()));
    }

    /** 重命名文件夹 {name}：建文件夹的人或空间管理员 */
    @PutMapping("/folders/{fid}")
    public R<ObjectNode> renameFolder(@PathVariable Long fid, @RequestBody JsonNode body) {
        ReportFolder f = editableFolder(fid);
        String name = folderName(body);
        if (!name.equals(f.getName())) {
            checkNameFree(f.getSpaceId(), name, f.getId());
            folderMapper.update(null, new LambdaUpdateWrapper<ReportFolder>().eq(ReportFolder::getId, f.getId()).set(ReportFolder::getName, name));
            f.setName(name);
        }
        long count = reportMapper.selectCount(new LambdaQueryWrapper<Report>().eq(Report::getSpaceId, f.getSpaceId())
                .eq(Report::getFolderId, f.getId()).eq(Report::getStatus, "published"));
        return R.ok(folderNode(f, (int) count, new HashMap<>()));
    }

    /** 删除文件夹：里面的报表（包括作者之后再发布的草稿）回到广场首页，报表本身不删。返回 {moved} */
    @DeleteMapping("/folders/{fid}")
    public R<ObjectNode> deleteFolder(@PathVariable Long fid) {
        ReportFolder f = editableFolder(fid);
        int moved = reportMapper.update(null, new LambdaUpdateWrapper<Report>()
                .eq(Report::getSpaceId, f.getSpaceId()).eq(Report::getFolderId, f.getId())
                .set(Report::getFolderId, null).setSql("updated_at = updated_at"));
        folderMapper.deleteById(f.getId());
        return R.ok(Json.obj().put("moved", moved));
    }

    /**
     * 把报表放进文件夹 {folderId}；folderId 为 null 时移出文件夹，回到广场首页。
     * 报表作者或空间管理员可以移动；移动不算修改报表（更新时间不变）。返回 {id, folder:{id,name}|null}
     */
    @PutMapping("/{id}/folder")
    public R<ObjectNode> moveToFolder(@PathVariable Long id, @RequestBody JsonNode body) {
        Report r = visible(id);
        if (!Objects.equals(r.getOwnerId(), UserContext.userId()) && !canManage()) {
            throw new BizException(403, "只有报表作者或空间管理员可以移动这张报表");
        }
        Long fid = body != null && body.hasNonNull("folderId") ? body.get("folderId").asLong() : null;
        ReportFolder f = null;
        if (fid != null) {
            f = folderMapper.selectById(fid);
            if (f == null || !f.getSpaceId().equals(r.getSpaceId())) throw BizException.notFound("文件夹");
        }
        reportMapper.update(null, new LambdaUpdateWrapper<Report>().eq(Report::getId, r.getId())
                .set(Report::getFolderId, fid).setSql("updated_at = updated_at"));
        ObjectNode out = Json.obj().put("id", r.getId());
        if (f == null) out.putNull("folder");
        else out.set("folder", Json.obj().put("id", f.getId()).put("name", f.getName()));
        return R.ok(out);
    }

    /** 空间管理员（能改别人建的文件夹、移动别人的报表）：有空间设置权限的人 */
    private static boolean canManage() {
        return UserContext.has(Perm.SPACE_EDIT);
    }

    private Map<Long, ReportFolder> folderMap(String spaceId) {
        Map<Long, ReportFolder> m = new LinkedHashMap<>();
        for (ReportFolder f : folderMapper.selectList(new LambdaQueryWrapper<ReportFolder>().eq(ReportFolder::getSpaceId, spaceId))) {
            m.put(f.getId(), f);
        }
        return m;
    }

    /** {id, name, count（里面已发布的报表数）, mine（我建的）, canEdit, creator（建的人的显示名）} */
    private ObjectNode folderNode(ReportFolder f, int count, Map<Long, ObjectNode> owners) {
        boolean mine = Objects.equals(f.getCreatedBy(), UserContext.userId());
        ObjectNode creator = f.getCreatedBy() == null ? null : owners.computeIfAbsent(f.getCreatedBy(), this::ownerBrief);
        return Json.obj().put("id", f.getId()).put("name", f.getName()).put("count", count)
                .put("mine", mine).put("canEdit", mine || canManage())
                .put("creator", creator == null ? "已删除的用户" : creator.path("displayName").asText(""));
    }

    /** 文件夹名：去掉首尾空白、连续空白压成一个，1~40 个字 */
    private static String folderName(JsonNode body) {
        String name = body == null ? "" : body.path("name").asText("").trim().replaceAll("\\s+", " ");
        BizException.check(!name.isEmpty(), "文件夹名称不能为空");
        BizException.check(name.length() <= 40, "文件夹名称最多 40 个字");
        return name;
    }

    private void checkNameFree(String spaceId, String name, Long exceptId) {
        long n = folderMapper.selectCount(new LambdaQueryWrapper<ReportFolder>().eq(ReportFolder::getSpaceId, spaceId)
                .eq(ReportFolder::getName, name).ne(exceptId != null, ReportFolder::getId, exceptId));
        BizException.check(n == 0, "已经有叫「" + name + "」的文件夹了");
    }

    /** 能改的文件夹：建它的人或空间管理员 */
    private ReportFolder editableFolder(Long fid) {
        ReportFolder f = fid == null ? null : folderMapper.selectById(fid);
        if (f == null || !f.getSpaceId().equals(UserContext.spaceId())) throw BizException.notFound("文件夹");
        if (!Objects.equals(f.getCreatedBy(), UserContext.userId()) && !canManage()) {
            throw new BizException(403, "只有建这个文件夹的人或空间管理员可以修改、删除它");
        }
        return f;
    }

    @PostMapping
    public R<Report> create(@RequestBody JsonNode body) {
        String title = body.path("title").asText("").trim();
        BizException.check(!title.isEmpty(), "报表标题不能为空");
        Report r = new Report();
        r.setSpaceId(UserContext.spaceId());
        r.setOwnerId(UserContext.userId());
        r.setTitle(cut(title, 250));
        r.setDescription(cut(body.path("description").asText(""), 1000));
        r.setLayout(body.has("layout") ? sanitizeLayout(body.get("layout")) : Json.arr());
        r.setStatus("draft");
        reportMapper.insert(r);
        return R.ok(r);
    }

    /** {report, items:[{...layout 项, favorite: Favorite 或 null}]} */
    @GetMapping("/{id}")
    public R<ObjectNode> get(@PathVariable Long id) {
        Report r = visible(id);
        reportMapper.touchView(r.getId(), UserContext.userId());
        ObjectNode out = Json.obj();
        ObjectNode rn = (ObjectNode) Json.tree(r);
        rn.set("owner", ownerBrief(r.getOwnerId()));
        rn.put("mine", Objects.equals(r.getOwnerId(), UserContext.userId()));
        // 作者或空间管理员可以删除（页面上据此显示删除按钮）
        rn.put("canDelete", Objects.equals(r.getOwnerId(), UserContext.userId()) || canManage());
        out.set("report", rn);
        ArrayNode items = Json.arr();
        Map<Long, Favorite> favorites = favoritesOf(r);
        if (r.getLayout() != null && r.getLayout().isArray()) {
            for (JsonNode it : r.getLayout()) {
                ObjectNode item = Json.obj();
                if (it.isObject()) item.setAll((ObjectNode) it);
                Favorite f = favorites.get(it.path("favoriteId").asLong(0));
                if (f == null) item.putNull("favorite");
                else item.set("favorite", Json.tree(f));
                items.add(item);
            }
        }
        out.set("items", items);
        return R.ok(out);
    }

    @PutMapping("/{id}")
    public R<Report> update(@PathVariable Long id, @RequestBody JsonNode body) {
        Report r = mine(id);
        if (body.has("title")) {
            String title = body.path("title").asText("").trim();
            BizException.check(!title.isEmpty(), "报表标题不能为空");
            r.setTitle(cut(title, 250));
        }
        if (body.has("description")) r.setDescription(cut(body.path("description").asText(""), 1000));
        if (body.has("layout")) r.setLayout(sanitizeLayout(body.get("layout")));
        // 报表设置（Tab 页、Tab 样式、层级目录、筛选器）：传 null 清空；不传不动。筛选器只保留指向报表里现有组件的绑定
        if (body.has("config")) r.setConfig(sanitizeConfig(body.get("config"), widgetIds(r.getLayout())));
        // 一键美化：传 style 设置方案（null = 回到默认样式）；不传则不动
        if (body.has("style")) r.setStyle(sanitizeStyle(body.get("style")));
        if (body.hasNonNull("status")) {
            String status = body.get("status").asText();
            BizException.check("draft".equals(status) || "published".equals(status), "status 只能是 draft 或 published");
            r.setStatus(status);
        }
        reportMapper.updateById(r);
        return R.ok(r);
    }

    /**
     * 删除报表（比如已经没人用了）：作者，或空间管理员（可以删别人发布到广场的报表）。
     * 报表里引用的收藏不会被删除；删除后不能恢复。
     */
    @DeleteMapping("/{id}")
    public R<Void> delete(@PathVariable Long id) {
        Report r = visible(id);
        if (!Objects.equals(r.getOwnerId(), UserContext.userId()) && !canManage()) {
            throw new BizException(403, "只有报表作者或空间管理员可以删除这张报表");
        }
        reportMapper.deleteById(r.getId());
        return R.ok();
    }

    /** AI 总结报表内容，结果存入 report.summary */
    @PostMapping("/{id}/summary")
    public R<ObjectNode> summary(@PathVariable Long id) {
        String spaceId = UserContext.spaceId();
        Report r = mine(id);
        Map<Long, Favorite> favorites = favoritesOf(r);
        ArrayNode turns = Json.arr();
        if (r.getLayout() != null && r.getLayout().isArray()) {
            for (JsonNode it : r.getLayout()) {
                String type = it.path("type").asText("favorite");
                String title = it.path("title").asText("");
                ObjectNode t = Json.obj();
                if ("text".equals(type)) {
                    // 用户自己写的说明 / 结论：原样交给模型参考
                    String text = it.path("options").path("text").asText("");
                    if (text.isBlank()) continue;
                    t.put("question", title.isBlank() ? "报表作者写的说明" : title);
                    t.put("intent", "text");
                    t.put("answer", cut(text, 3000));
                    turns.add(t);
                    continue;
                }
                if ("section".equals(type)) {
                    // 层级目录的章节：告诉模型后面的组件属于哪一章
                    String desc = it.path("desc").asText("");
                    if (title.isBlank() && desc.isBlank()) continue;
                    t.put("question", "报表章节");
                    t.put("intent", "text");
                    t.put("answer", "接下来的组件属于章节「" + title + "」" + (desc.isBlank() ? "" : "：" + cut(desc, 300)));
                    turns.add(t);
                    continue;
                }
                if ("metric".equals(type)) {
                    // 指标图表：现取一次数（以作者身份），把数据摘要交给模型
                    t.put("question", title.isBlank() ? metricNames(it) : title);
                    t.put("intent", "chart");
                    t.put("answer", metricWidgets.digest(spaceId, it, r.getConfig()));
                    turns.add(t);
                    continue;
                }
                Favorite f = favorites.get(it.path("favoriteId").asLong(0));
                if (f == null) continue;
                t.put("question", title.isBlank() ? f.getTitle() : title);
                t.put("intent", "kpi".equals(type) ? "kpi" : f.getItemType());
                t.put("answer", "kpi".equals(type) ? kpiDigest(f, it.path("options").path("kpis")) : optionsNote(it, r.getConfig()) + digest(f));
                turns.add(t);
            }
        }
        BizException.check(turns.size() > 0, "报表里还没有内容，先从收藏夹添加图表或表格");

        ArrayNode models = modelService.specs(spaceId, null);
        ObjectNode req = Json.obj();
        req.set("models", models);
        req.set("turns", turns);
        req.put("title", r.getTitle());
        req.put("kind", "report");     // 报表导读：短，不逐个组件复述数据
        long t0 = System.currentTimeMillis();
        JsonNode resp = executor.post("/summary", req, 300);
        long dur = System.currentTimeMillis() - t0;
        usageRecorder.record(spaceId, agentService.main(spaceId).getId(), null, null, UserContext.userId(), "api", "summary",
                models.path(0).path("ref").asText(null), resp.path("usage"), dur, "success", null,
                Json.obj().put("reportId", r.getId()));

        String summary = resp.path("summary").asText("");
        BizException.check(!summary.isBlank(), "模型没有返回总结内容，请重试");
        r.setSummary(summary);
        reportMapper.updateById(r);
        ObjectNode out = Json.obj();
        out.put("summary", summary);
        out.put("title", resp.path("title").asText(r.getTitle()));
        out.set("usage", resp.path("usage").isObject() ? resp.get("usage") : Json.obj());
        return R.ok(out);
    }

    /**
     * 报表内容的文字提纲：标题、AI 总结、每个组件的数据摘要（和生成总结时给模型看的是同一份摘要）。
     * 可见性与页面一致（自己的 + 空间内已发布的）；对外的 MCP 服务用它。
     */
    public ObjectNode outline(Long id) {
        Report r = visible(id);
        reportMapper.touchView(r.getId(), UserContext.userId());  // 对外 AI 读取报表也算一次打开
        Map<Long, Favorite> favorites = favoritesOf(r);
        ObjectNode out = Json.obj();
        out.put("id", r.getId());
        out.put("title", r.getTitle());
        out.put("description", r.getDescription());
        out.put("status", r.getStatus());
        out.put("summary", r.getSummary());
        out.put("updated_at", r.getUpdatedAt() == null ? null : r.getUpdatedAt().toString());
        ArrayNode widgets = Json.arr();
        if (r.getLayout() != null && r.getLayout().isArray()) {
            for (JsonNode it : r.getLayout()) {
                String type = it.path("type").asText("favorite");
                String title = it.path("title").asText("");
                ObjectNode w = Json.obj();
                if ("text".equals(type)) {
                    String text = it.path("options").path("text").asText("");
                    if (text.isBlank()) continue;
                    w.put("kind", "text");
                    w.put("title", title.isBlank() ? "说明" : title);
                    w.put("content", cut(text, 3000));
                    widgets.add(w);
                    continue;
                }
                if ("section".equals(type)) {
                    w.put("kind", "section");
                    w.put("title", title);
                    w.put("content", cut(it.path("desc").asText(""), 300));
                    widgets.add(w);
                    continue;
                }
                if ("metric".equals(type)) {
                    // 指标图表：以读取人的身份现取数据（和打开报表页时看到的一致）
                    w.put("kind", "metric");
                    w.put("title", title.isBlank() ? metricNames(it) : title);
                    w.put("content", metricWidgets.digest(r.getSpaceId(), it, r.getConfig()));
                    widgets.add(w);
                    continue;
                }
                Favorite f = favorites.get(it.path("favoriteId").asLong(0));
                if (f == null) continue;
                w.put("kind", "kpi".equals(type) ? "kpi" : f.getItemType());
                w.put("title", title.isBlank() ? f.getTitle() : title);
                w.put("content", "kpi".equals(type) ? kpiDigest(f, it.path("options").path("kpis")) : optionsNote(it, r.getConfig()) + digest(f));
                widgets.add(w);
            }
        }
        out.set("widgets", widgets);
        // 报表筛选器：名称、类型、默认值、绑定了几个组件（各组件的内容已经按默认值筛过）
        ArrayNode filters = Json.arr();
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of(props.getTimezone()));
        for (JsonNode f : r.getConfig() == null ? Json.arr() : r.getConfig().path("filters")) {
            String type = f.path("type").asText("");
            JsonNode def = ReportFilters.sanitizeValue(type, f.path("def"));
            filters.add(Json.obj().put("title", f.path("title").asText("")).put("type", type)
                    .put("default", def == null ? "全部（不筛选）" : ReportFilters.valueText(type, def, today))
                    .put("widgets", f.path("bind").size()));
        }
        if (filters.size() > 0) out.set("filters", filters);
        return out;
    }

    /** 推送到消息通道（默认通道）：有总结推总结，没有则列出各组件标题 */
    @PostMapping("/{id}/push")
    public R<ObjectNode> push(@PathVariable Long id, @RequestBody(required = false) JsonNode body) {
        UserContext.require(Perm.CHANNEL_EDIT);
        String spaceId = UserContext.spaceId();
        Report r = visible(id);
        String channelId = body == null ? "" : body.path("channelId").asText("");
        MessageChannel ch = channelId.isBlank() ? channelService.defaultChannel(spaceId) : channelService.get(spaceId, channelId);
        BizException.check(ch != null, "还没有可用的消息通道，请先在「消息通道」中配置");

        StringBuilder md = new StringBuilder();
        if (r.getSummary() != null && !r.getSummary().isBlank()) {
            md.append(r.getSummary());
        } else {
            if (r.getDescription() != null && !r.getDescription().isBlank()) md.append(r.getDescription()).append("\n\n");
            Map<Long, Favorite> favorites = favoritesOf(r);
            if (r.getLayout() != null && r.getLayout().isArray()) {
                for (JsonNode it : r.getLayout()) {
                    String type = it.path("type").asText("favorite");
                    if ("text".equals(type) || "section".equals(type)) continue;
                    String title = it.path("title").asText("");
                    if ("metric".equals(type)) {
                        md.append("- ").append(title.isBlank() ? metricNames(it) : title).append("（指标图表）\n");
                        continue;
                    }
                    Favorite f = favorites.get(it.path("favoriteId").asLong(0));
                    if (f == null) continue;
                    md.append("- ").append(title.isBlank() ? f.getTitle() : title).append("（")
                            .append("kpi".equals(type) ? "指标卡" : typeName(f.getItemType())).append("）\n");
                }
            }
            if (md.length() == 0) md.append("（报表暂无内容）");
        }
        String chatId = body == null ? null : blankToNull(body.path("chatId").asText(""));
        String link = props.getPublicUrl() + "/reports/" + r.getId();
        ObjectNode sent = channelService.send(ch, chatId, "GET 报表 · " + r.getTitle(), md.toString(), link);
        reportMapper.touchView(r.getId(), UserContext.userId());  // 推送给别人看也算一次打开
        return R.ok(sent);
    }

    // ------------------------------------------------------------------ 辅助

    /** 可见：本人的，或空间内已发布的 */
    private Report visible(Long id) {
        Report r = id == null ? null : reportMapper.selectById(id);
        if (r == null || !r.getSpaceId().equals(UserContext.spaceId())) throw BizException.notFound("报表");
        if (!Objects.equals(r.getOwnerId(), UserContext.userId()) && !"published".equals(r.getStatus())) throw BizException.notFound("报表");
        return r;
    }

    /** 可编辑：只有创建人 */
    private Report mine(Long id) {
        Report r = visible(id);
        if (!Objects.equals(r.getOwnerId(), UserContext.userId())) throw BizException.forbidden();
        return r;
    }

    /** 报表引用的收藏（限定在报表所有者名下） */
    private Map<Long, Favorite> favoritesOf(Report r) {
        Map<Long, Favorite> out = new HashMap<>();
        Set<Long> ids = new LinkedHashSet<>();
        if (r.getLayout() != null && r.getLayout().isArray()) {
            for (JsonNode it : r.getLayout()) {
                long fid = it.path("favoriteId").asLong(0);
                if (fid > 0) ids.add(fid);
            }
        }
        if (ids.isEmpty()) return out;
        List<Favorite> list = favoriteMapper.selectList(new LambdaQueryWrapper<Favorite>()
                .eq(Favorite::getSpaceId, r.getSpaceId()).eq(Favorite::getUserId, r.getOwnerId()).in(Favorite::getId, ids));
        for (Favorite f : list) out.put(f.getId(), f);
        return out;
    }

    /** 组件要不要引用收藏：文本、章节、指标图表（直接用指标管理里的指标取数）不引用 */
    private static boolean needsFavorite(String type) {
        return !"text".equals(type) && !"section".equals(type) && !"metric".equals(type);
    }

    /**
     * layout 只保留约定字段：
     * [{id, type: favorite|text|kpi|section, favoriteId?, tab?, span(1-12), height, title, desc, chartType, hideHeader, options}]
     * favorite / kpi 类型引用的收藏必须是本人的；section 是层级目录的章节（title / desc / options.level）；
     * tab 是所在 Tab 页的 id；options 是用户在搭建时对展示做的干预（系列显隐、排序、Top N、过滤条件、数据标签、列选择、文本内容等）。
     */
    /** 公开给 ChatReportService（把会话整理成报表）用，规则和这里保存报表时完全一样 */
    public ArrayNode sanitizeLayout(JsonNode layout) {
        return sanitizeLayout(layout, false);
    }

    /** lenient=true：引用的收藏不存在 / 不属于自己时丢掉这一项而不是报错（保存美化前的版式备份时用） */
    private ArrayNode sanitizeLayout(JsonNode layout, boolean lenient) {
        ArrayNode out = Json.arr();
        if (layout == null || layout.isNull()) return out;
        BizException.check(layout.isArray(), "layout 必须是数组");
        BizException.check(layout.size() <= 60, "一个报表最多放 60 个组件");
        Set<Long> ids = new LinkedHashSet<>();
        for (JsonNode it : layout) {
            long fid = it.path("favoriteId").asLong(0);
            if (fid > 0 && needsFavorite(it.path("type").asText(""))) ids.add(fid);
        }
        Set<Long> ok = new HashSet<>();
        if (!ids.isEmpty()) {
            List<Favorite> mineFavs = favoriteMapper.selectList(new LambdaQueryWrapper<Favorite>()
                    .select(Favorite::getId, Favorite::getItemType)
                    .eq(Favorite::getSpaceId, UserContext.spaceId()).eq(Favorite::getUserId, UserContext.userId())
                    .in(Favorite::getId, ids));
            for (Favorite f : mineFavs) ok.add(f.getId());
        }
        Set<String> seen = new HashSet<>();
        for (JsonNode it : layout) {
            String type = it.path("type").asText("favorite");
            if (!"text".equals(type) && !"kpi".equals(type) && !"section".equals(type) && !"metric".equals(type)) type = "favorite";
            if (lenient && needsFavorite(type) && !ok.contains(it.path("favoriteId").asLong(0))) continue;
            ObjectNode o = Json.obj();
            String wid = it.path("id").asText("").replaceAll("[^A-Za-z0-9_-]", "");
            if (wid.isEmpty() || wid.length() > 40 || !seen.add(wid)) {
                wid = "w" + Json.uuid().replace("-", "").substring(0, 12);
                seen.add(wid);
            }
            o.put("id", wid);
            o.put("type", type);
            if (needsFavorite(type)) {
                long fid = it.path("favoriteId").asLong(0);
                BizException.check(ok.contains(fid), "收藏不存在或不属于你：" + fid);
                o.put("favoriteId", fid);
            }
            String tab = it.path("tab").asText("").replaceAll("[^A-Za-z0-9_-]", "");
            if (!tab.isEmpty() && tab.length() <= 40) o.put("tab", tab);
            o.put("span", Math.max(1, Math.min(12, it.path("span").asInt(6))));
            o.put("height", Math.max(80, Math.min(900, it.path("height").asInt(300))));
            String title = it.path("title").asText("");
            if (!title.isBlank()) o.put("title", cut(title.trim(), 128));
            String desc = it.path("desc").asText("");
            if (!desc.isBlank()) o.put("desc", cut(desc.trim(), 200));
            String chartType = it.path("chartType").asText("");
            if (!chartType.isBlank()) o.put("chartType", cut(chartType.trim(), 16));
            // 指标图表：柱状 / 折线 / 饼图 / 明细表 / 交叉表
            if ("metric".equals(type)) o.put("chartType", ReportMetricService.CHART_TYPES.contains(chartType) ? chartType : "bar");
            if (it.path("hideHeader").asBoolean(false)) o.put("hideHeader", true);
            ObjectNode opts = sanitizeOptions(it.path("options"));
            if (opts.size() > 0) o.set("options", opts);
            out.add(o);
        }
        return out;
    }

    /** Tab 样式：下划线 / 分割线 / 选中块 / 胶囊滑块 */
    private static final Set<String> TAB_STYLES = Set.of("underline", "divider", "block", "capsule");

    /** 报表里能绑定筛选器的组件（收藏的图表 / 表格、指标图表）的 id：筛选器的绑定只能指向它们 */
    private static Set<String> widgetIds(JsonNode layout) {
        Set<String> ids = new HashSet<>();
        if (layout != null && layout.isArray()) for (JsonNode it : layout) {
            String type = it.path("type").asText("");
            if ("favorite".equals(type) || "metric".equals(type)) ids.add(it.path("id").asText(""));
        }
        return ids;
    }

    /**
     * 报表设置只保留约定字段：{tabs: [{id, title, filters}]（最多 20 个）, tabStyle, toc: {show}, filters: [筛选器]（最多 20 个）}。
     * tabs 是 Tab 页（组件用 tab 字段指向所在的页）；tabs[].filters 是这一页的筛选，对页里含有该字段的组件生效。
     * 顶层的 filters 是报表筛选器（查询控件），各自绑定一部分组件，结构见 ReportFilters。什么都没设时存 null。
     */
    private JsonNode sanitizeConfig(JsonNode in, Set<String> widgetIds) {
        if (in == null || in.isNull()) return null;
        BizException.check(in.isObject(), "config 必须是对象");
        ObjectNode o = Json.obj();
        if (in.path("tabs").isArray()) {
            BizException.check(in.get("tabs").size() <= 20, "一张报表最多 20 个 Tab 页");
            ArrayNode tabs = Json.arr();
            Set<String> seen = new HashSet<>();
            for (JsonNode t : in.get("tabs")) {
                String id = t.path("id").asText("").replaceAll("[^A-Za-z0-9_-]", "");
                if (id.isEmpty() || id.length() > 40 || !seen.add(id)) continue;
                String title = t.path("title").asText("").trim();
                ObjectNode tn = Json.obj().put("id", id).put("title", cut(title.isEmpty() ? "Tab " + (tabs.size() + 1) : title, 30));
                ArrayNode filters = sanitizeFilters(t.path("filters"));
                if (filters.size() > 0) tn.set("filters", filters);
                tabs.add(tn);
            }
            if (tabs.size() > 0) o.set("tabs", tabs);
        }
        String tabStyle = in.path("tabStyle").asText("");
        if (TAB_STYLES.contains(tabStyle)) o.put("tabStyle", tabStyle);
        if (in.path("toc").isObject() && in.path("toc").has("show")) {
            o.set("toc", Json.obj().put("show", in.path("toc").path("show").asBoolean(true)));
        }
        ArrayNode filters = ReportFilters.sanitize(in.path("filters"), widgetIds);
        if (filters.size() > 0) o.set("filters", filters);
        return o.size() == 0 ? null : o;
    }

    /** 过滤条件的运算符：比较、等于、包含、属于（逗号分隔的列表）、为空 / 不为空 */
    private static final Map<String, String> FILTER_OPS = new LinkedHashMap<>();
    static {
        FILTER_OPS.put(">", "大于");
        FILTER_OPS.put(">=", "大于等于");
        FILTER_OPS.put("<", "小于");
        FILTER_OPS.put("<=", "小于等于");
        FILTER_OPS.put("=", "等于");
        FILTER_OPS.put("!=", "不等于");
        FILTER_OPS.put("contains", "包含");
        FILTER_OPS.put("notcontains", "不包含");
        FILTER_OPS.put("in", "属于");
        FILTER_OPS.put("null", "为空");
        FILTER_OPS.put("notnull", "不为空");
    }

    /** 过滤条件：[{field, op, value}]，最多 10 条；为空 / 不为空不需要 value */
    private static ArrayNode sanitizeFilters(JsonNode arr) {
        ArrayNode out = Json.arr();
        if (arr == null || !arr.isArray()) return out;
        for (JsonNode f : arr) {
            if (out.size() >= 10) break;
            String field = f.path("field").asText("").trim();
            String op = f.path("op").asText("");
            if (field.isEmpty() || !FILTER_OPS.containsKey(op)) continue;
            ObjectNode o = Json.obj().put("field", cut(field, 128)).put("op", op);
            if (!"null".equals(op) && !"notnull".equals(op)) {
                String v = f.path("value").asText("").trim();
                if (v.isEmpty()) continue;
                o.put("value", cut(v, 200));
            }
            out.add(o);
        }
        return out;
    }

    /** 过滤条件写成一句话：工单量 大于 100；渠道 不为空 */
    private static String describeFilters(JsonNode filters) {
        List<String> parts = new ArrayList<>();
        for (JsonNode f : filters) {
            String op = FILTER_OPS.getOrDefault(f.path("op").asText(""), f.path("op").asText(""));
            String v = f.path("value").asText("");
            parts.add(f.path("field").asText("") + " " + op + (v.isEmpty() ? "" : " " + v));
        }
        return String.join("；", parts);
    }

    /** 一键美化的方案：card 主题卡片 / business 商务简报 / compact 紧凑看板 */
    private static final Set<String> PRESETS = Set.of("card", "business", "compact");

    /**
     * style 只保留约定字段：{preset, at, before: {layout, style: {preset} | null}}。
     * before 是美化前的版式，用来「恢复美化前」；其中引用的收藏同样必须是本人的（不合规的项直接丢掉）。
     */
    private JsonNode sanitizeStyle(JsonNode in) {
        if (in == null || in.isNull()) return null;
        BizException.check(in.isObject(), "style 必须是对象");
        String preset = in.path("preset").asText("");
        BizException.check(PRESETS.contains(preset), "美化方案只能是 card / business / compact");
        ObjectNode o = Json.obj();
        o.put("preset", preset);
        String at = in.path("at").asText("");
        o.put("at", at.matches("^\\d{4}-\\d{2}-\\d{2}[T ][0-9:.]{5,15}Z?$") ? at : java.time.LocalDateTime.now().toString());
        // 美化后版式的指纹（前端算的短串）：再美化时判断中间有没有手动改过
        String sig = in.path("sig").asText("");
        if (sig.matches("^[a-z0-9]{1,40}$")) o.put("sig", sig);
        JsonNode before = in.path("before");
        if (before.isObject() && before.path("layout").isArray()) {
            ObjectNode b = Json.obj();
            b.set("layout", sanitizeLayout(before.get("layout"), true));
            String bp = before.path("style").path("preset").asText("");
            if (PRESETS.contains(bp)) b.set("style", Json.obj().put("preset", bp));
            else b.putNull("style");
            o.set("before", b);
        }
        return o;
    }

    private static String presetOf(Report r) {
        String p = r.getStyle() == null ? "" : r.getStyle().path("preset").asText("");
        return PRESETS.contains(p) ? p : null;
    }

    /** 作者信息：广场和详情页给别人看，不带邮箱 */
    private ObjectNode ownerBrief(Long userId) {
        ObjectNode u = spaceService.userBrief(userId);
        if (u != null) u.remove("email");
        return u;
    }

    private static String lower(String s) {
        return s == null ? "" : s.toLowerCase();
    }

    private static void addOnce(List<String> list, String s) {
        if (!list.contains(s)) list.add(s);
    }

    /** 文本组件的第一行（去掉 Markdown 标题符号），当组件标题用 */
    private static String firstLine(String text) {
        if (text == null) return "";
        for (String line : text.split("\\n")) {
            String t = line.replaceAll("^[#>*\\-\\s]+", "").trim();
            if (!t.isEmpty()) return cut(t, 60);
        }
        return "";
    }

    /** AI 总结的纯文字预览：去掉 Markdown 记号，压成一行 */
    private static String preview(String md, int max) {
        if (md == null || md.isBlank()) return "";
        String s = md.replaceAll("(?m)^#{1,6}\\s*", "").replaceAll("[*_`>|]", "").replaceAll("(?m)^\\s*[-+]\\s+", "")
                .replaceAll("\\s+", " ").trim();
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static final Set<String> SORTS = Set.of("desc", "asc", "name");

    /** 组件的展示设置：逐项校验，未知字段丢弃 */
    private ObjectNode sanitizeOptions(JsonNode in) {
        ObjectNode o = Json.obj();
        if (in == null || !in.isObject()) return o;
        ArrayNode hidden = strings(in.path("hiddenSeries"), 30, 200);
        if (hidden.size() > 0) o.set("hiddenSeries", hidden);
        if (SORTS.contains(in.path("sort").asText(""))) o.put("sort", in.get("sort").asText());
        int topN = in.path("topN").asInt(0);
        if (topN > 0) o.put("topN", Math.min(200, topN));
        if (in.path("foldOther").asBoolean(false)) o.put("foldOther", true);
        String labels = in.path("labels").asText("");
        if ("on".equals(labels) || "off".equals(labels)) o.put("labels", labels);
        ArrayNode columns = strings(in.path("columns"), 200, 128);
        if (columns.size() > 0) o.set("columns", columns);
        int rows = in.path("rows").asInt(0);
        if (rows > 0) o.put("rows", Math.min(1000, rows));
        if (in.path("kpis").isArray()) {
            ArrayNode kpis = Json.arr();
            // 关键数字按 key 挑选（total / compare / peak / trough / 步骤:列名）；旧数据是下标
            for (JsonNode k : in.get("kpis")) {
                if (kpis.size() >= 20) break;
                if (k.isInt() && k.asInt() >= 0 && k.asInt() < 100) kpis.add(k.asInt());
                else if (k.isTextual() && !k.asText().isBlank() && k.asText().length() <= 80) kpis.add(k.asText());
            }
            if (kpis.size() > 0) o.set("kpis", kpis);
        }
        if (in.path("text").isTextual()) o.put("text", cut(in.get("text").asText(), 20000));
        // 过滤器：只看满足条件的数据（作用在快照上）
        ArrayNode filters = sanitizeFilters(in.path("filters"));
        if (filters.size() > 0) o.set("filters", filters);
        // 数据展示：标出最大值和最小值
        if (in.path("extremes").asBoolean(false)) o.put("extremes", true);
        // 章节的层级：1 一级 / 2 二级
        int level = in.path("level").asInt(0);
        if (level == 1 || level == 2) o.put("level", level);
        // 指标图表：放了哪些指标、维度，时间范围（只规整结构，取数时再按规范校验）
        if (in.path("query").isObject()) o.set("query", ReportMetricService.sanitizeQuery(in.get("query")));
        return o;
    }

    private static ArrayNode strings(JsonNode arr, int maxItems, int maxLen) {
        ArrayNode out = Json.arr();
        if (arr == null || !arr.isArray()) return out;
        for (JsonNode n : arr) {
            if (out.size() >= maxItems) break;
            String s = n.asText("");
            if (!s.isBlank()) out.add(cut(s, maxLen));
        }
        return out;
    }

    /** 指标卡：只列出用户选中的关键数字 */
    private String kpiDigest(Favorite f, JsonNode picked) {
        JsonNode kpis = f.getPayload() == null ? Json.arr() : f.getPayload().path("kpis");
        Set<Integer> pick = new HashSet<>();
        Set<String> keys = new HashSet<>();
        if (picked != null && picked.isArray()) {
            for (JsonNode k : picked) {
                if (k.isTextual()) keys.add(k.asText());
                else pick.add(k.asInt(-1));
            }
        }
        StringBuilder sb = new StringBuilder();
        String q = f.getPayload() == null ? "" : f.getPayload().path("question").asText("");
        if (!q.isBlank()) sb.append("来源问题：").append(q).append("\n");
        int i = 0;
        for (JsonNode k : kpis) {
            if ((pick.isEmpty() && keys.isEmpty()) || pick.contains(i) || keys.contains(k.path("key").asText("\u0000"))) {
                sb.append(k.path("label").asText("")).append("：").append(k.path("value").asText("")).append(k.path("unit").asText(""));
                if (k.hasNonNull("sub")) sb.append("（").append(k.get("sub").asText()).append("）");
                sb.append("\n");
            }
            i++;
        }
        return cut(sb.toString().trim(), 2000);
    }

    /**
     * 组件在报表里的展示设置（展示形式、只看前 N 项、隐藏了哪些系列 / 列、过滤条件、所在 Tab 的筛选、报表筛选器的默认值…）：
     * 告诉模型，免得它把「标题写 Top 6、数据有 11 项」当成不一致
     */
    private String optionsNote(JsonNode item, JsonNode config) {
        JsonNode o = item.path("options");
        List<String> parts = new ArrayList<>();
        switch (item.path("chartType").asText("")) {
            case "funnel" -> parts.add("以漏斗图展示，按顺序逐层看转化");
            case "rank" -> parts.add("以排行榜展示");
            case "trend" -> parts.add("以指标趋势卡展示：每个指标显示最近一期的值、环比 / 同比和走势");
            default -> { }
        }
        if (o.path("filters").size() > 0) parts.add("只看满足这些条件的数据：" + describeFilters(o.get("filters")));
        JsonNode tabs = config == null ? null : config.path("tabs");
        if (tabs != null && tabs.isArray() && tabs.size() >= 2) {
            String tid = item.path("tab").asText("");
            JsonNode tab = tabs.get(0);
            for (JsonNode t : tabs) if (t.path("id").asText("").equals(tid)) tab = t;
            if (tab.path("filters").size() > 0) {
                parts.add("所在 Tab 页「" + tab.path("title").asText("") + "」设置了筛选（只对含有这些字段的组件生效）：" + describeFilters(tab.get("filters")));
            }
        }
        // 报表筛选器：打开报表时按默认值筛选（看报表的人可以临时改）
        java.time.LocalDate today = java.time.LocalDate.now(java.time.ZoneId.of(props.getTimezone()));
        for (ReportFilters.Bound b : ReportFilters.bound(item, config)) parts.add(b.describe(today));
        switch (o.path("sort").asText("")) {
            case "desc" -> parts.add("按数值从高到低排序");
            case "asc" -> parts.add("按数值从低到高排序");
            case "name" -> parts.add("按名称排序");
            default -> { }
        }
        int topN = o.path("topN").asInt(0);
        if (topN > 0) parts.add("只显示前 " + topN + " 项" + (o.path("foldOther").asBoolean(false) ? "，其余合并为「其他」" : ""));
        if (o.path("hiddenSeries").size() > 0) parts.add("不显示系列：" + String.join("、", Json.strings(o.get("hiddenSeries"))));
        if (o.path("columns").size() > 0) parts.add("只显示这些列：" + String.join("、", Json.strings(o.get("columns"))));
        int rows = o.path("rows").asInt(0);
        if (rows > 0) parts.add("最多显示 " + rows + " 行");
        if (parts.isEmpty()) return "";
        return "这个组件在报表里的展示设置：" + String.join("；", parts) + "。下面是完整数据，总结时以展示出来的部分为准。\n";
    }

    /** 把一条收藏压缩成给模型看的文本摘要 */
    private String digest(Favorite f) {
        JsonNode p = f.getPayload() == null ? Json.obj() : f.getPayload();
        StringBuilder sb = new StringBuilder();
        String q = p.path("question").asText("");
        if (!q.isBlank()) sb.append("来源问题：").append(q).append("\n");
        JsonNode tr = p.path("time_range");
        if (tr.isObject()) {
            sb.append("时间范围：").append(tr.path("label").asText("")).append(" ")
                    .append(tr.path("start").asText("")).append(" ~ ").append(tr.path("end").asText("")).append("\n");
        }
        for (JsonNode m : p.path("metrics")) {
            sb.append("指标：").append(m.path("name").asText(""));
            String unit = m.path("unit").asText("");
            if (!unit.isBlank()) sb.append("（单位 ").append(unit).append("）");
            String caliber = m.path("caliber").asText("");
            if (!caliber.isBlank()) sb.append("，口径：").append(caliber);
            sb.append("\n");
        }
        String type = f.getItemType() == null ? "" : f.getItemType();
        if ("chart".equals(type)) {
            JsonNode c = p.path("chart");
            sb.append("图表：").append(c.path("title").asText(f.getTitle())).append("（").append(c.path("type").asText("")).append("）");
            String unit = c.path("unit").asText("");
            if (!unit.isBlank()) sb.append("，单位 ").append(unit);
            sb.append("\n类目：").append(head(c.path("categories"), 30)).append("\n");
            for (JsonNode s : c.path("series")) {
                sb.append("系列「").append(s.path("name").asText("")).append("」：").append(head(s.path("data"), 30)).append("\n");
            }
        } else if ("table".equals(type)) {
            JsonNode t = p.path("table");
            List<String> cols = new ArrayList<>();
            for (JsonNode c : t.path("columns")) {
                String label = c.path("label").asText("");
                cols.add(label.isBlank() ? c.path("name").asText("") : label);
            }
            sb.append("表格：共 ").append(t.path("total").asLong(t.path("rows").size())).append(" 行；列：").append(String.join("、", cols)).append("\n前 10 行：\n");
            int i = 0;
            for (JsonNode row : t.path("rows")) {
                if (i++ >= 10) break;
                sb.append(cut(row.toString(), 600)).append("\n");
            }
        } else if ("sql".equals(type)) {
            for (JsonNode s : p.path("sql_steps")) {
                String explain = s.path("explain").asText("");
                if (!explain.isBlank()) sb.append("SQL 说明：").append(explain).append("\n");
                sb.append(cut(s.path("sql").asText(""), 1500)).append("\n");
            }
        }
        String text = p.path("text").asText("");
        if (!text.isBlank()) sb.append(text).append("\n");
        return cut(sb.toString().trim(), 6000);
    }

    /** 数组前 n 个元素的 JSON 文本 */
    private static String head(JsonNode arr, int n) {
        if (arr == null || !arr.isArray()) return "[]";
        if (arr.size() <= n) return arr.toString();
        ArrayNode a = Json.arr();
        for (int i = 0; i < n; i++) a.add(arr.get(i));
        return a + " …（共 " + arr.size() + " 个）";
    }

    private static String typeName(String itemType) {
        if (itemType == null) return "内容";
        return switch (itemType) {
            case "chart" -> "图表";
            case "table" -> "明细表";
            case "sql" -> "SQL";
            case "insight" -> "分析建议";
            case "summary" -> "总结";
            default -> "内容";
        };
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /** 指标图表里放的指标名，顿号连起来（组件没写标题时当标题） */
    private static String metricNames(JsonNode it) {
        List<String> names = new ArrayList<>();
        for (JsonNode m : it.path("options").path("query").path("metrics")) {
            String n = m.path("name").asText("").trim();
            if (!n.isEmpty()) names.add(n);
        }
        return names.isEmpty() ? "指标图表" : String.join("、", names);
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
