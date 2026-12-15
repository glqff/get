package com.get.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.auth.Perm;
import com.get.auth.RequirePerm;
import com.get.auth.UserContext;
import com.get.common.BizException;
import com.get.common.R;
import com.get.entity.PluginEntities.JdbcDriver;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.ToolPluginMapper;
import com.get.service.JdbcService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

/**
 * JDBC 数据源：
 * - 驱动管理：内置 PostgreSQL / Oracle / SQL Server / MySQL；其他数据库由平台管理员上传驱动 jar（jar 会在后端里运行，只传厂商官方驱动）；
 * - 执行器回调（/api/internal/jdbc/*，X-Internal-Token）：内置 SQL MCP Server 的 jdbc 模式把查数、列表、表结构、取值分布、导出都转到这里。
 */
@RestController
@RequiredArgsConstructor
public class JdbcController {
    private final JdbcService jdbcService;
    private final ToolPluginMapper pluginMapper;

    @GetMapping("/api/jdbc/drivers")
    @RequirePerm(Perm.DATASOURCE_VIEW)
    public R<ObjectNode> drivers() {
        return R.ok(jdbcService.drivers());
    }

    @PostMapping("/api/jdbc/drivers")
    public R<JdbcDriver> upload(@RequestParam("file") MultipartFile file, @RequestParam(value = "name", required = false) String name) throws IOException {
        BizException.check(UserContext.get() != null && UserContext.get().isAdmin(), "只有平台管理员能上传 JDBC 驱动（驱动会在 GET 后端里运行）");
        BizException.check(file != null && !file.isEmpty(), "请选择驱动 jar");
        String fileName = file.getOriginalFilename() == null ? "driver.jar" : file.getOriginalFilename();
        BizException.check(fileName.toLowerCase().endsWith(".jar"), "请上传 .jar 文件");
        return R.ok(jdbcService.upload(name, fileName, file.getBytes(), UserContext.userId()));
    }

    @DeleteMapping("/api/jdbc/drivers/{id}")
    public R<Void> deleteDriver(@PathVariable Long id) {
        BizException.check(UserContext.get() != null && UserContext.get().isAdmin(), "只有平台管理员能删除 JDBC 驱动");
        jdbcService.deleteDriver(id);
        return R.ok();
    }

    // ------------------------------------------------------------------ 执行器回调

    /** {plugin_id, sql, max_rows, database} → {columns, rows, row_count, truncated, elapsed_ms} */
    @PostMapping("/api/internal/jdbc/query")
    public R<ObjectNode> query(@RequestBody JsonNode b) {
        return R.ok(jdbcService.query(plugin(b), b.path("sql").asText(""), b.path("max_rows").asInt(200), b.path("database").asText("")));
    }

    /** {plugin_id, op: ping|databases|tables|describe|sample, database, table, column, limit} */
    @PostMapping("/api/internal/jdbc/meta")
    public R<ObjectNode> meta(@RequestBody JsonNode b) {
        ToolPlugin p = plugin(b);
        String db = b.path("database").asText("");
        String op = b.path("op").asText("");
        return R.ok(switch (op) {
            case "ping" -> jdbcService.ping(p);
            case "databases" -> jdbcService.databases(p);
            case "tables" -> jdbcService.tables(p, db);
            case "describe" -> jdbcService.describe(p, db, b.path("table").asText(""));
            case "sample" -> jdbcService.sample(p, db, b.path("table").asText(""), b.path("column").asText(""), b.path("limit").asInt(20));
            default -> throw new BizException("未知操作：" + op);
        });
    }

    /** {plugin_id, sql, path, max_rows, mask[], headers[], database} → {path, rows, truncated} */
    @PostMapping("/api/internal/jdbc/export")
    public R<ObjectNode> export(@RequestBody JsonNode b) {
        return R.ok(jdbcService.export(plugin(b), b.path("sql").asText(""), b.path("path").asText(""), b.path("max_rows").asInt(100_000),
                b.get("mask"), b.get("headers"), b.path("database").asText("")));
    }

    private ToolPlugin plugin(JsonNode b) {
        long id = b.path("plugin_id").asLong(0);
        ToolPlugin p = id > 0 ? pluginMapper.selectById(id) : null;
        if (p == null || !"jdbc".equals(p.getDsType())) throw BizException.notFound("JDBC 数据源");
        return p;
    }
}
