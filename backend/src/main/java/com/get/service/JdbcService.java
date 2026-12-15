package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.entity.PluginEntities.JdbcDriver;
import com.get.entity.PluginEntities.ToolPlugin;
import com.get.mapper.Mappers.JdbcDriverMapper;
import com.get.mapper.Mappers.ToolPluginMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.math.BigDecimal;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.Array;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

/**
 * JDBC 数据源：后端用真正的 JDBC 驱动连库执行查询。
 * 执行器那边仍然把它当成一个内置 SQL MCP Server（app/mcp_servers/sql_server.py 的 jdbc 模式），只是查数、列库列表、
 * 表结构、导出 CSV 都回调这里（/api/internal/jdbc/*），所以问数、同步表结构、导出等功能都不用为它单独改。
 *
 * 驱动：PostgreSQL / Oracle / SQL Server / MySQL 已内置；其他数据库（达梦、人大金仓、Db2、Trino……）由平台管理员上传驱动 jar，
 * 每个 jar 用独立的类加载器加载，互不影响。
 * 安全：
 * - 只读：只放行 SELECT / WITH / SHOW / DESCRIBE / EXPLAIN 单条语句，不允许出现写入类关键字，并在只读事务里执行
 *   （数据库账号本身也建议只给只读权限）；
 * - 连接串和连接属性里不允许出现能加载类、读写本地文件、反序列化、带密码的参数（这些参数在各家驱动里都出过远程执行漏洞）；
 * - 内置驱动只接受对应的 URL 前缀；结果有行数和体积上限；导出只能写到 data/files 下。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JdbcService {
    /** 常见数据库：URL 前缀、模板、SQL 方言（sqlglot 的方言名）、驱动是否内置 */
    public record Kind(String key, String label, String prefix, String template, String dialect, boolean bundled) {}

    public static final List<Kind> KINDS = List.of(
            new Kind("postgresql", "PostgreSQL", "jdbc:postgresql:", "jdbc:postgresql://主机:5432/库名", "postgres", true),
            new Kind("oracle", "Oracle", "jdbc:oracle:thin:", "jdbc:oracle:thin:@//主机:1521/服务名", "oracle", true),
            new Kind("sqlserver", "SQL Server", "jdbc:sqlserver:", "jdbc:sqlserver://主机:1433;databaseName=库名;encrypt=false", "tsql", true),
            new Kind("mysql", "MySQL / MariaDB / TiDB / OceanBase", "jdbc:mysql:", "jdbc:mysql://主机:3306/库名", "mysql", true),
            new Kind("dm", "达梦 DM", "jdbc:dm:", "jdbc:dm://主机:5236", "oracle", false),
            new Kind("kingbase", "人大金仓 KingbaseES", "jdbc:kingbase8:", "jdbc:kingbase8://主机:54321/库名", "postgres", false),
            new Kind("db2", "IBM Db2", "jdbc:db2:", "jdbc:db2://主机:50000/库名", "", false),
            new Kind("trino", "Trino", "jdbc:trino:", "jdbc:trino://主机:8080/catalog/schema", "trino", false),
            new Kind("other", "其他数据库", "jdbc:", "jdbc:…", "", false));

    /** 可选的 SQL 方言（决定 AI 写 SQL 的语法、Harness 解析改写 SQL 的方式）；空 = 通用 SQL */
    public static final Set<String> DIALECTS = Set.of("", "postgres", "oracle", "tsql", "mysql", "trino", "presto", "snowflake",
            "redshift", "hive", "spark", "clickhouse", "sqlite", "duckdb", "doris", "starrocks");

    private static final Set<String> BUNDLED_PREFIXES = Set.of("jdbc:postgresql:", "jdbc:oracle:thin:", "jdbc:sqlserver:", "jdbc:mysql:");
    /** 连接串 / 连接属性里不允许的参数名：能加载类、读写本地文件、反序列化、日志落盘、带凭据的 */
    private static final Pattern BAD_PARAM = Pattern.compile("(?i)(factory|interceptor|plugin|callback|class|deserializ|infile|logger|logfile|"
            + "loglevel|logdir|tracefile|tracedir|^init$|runscript|script|jndi|transform|provider|keystore|truststore|wallet|sslkey|sslcert|"
            + "sslrootcert|publickeyfile|password|passwd|pwd|credential|secret|token|jaas|configfile|propertiesfile|connectionproperties|verifier|"
            + "allowmultiqueries|readonlymode|readonlypropagatestoserver|sessionvariables)");
    /** URL 里直接写了密码：jdbc:oracle:thin:用户/密码@… 或 //用户:密码@主机 */
    private static final Pattern URL_PASSWORD = Pattern.compile("(?i)^jdbc:oracle:thin:[^@]*/[^@]*@|//[^/@?;]*:[^/@?;]*@");
    private static final Pattern PARAM_NAME = Pattern.compile("([A-Za-z0-9_.\\-]+)\\s*=");
    private static final Pattern IDENT = Pattern.compile("^[A-Za-z0-9_\\-\\u4e00-\\u9fa5$.]+$");
    private static final Set<String> READ_HEADS = Set.of("select", "with", "show", "desc", "describe", "explain");
    private static final Pattern WRITE_WORDS = Pattern.compile("(?i)\\b(insert|update|delete|merge|upsert|drop|alter|create|truncate|grant|revoke|"
            + "exec|execute|into|vacuum|rename|attach|detach|shutdown|kill|backup|restore|dbcc|reconfigure|waitfor|openrowset|opendatasource|"
            + "openquery|xp_cmdshell|load_file|pg_read_file|pg_read_binary_file|pg_ls_dir|lo_import|lo_export|dblink|dblink_exec|"
            + "pg_terminate_backend|pg_cancel_backend|utl_file|utl_http|utl_tcp|utl_smtp|utl_inaddr|dbms_java|dbms_scheduler)\\b");
    private static final Set<String> HIDDEN_SCHEMAS = Set.of("information_schema", "pg_catalog", "pg_toast", "performance_schema", "mysql", "sys",
            "system", "__internal_schema", "_statistics_", "outln", "xdb", "ctxsys", "mdsys", "ordsys", "ordplugins", "olapsys", "wmsys", "dbsnmp",
            "appqossys", "gsmadmin_internal", "lbacsys", "dvsys", "audsys", "ojvmsys", "si_informtn_schema", "xs$null", "anonymous",
            "ordddata", "remote_scheduler_agent", "gsmcatuser", "gsmuser", "sysbackup", "sysdg", "syskm", "sysrac", "sysdba", "db_owner",
            "db_accessadmin", "db_securityadmin", "db_ddladmin", "db_backupoperator", "db_datareader", "db_datawriter", "db_denydatareader",
            "db_denydatawriter", "guest", "sysfuncusr", "sysaudit", "syssso", "ctisys");
    private static final int MAX_CELL = 65536;
    /** 一次查询结果最多带回多少字符：后端默认堆只有 384 MB，超过就截断（truncated=true）；要全量明细走 export */
    private static final long MAX_RESULT_CHARS = 16L * 1024 * 1024;
    private static final long MAX_DRIVER = 64L * 1024 * 1024;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final JdbcDriverMapper driverMapper;
    private final ToolPluginMapper pluginMapper;
    private final McpService mcpService;
    private final Storage storage;

    private volatile List<Driver> bundled;
    private final Map<Long, LoadedJar> jars = new ConcurrentHashMap<>();
    private final Map<Long, Pool> pools = new ConcurrentHashMap<>();

    private record LoadedJar(String sha, URLClassLoader loader, List<Driver> drivers) {}

    private static final class Pool {
        final String fp;
        final Deque<Lease> idle = new ArrayDeque<>();
        volatile Boolean schemas;

        Pool(String fp) {
            this.fp = fp;
        }
    }

    private static final class Lease {
        final Connection conn;
        final String schema;
        final String catalog;
        long since = System.currentTimeMillis();

        Lease(Connection conn, String schema, String catalog) {
            this.conn = conn;
            this.schema = schema;
            this.catalog = catalog;
        }
    }

    /** 一个 JDBC 数据源的连接配置（密码来自加密的密钥） */
    public record Cfg(String url, String user, String password, String database, Long driverId, JsonNode params, int timeout, String fp) {}

    @FunctionalInterface
    private interface Work<T> {
        T run(Connection conn, Pool pool) throws SQLException, IOException;
    }

    // ------------------------------------------------------------------ 配置与校验

    public static Kind kindOf(String url) {
        String u = url == null ? "" : url.trim().toLowerCase(Locale.ROOT);
        for (Kind k : KINDS) if (!"other".equals(k.key()) && u.startsWith(k.prefix())) return k;
        return KINDS.get(KINDS.size() - 1);
    }

    /** 测试连接时探测用的 SQL（有的库 SELECT 必须带 FROM） */
    public static String probeSql(String url) {
        String k = kindOf(url).key();
        if ("oracle".equals(k) || "dm".equals(k)) return "SELECT 1 AS ok FROM DUAL";
        if ("db2".equals(k)) return "SELECT 1 AS ok FROM SYSIBM.SYSDUMMY1";
        return "SELECT 1 AS ok";
    }

    /** 保存数据源时校验连接串和连接属性 */
    public static void checkUrl(String url, JsonNode params) {
        BizException.check(url != null && !url.isBlank(), "请填写 JDBC URL");
        String u = url.trim();
        BizException.check(u.length() <= 2000, "JDBC URL 太长");
        BizException.check(u.toLowerCase(Locale.ROOT).startsWith("jdbc:"), "JDBC URL 要以 jdbc: 开头，例如 jdbc:postgresql://主机:5432/库名");
        BizException.check(!u.contains("${") && u.chars().noneMatch(c -> c < 0x20), "JDBC URL 里有不允许的字符");
        BizException.check(!URL_PASSWORD.matcher(u).find(), "JDBC URL 里不要写密码，请填在「密码」里");
        BizException.check(u.indexOf('%') < 0, "JDBC URL 里不支持 % 转义；特殊的连接参数请填在「连接属性」里");
        Matcher m = PARAM_NAME.matcher(u);
        while (m.find()) {
            String name = m.group(1);
            BizException.check(!BAD_PARAM.matcher(name).find(), "JDBC URL 里不允许参数「" + name + "」：密码请填在「密码」里；"
                    + "能加载类、读写本地文件、反序列化的参数一律不支持");
        }
        if (params != null && params.isObject()) {
            BizException.check(params.size() <= 30, "连接属性最多 30 个");
            params.fieldNames().forEachRemaining(name -> BizException.check(!BAD_PARAM.matcher(name).find() && PARAM_NAME.matcher(name + "=").matches(),
                    "连接属性里不允许「" + name + "」"));
        }
    }

    public Cfg cfg(ToolPlugin p) {
        BizException.check("jdbc".equals(p.getDsType()), "不是 JDBC 数据源");
        JsonNode c = p.getConfig() == null ? Json.obj() : p.getConfig();
        String url = c.path("url").asText("").trim();
        checkUrl(url, c.path("params"));
        String user = c.path("user").asText("");
        String password = mcpService.readSecret(p).path("password").asText("");
        long driverId = c.path("driverId").asLong(0);
        int timeout = Math.max(5, Math.min(c.path("timeout").asInt(120), 1800));
        String fp = sha256((url + "\n" + user + "\n" + password + "\n" + driverId + "\n" + Json.write(c.path("params"))).getBytes(StandardCharsets.UTF_8));
        return new Cfg(url, user, password, c.path("database").asText("").trim(), driverId > 0 ? driverId : null, c.path("params"), timeout, fp);
    }

    // ------------------------------------------------------------------ 驱动

    private List<Driver> bundledDrivers() {
        List<Driver> b = bundled;
        if (b == null) {
            List<Driver> out = new ArrayList<>();
            for (Driver d : ServiceLoader.load(Driver.class, JdbcService.class.getClassLoader())) out.add(d);
            bundled = b = out;
        }
        return b;
    }

    private static boolean accepts(Driver d, String url) {
        try {
            return d.acceptsURL(url);
        } catch (SQLException e) {
            return false;
        }
    }

    private Path driverDir() {
        return storage.root().resolve("jdbc-drivers");
    }

    private LoadedJar jar(JdbcDriver row) {
        LoadedJar j = jars.get(row.getId());
        if (j != null && j.sha().equals(row.getSha256())) return j;
        Path f = driverDir().resolve(row.getSha256() + ".jar");
        BizException.check(Files.isRegularFile(f), "驱动「" + row.getName() + "」的文件不见了，请平台管理员重新上传");
        try {
            URLClassLoader cl = new URLClassLoader(new URL[]{f.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
            List<Driver> ds = new ArrayList<>();
            for (Driver d : ServiceLoader.load(Driver.class, cl)) ds.add(d);
            LoadedJar loaded = new LoadedJar(row.getSha256(), cl, ds);
            LoadedJar old = jars.put(row.getId(), loaded);
            if (old != null) closeQuietly(old.loader());
            return loaded;
        } catch (IOException | java.util.ServiceConfigurationError e) {
            throw new BizException("加载驱动「" + row.getName() + "」失败：" + e.getMessage());
        }
    }

    private Driver driverFor(Cfg c) {
        if (c.driverId() != null) {
            JdbcDriver row = driverMapper.selectById(c.driverId());
            BizException.check(row != null, "选的 JDBC 驱动已经被删掉了，请在数据源设置里换一个");
            for (Driver d : jar(row).drivers()) if (accepts(d, c.url())) return d;
            throw new BizException("驱动「" + row.getName() + "」不认这个 JDBC URL，请检查 URL 写法或换一个驱动");
        }
        String lower = c.url().toLowerCase(Locale.ROOT);
        if (BUNDLED_PREFIXES.stream().anyMatch(lower::startsWith)) {
            for (Driver d : bundledDrivers()) if (accepts(d, c.url())) return d;
        }
        for (JdbcDriver row : driverMapper.selectList(new LambdaQueryWrapper<JdbcDriver>().orderByAsc(JdbcDriver::getId))) {
            try {
                for (Driver d : jar(row).drivers()) if (accepts(d, c.url())) return d;
            } catch (BizException e) {
                log.warn("jdbc driver {} unusable: {}", row.getId(), e.getMessage());
            }
        }
        throw new BizException("没有能处理这个 JDBC URL 的驱动。已内置 PostgreSQL / Oracle / SQL Server / MySQL；"
                + "其他数据库要请平台管理员先在「添加数据源 → JDBC」里上传驱动 jar");
    }

    /** 驱动清单：内置的常见数据库 + 上传的驱动 */
    public ObjectNode drivers() {
        ObjectNode out = Json.obj();
        ArrayNode kinds = Json.arr();
        for (Kind k : KINDS) {
            kinds.add(Json.obj().put("key", k.key()).put("label", k.label()).put("prefix", k.prefix()).put("template", k.template())
                    .put("dialect", k.dialect()).put("bundled", k.bundled()));
        }
        out.set("kinds", kinds);
        ArrayNode bundledOut = Json.arr();
        for (Driver d : bundledDrivers()) {
            String name = d.getClass().getName();
            if (name.startsWith("com.mysql") || name.startsWith("org.postgresql") || name.startsWith("com.microsoft.sqlserver") || name.startsWith("oracle.jdbc")) {
                bundledOut.add(Json.obj().put("className", name).put("version", d.getMajorVersion() + "." + d.getMinorVersion()));
            }
        }
        out.set("bundled", bundledOut);
        ArrayNode uploaded = Json.arr();
        for (JdbcDriver row : driverMapper.selectList(new LambdaQueryWrapper<JdbcDriver>().orderByAsc(JdbcDriver::getId))) {
            uploaded.add(Json.tree(row));
        }
        out.set("uploaded", uploaded);
        return out;
    }

    public boolean driverExists(long id) {
        return driverMapper.selectById(id) != null;
    }

    /** 上传驱动 jar（平台管理员）：校验是 jar、里面登记了 java.sql.Driver，按内容哈希保存 */
    public JdbcDriver upload(String name, String fileName, byte[] data, Long userId) {
        BizException.check(data != null && data.length > 0, "请选择驱动 jar");
        BizException.check(data.length <= MAX_DRIVER, "驱动 jar 不能超过 64 MB");
        BizException.check(data.length > 4 && data[0] == 'P' && data[1] == 'K', "上传的不是 jar 文件");
        String sha = sha256(data);
        JdbcDriver exists = driverMapper.selectOne(new LambdaQueryWrapper<JdbcDriver>().eq(JdbcDriver::getSha256, sha).last("limit 1"));
        BizException.check(exists == null, "这个驱动已经上传过了（" + (exists == null ? "" : exists.getName()) + "）");
        Path dir = driverDir();
        Path target = dir.resolve(sha + ".jar");
        try {
            Files.createDirectories(dir);
            Path tmp = dir.resolve(".tmp-" + sha);
            Files.write(tmp, data);
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new BizException("保存驱动失败：" + e.getMessage());
        }
        List<String> classes = new ArrayList<>();
        try (ZipFile zip = new ZipFile(target.toFile())) {
            var entry = zip.getEntry("META-INF/services/java.sql.Driver");
            if (entry != null) {
                for (String line : new String(zip.getInputStream(entry).readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                    String s = line.replaceAll("#.*", "").trim();
                    if (!s.isEmpty() && classes.size() < 10) classes.add(s);
                }
            }
        } catch (IOException e) {
            quietDelete(target);
            throw new BizException("读不了这个 jar：" + e.getMessage());
        }
        if (classes.isEmpty()) {
            quietDelete(target);
            throw new BizException("这个 jar 里没有登记 JDBC 驱动（META-INF/services/java.sql.Driver）。请上传数据库厂商提供的 JDBC 驱动 jar");
        }
        JdbcDriver row = new JdbcDriver();
        row.setName(limit(name == null || name.isBlank() ? fileName : name.trim(), 128));
        row.setFileName(limit(fileName == null ? "driver.jar" : Paths.get(fileName).getFileName().toString(), 255));
        row.setSha256(sha);
        row.setSize((long) data.length);
        row.setDriverClasses(limit(String.join(",", classes), 1024));
        row.setCreatedBy(userId);
        driverMapper.insert(row);
        try {
            LoadedJar j = jar(row);
            if (!j.drivers().isEmpty()) {
                Driver d = j.drivers().get(0);
                row.setVersion(d.getMajorVersion() + "." + d.getMinorVersion());
                driverMapper.updateById(row);
            }
        } catch (BizException | LinkageError e) {
            driverMapper.deleteById(row.getId());
            jars.remove(row.getId());
            quietDelete(target);
            throw new BizException("驱动加载失败（可能缺少依赖，请上传带全部依赖的版本）：" + e.getMessage());
        }
        return row;
    }

    public void deleteDriver(Long id) {
        JdbcDriver row = driverMapper.selectById(id);
        if (row == null) throw BizException.notFound("JDBC 驱动");
        long pinned = pluginMapper.selectList(new LambdaQueryWrapper<ToolPlugin>().eq(ToolPlugin::getDsType, "jdbc")).stream()
                .filter(p -> p.getConfig() != null && p.getConfig().path("driverId").asLong(0) == id).count();
        BizException.check(pinned == 0, "有 " + pinned + " 个数据源指定了这个驱动，请先在这些数据源里换掉驱动再删");
        driverMapper.deleteById(id);
        LoadedJar j = jars.remove(id);
        if (j != null) closeQuietly(j.loader());
        quietDelete(driverDir().resolve(row.getSha256() + ".jar"));
        pools.keySet().forEach(this::evict);
    }

    // ------------------------------------------------------------------ 连接

    private Lease open(Cfg c) throws SQLException {
        Driver d = driverFor(c);
        Properties props = new Properties();
        if (c.params() != null && c.params().isObject()) c.params().fields().forEachRemaining(f -> props.setProperty(f.getKey(), f.getValue().asText("")));
        if (!c.user().isBlank()) props.setProperty("user", c.user());
        if (!c.password().isEmpty()) props.setProperty("password", c.password());
        String lower = c.url().toLowerCase(Locale.ROOT);
        int sock = c.timeout() + 30;
        if (lower.startsWith("jdbc:postgresql:") || lower.startsWith("jdbc:kingbase8:")) {
            props.putIfAbsent("connectTimeout", "10");
            props.putIfAbsent("loginTimeout", "15");
            props.putIfAbsent("socketTimeout", String.valueOf(sock));
            props.putIfAbsent("ApplicationName", "GET");
        } else if (lower.startsWith("jdbc:mysql:")) {
            props.putIfAbsent("connectTimeout", "10000");
            props.putIfAbsent("socketTimeout", String.valueOf(sock * 1000));
            props.setProperty("allowLoadLocalInfile", "false");
            props.setProperty("allowUrlInLocalInfile", "false");
            props.setProperty("autoDeserialize", "false");
        } else if (lower.startsWith("jdbc:sqlserver:")) {
            props.putIfAbsent("loginTimeout", "15");
            props.putIfAbsent("applicationName", "GET");
        } else if (lower.startsWith("jdbc:oracle:")) {
            props.putIfAbsent("oracle.net.CONNECT_TIMEOUT", "10000");
            props.putIfAbsent("oracle.jdbc.ReadTimeout", String.valueOf(sock * 1000));
        }
        Connection conn = d.connect(c.url(), props);
        if (conn == null) throw new BizException("驱动不接受这个 JDBC URL");
        if (lower.startsWith("jdbc:oracle:")) {
            // 日期按 ISO 格式和字符串互转：问数时补的时间条件、指标按天取数都写成 '2026-11-01' 这样的字符串
            try (Statement st = conn.createStatement()) {
                st.execute("ALTER SESSION SET NLS_DATE_FORMAT = 'YYYY-MM-DD HH24:MI:SS' NLS_TIMESTAMP_FORMAT = 'YYYY-MM-DD HH24:MI:SS.FF'");
            } catch (SQLException e) {
                log.debug("oracle nls setup failed: {}", e.getMessage());
            }
        }
        String schema = null;
        String catalog = null;
        try {
            schema = conn.getSchema();
        } catch (SQLException | AbstractMethodError ignored) {
            // 老驱动没有 getSchema
        }
        try {
            catalog = conn.getCatalog();
        } catch (SQLException ignored) {
            // 有的驱动不支持 catalog
        }
        return new Lease(conn, schema, catalog);
    }

    private Pool pool(Long id, String fp) {
        return pools.compute(id, (k, old) -> {
            if (old != null && old.fp.equals(fp)) return old;
            if (old != null) drain(old);
            return new Pool(fp);
        });
    }

    private Lease lease(Pool pool, Cfg c) throws SQLException {
        while (true) {
            Lease l;
            synchronized (pool) {
                l = pool.idle.pollFirst();
            }
            if (l == null) break;
            try {
                if (l.conn.isValid(3)) return l;
            } catch (SQLException | RuntimeException | AbstractMethodError ignored) {
                // 连接已失效，丢掉换一条
            }
            closeQuietly(l.conn);
        }
        return open(c);
    }

    private void release(Long id, Pool pool, Lease l, boolean healthy) {
        if (healthy && pools.get(id) == pool) {
            synchronized (pool) {
                if (pool.idle.size() < 2) {
                    l.since = System.currentTimeMillis();
                    pool.idle.addLast(l);
                    return;
                }
            }
        }
        closeQuietly(l.conn);
    }

    private void drain(Pool pool) {
        synchronized (pool) {
            for (Lease l : pool.idle) closeQuietly(l.conn);
            pool.idle.clear();
        }
    }

    /** 数据源被修改或删除时，丢掉它的空闲连接 */
    public void evict(Long pluginId) {
        Pool pool = pools.remove(pluginId);
        if (pool != null) drain(pool);
    }

    /** 空闲超过 5 分钟的连接关掉 */
    @Scheduled(fixedDelay = 60_000)
    public void sweep() {
        long cutoff = System.currentTimeMillis() - 5 * 60_000L;
        for (Pool pool : pools.values()) {
            synchronized (pool) {
                pool.idle.removeIf(l -> {
                    if (l.since >= cutoff) return false;
                    closeQuietly(l.conn);
                    return true;
                });
            }
        }
    }

    private boolean usesSchemas(Connection conn, Pool pool) throws SQLException {
        Boolean s = pool.schemas;
        if (s == null) {
            boolean schemas = true;
            boolean catalogs = false;
            try {
                DatabaseMetaData md = conn.getMetaData();
                schemas = md.supportsSchemasInTableDefinitions();
                catalogs = md.supportsCatalogsInTableDefinitions();
            } catch (SQLException | RuntimeException | AbstractMethodError ignored) {
                // 驱动不说就按 schema 处理
            }
            pool.schemas = s = schemas || !catalogs;
        }
        return s;
    }

    private <T> T with(ToolPlugin p, String database, Work<T> work) {
        Cfg c = cfg(p);
        Pool pool = pool(p.getId(), c.fp());
        Lease l;
        try {
            l = lease(pool, c);
        } catch (SQLException e) {
            throw new BizException("连接数据库失败：" + brief(e));
        }
        boolean healthy = false;
        try {
            Connection conn = l.conn;
            // 只读事务：有的驱动不支持事务或只读连接（比如 Hive），靠语句检查兜底
            quiet(() -> conn.setAutoCommit(false));
            quiet(() -> conn.setReadOnly(true));
            String db = database == null || database.isBlank() ? c.database() : database.trim();
            boolean schemas = usesSchemas(conn, pool);
            if (!db.isBlank()) {
                ident(db);
                if (schemas) {
                    try {
                        conn.setSchema(db);
                    } catch (SQLException e) {
                        conn.setSchema(db.toUpperCase(Locale.ROOT));
                    }
                } else {
                    conn.setCatalog(db);
                }
            } else if (schemas && l.schema != null) {
                String schema0 = l.schema;
                quiet(() -> conn.setSchema(schema0));
            } else if (!schemas && l.catalog != null) {
                String catalog0 = l.catalog;
                quiet(() -> conn.setCatalog(catalog0));
            }
            T r = work.run(conn, pool);
            healthy = true;
            return r;
        } catch (SQLException e) {
            throw new BizException(brief(e));
        } catch (IOException e) {
            throw new BizException("写文件失败：" + e.getMessage());
        } finally {
            try {
                if (!l.conn.isClosed() && !l.conn.getAutoCommit()) l.conn.rollback();
            } catch (SQLException e) {
                healthy = false;
            }
            release(p.getId(), pool, l, healthy);
        }
    }

    @FunctionalInterface
    private interface SqlRun {
        void run() throws SQLException;
    }

    /** 可选的设置（只读、超时、抓取大小等）：有的驱动不支持，忽略即可 */
    private static void quiet(SqlRun r) {
        try {
            r.run();
        } catch (SQLException | RuntimeException | AbstractMethodError ignored) {
            // 驱动不支持这个设置
        }
    }

    // ------------------------------------------------------------------ 只读校验

    /**
     * 只读校验（和内置 SQL MCP Server 一致，另外更严）：只放行 SELECT / WITH / SHOW / DESCRIBE / EXPLAIN 单条语句，
     * 去掉字符串、带引号的名字和注释后不能再有分号和写入类关键字。SQL Server 这类不用分号也能连写多条语句、
     * 驱动层只读又不生效的库，主要靠这一层；字符串转义规则各家不同，按「反斜杠转义 / 不转义」各查一遍，宁可误拦。
     */
    public static String checkReadonly(String sql) {
        String raw = sql == null ? "" : sql.trim();
        BizException.check(!raw.contains("/*!"), "不支持 /*! … */ 这种会被数据库执行的注释");
        String plain = bare(raw, false).trim();
        String escaped = bare(raw, true).trim();
        while (plain.endsWith(";")) plain = plain.substring(0, plain.length() - 1).trim();
        while (escaped.endsWith(";")) escaped = escaped.substring(0, escaped.length() - 1).trim();
        BizException.check(!plain.isEmpty(), "SQL 为空");
        BizException.check(!plain.contains(";") && !escaped.contains(";"), "只读模式不允许多条语句");
        String head = plain.split("\\s+", 2)[0].toLowerCase(Locale.ROOT).replaceAll("^\\(+", "");
        BizException.check(READ_HEADS.contains(head), "只读模式只允许 SELECT / WITH / SHOW / DESCRIBE / EXPLAIN，收到：" + head.toUpperCase(Locale.ROOT));
        for (String b : List.of(plain, escaped)) {
            Matcher m = WRITE_WORDS.matcher(b);
            if (m.find()) throw new BizException("只读模式下 SQL 里不能出现「" + m.group(1).toUpperCase(Locale.ROOT) + "」");
        }
        String out = raw;
        while (out.endsWith(";")) out = out.substring(0, out.length() - 1).trim();
        return out;
    }

    /** 按出现顺序一遍扫，去掉注释、字符串和带引号的名字（字符串里的 -- 不会被当成注释，注释里的引号也不会被当成字符串） */
    static String bare(String sql, boolean backslash) {
        StringBuilder out = new StringBuilder(sql.length());
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int j = sql.indexOf('\n', i);
                i = j < 0 ? n : j;
                out.append(' ');
            } else if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int j = sql.indexOf("*/", i + 2);
                i = j < 0 ? n : j + 2;
                out.append(' ');
            } else if (c == '\'' || c == '"' || c == '`' || c == '[') {
                char close = c == '[' ? ']' : c;
                int j = i + 1;
                while (j < n) {
                    char d = sql.charAt(j);
                    if (backslash && d == '\\' && c != '[') {
                        j += 2;
                        continue;
                    }
                    if (d == close) {
                        if (c != '[' && j + 1 < n && sql.charAt(j + 1) == close) {
                            j += 2;
                            continue;
                        }
                        break;
                    }
                    j++;
                }
                out.append(c).append(close);
                i = Math.min(j + 1, n);
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static String ident(String name) {
        BizException.check(name != null && IDENT.matcher(name).matches(), "非法标识符：" + name);
        return name;
    }

    // ------------------------------------------------------------------ 查询、元数据、导出

    public ObjectNode ping(ToolPlugin p) {
        long t0 = System.currentTimeMillis();
        return with(p, "", (conn, pool) -> {
            DatabaseMetaData md = conn.getMetaData();
            ObjectNode o = Json.obj();
            o.put("ok", true);
            o.put("product", md.getDatabaseProductName());
            o.put("version", md.getDatabaseProductVersion());
            o.put("driver", md.getDriverName() + " " + md.getDriverVersion());
            o.put("schemas", usesSchemas(conn, pool));
            o.put("elapsed_ms", System.currentTimeMillis() - t0);
            return o;
        });
    }

    public ObjectNode query(ToolPlugin p, String sql, int maxRows, String database) {
        String s = checkReadonly(sql);
        int limit = Math.max(1, Math.min(maxRows <= 0 ? 200 : maxRows, 100_000));
        int timeout = cfg(p).timeout();
        return with(p, database, (conn, pool) -> {
            long t0 = System.currentTimeMillis();
            try (Statement st = conn.createStatement()) {
                quiet(() -> st.setMaxRows(limit + 1));
                quiet(() -> st.setQueryTimeout(timeout));
                quiet(() -> st.setFetchSize(Math.min(limit + 1, 1000)));
                try (ResultSet rs = st.executeQuery(s)) {
                    ObjectNode o = rows(rs, limit);
                    o.put("elapsed_ms", System.currentTimeMillis() - t0);
                    return o;
                }
            }
        });
    }

    private ObjectNode rows(ResultSet rs, int limit) throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        int n = md.getColumnCount();
        ArrayNode cols = Json.arr();
        int[] types = new int[n + 1];
        for (int i = 1; i <= n; i++) {
            types[i] = md.getColumnType(i);
            String type = md.getColumnTypeName(i);
            cols.add(Json.obj().put("name", md.getColumnLabel(i)).put("type", type == null ? "" : type.toLowerCase(Locale.ROOT)));
        }
        ArrayNode rows = Json.arr();
        boolean truncated = false;
        long chars = 0;
        while (rs.next()) {
            if (rows.size() >= limit) {
                truncated = true;
                break;
            }
            ArrayNode r = Json.arr();
            for (int i = 1; i <= n; i++) {
                JsonNode v = cell(rs, i, types[i]);
                chars += v.isTextual() ? v.asText().length() + 4 : 12;
                r.add(v);
            }
            rows.add(r);
            if (chars > MAX_RESULT_CHARS) {
                truncated = true;
                break;
            }
        }
        ObjectNode o = Json.obj();
        o.set("columns", cols);
        o.set("rows", rows);
        o.put("row_count", rows.size());
        o.put("truncated", truncated);
        return o;
    }

    private static final JsonNodeFactory F = JsonNodeFactory.instance;

    private static JsonNode cell(ResultSet rs, int i, int type) throws SQLException {
        switch (type) {
            case Types.DATE -> {
                java.sql.Date d = rs.getDate(i);
                return d == null ? F.nullNode() : F.textNode(d.toLocalDate().toString());
            }
            case Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> {
                Timestamp t = rs.getTimestamp(i);
                return t == null ? F.nullNode() : F.textNode(t.toLocalDateTime().format(TS));
            }
            case Types.TIME, Types.TIME_WITH_TIMEZONE -> {
                java.sql.Time t = rs.getTime(i);
                return t == null ? F.nullNode() : F.textNode(t.toString());
            }
            case Types.BIT, Types.BOOLEAN -> {
                boolean b = rs.getBoolean(i);
                return rs.wasNull() ? F.nullNode() : F.booleanNode(b);
            }
            case Types.REAL, Types.FLOAT, Types.DOUBLE -> {
                double v = rs.getDouble(i);
                return rs.wasNull() || Double.isNaN(v) || Double.isInfinite(v) ? F.nullNode() : F.numberNode(v);
            }
            case Types.CLOB, Types.NCLOB -> {
                String s = rs.getString(i);
                return s == null ? F.nullNode() : F.textNode(cut(s));
            }
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> {
                byte[] b = rs.getBytes(i);
                if (b == null) return F.nullNode();
                String s = new String(b, StandardCharsets.UTF_8);
                return F.textNode(s.indexOf('�') < 0 ? cut(s) : cut(HexFormat.of().formatHex(b, 0, Math.min(b.length, MAX_CELL / 2))));
            }
            default -> {
                Object o = rs.getObject(i);
                return value(o);
            }
        }
    }

    private static JsonNode value(Object o) throws SQLException {
        if (o == null) return F.nullNode();
        if (o instanceof BigDecimal d) {
            try {
                if (d.signum() == 0 || d.stripTrailingZeros().scale() <= 0) {
                    long l = d.longValueExact();
                    if (Math.abs(l) < (1L << 53)) return F.numberNode(l);
                }
            } catch (ArithmeticException ignored) {
                // 超出 long：按浮点
            }
            return F.numberNode(d.doubleValue());
        }
        if (o instanceof Integer || o instanceof Long || o instanceof Short || o instanceof Byte) return F.numberNode(((Number) o).longValue());
        if (o instanceof java.math.BigInteger b) return b.bitLength() < 53 ? F.numberNode(b.longValue()) : F.textNode(b.toString());
        if (o instanceof Number n) {
            double v = n.doubleValue();
            return Double.isNaN(v) || Double.isInfinite(v) ? F.nullNode() : F.numberNode(v);
        }
        if (o instanceof Boolean b) return F.booleanNode(b);
        if (o instanceof Timestamp t) return F.textNode(t.toLocalDateTime().format(TS));
        if (o instanceof java.sql.Date d) return F.textNode(d.toLocalDate().toString());
        if (o instanceof java.time.LocalDateTime t) return F.textNode(t.format(TS));
        if (o instanceof java.time.OffsetDateTime t) return F.textNode(t.toLocalDateTime().format(TS));
        if (o instanceof Clob c) return F.textNode(cut(c.getSubString(1, (int) Math.min(c.length(), MAX_CELL))));
        if (o instanceof Blob b) return F.textNode("[二进制 " + b.length() + " 字节]");
        if (o instanceof Array a) {
            try {
                Object arr = a.getArray();
                return F.textNode(cut(arr instanceof Object[] objs ? Json.write(Json.tree(objs)) : String.valueOf(arr)));
            } catch (Exception e) {
                return F.textNode(cut(String.valueOf(a)));
            }
        }
        if (o instanceof byte[] b) return F.textNode(cut(HexFormat.of().formatHex(b, 0, Math.min(b.length, MAX_CELL / 2))));
        return F.textNode(cut(String.valueOf(o)));
    }

    private static String cut(String s) {
        return s.length() <= MAX_CELL ? s : s.substring(0, MAX_CELL);
    }

    public ObjectNode databases(ToolPlugin p) {
        return with(p, "", (conn, pool) -> {
            DatabaseMetaData md = conn.getMetaData();
            boolean schemas = usesSchemas(conn, pool);
            Set<String> names = new LinkedHashSet<>();
            try (ResultSet rs = schemas ? md.getSchemas() : md.getCatalogs()) {
                while (rs.next() && names.size() < 2000) {
                    String n = rs.getString(schemas ? "TABLE_SCHEM" : "TABLE_CAT");
                    if (n != null && !HIDDEN_SCHEMAS.contains(n.toLowerCase(Locale.ROOT)) && !n.toLowerCase(Locale.ROOT).startsWith("pg_")
                            && !n.toLowerCase(Locale.ROOT).startsWith("apex_") && !n.toLowerCase(Locale.ROOT).startsWith("flows_")) names.add(n);
                }
            }
            ArrayNode a = Json.arr();
            names.forEach(a::add);
            ObjectNode o = Json.obj();
            o.set("databases", a);
            return o;
        });
    }

    /** 当前连接对应的默认库（schema 或 catalog） */
    private String current(Connection conn, Pool pool) throws SQLException {
        return usesSchemas(conn, pool) ? conn.getSchema() : conn.getCatalog();
    }

    public ObjectNode tables(ToolPlugin p, String database) {
        return with(p, database, (conn, pool) -> {
            String db = database == null || database.isBlank() ? current(conn, pool) : database.trim();
            boolean schemas = usesSchemas(conn, pool);
            DatabaseMetaData md = conn.getMetaData();
            ArrayNode a = Json.arr();
            for (String name : variants(db)) {
                try (ResultSet rs = md.getTables(schemas ? null : name, schemas ? name : null, "%", null)) {
                    while (rs.next() && a.size() < 5000) {
                        String type = nz(rs.getString("TABLE_TYPE")).toUpperCase(Locale.ROOT);
                        if (!type.isEmpty() && (!(type.contains("TABLE") || type.contains("VIEW")) || type.contains("SYSTEM")
                                || type.contains("TEMPORARY") || type.contains("TOAST"))) continue;
                        String owner = nz(rs.getString(schemas ? "TABLE_SCHEM" : "TABLE_CAT"));
                        if (name == null && HIDDEN_SCHEMAS.contains(owner.toLowerCase(Locale.ROOT))) continue;
                        a.add(Json.obj().put("database", owner.isEmpty() ? nz(name) : owner).put("name", rs.getString("TABLE_NAME"))
                                .put("comment", nz(rs.getString("REMARKS"))).putNull("row_count").put("type", type));
                    }
                }
                if (!a.isEmpty()) break;
            }
            ObjectNode o = Json.obj();
            o.set("tables", a);
            return o;
        });
    }

    public ObjectNode describe(ToolPlugin p, String database, String table) {
        String db0 = database == null ? "" : database.trim();
        String tb0 = table == null ? "" : table.trim();
        if (db0.isEmpty() && tb0.contains(".")) {
            db0 = tb0.substring(0, tb0.lastIndexOf('.'));
            tb0 = tb0.substring(tb0.lastIndexOf('.') + 1);
        }
        ident(tb0);
        final String dbIn = db0;
        final String tbIn = tb0;
        return with(p, dbIn, (conn, pool) -> {
            String db = dbIn.isEmpty() ? current(conn, pool) : dbIn;
            boolean schemas = usesSchemas(conn, pool);
            DatabaseMetaData md = conn.getMetaData();
            for (String d : variants(db)) {
                for (String t : variants(tbIn)) {
                    ArrayNode cols = Json.arr();
                    try (ResultSet rs = md.getColumns(schemas ? null : d, schemas ? d : null, t, "%")) {
                        while (rs.next() && cols.size() < 2000) {
                            String type = nz(rs.getString("TYPE_NAME"));
                            int size = rs.getInt("COLUMN_SIZE");
                            if (!rs.wasNull() && size > 0 && type.toLowerCase(Locale.ROOT).matches(".*(char|binary).*")) type = type + "(" + size + ")";
                            cols.add(Json.obj().put("name", rs.getString("COLUMN_NAME")).put("type", type.toLowerCase(Locale.ROOT))
                                    .put("comment", nz(rs.getString("REMARKS"))).put("key", false));
                        }
                    }
                    if (cols.isEmpty()) continue;
                    Set<String> keys = new LinkedHashSet<>();
                    try (ResultSet rs = md.getPrimaryKeys(schemas ? null : d, schemas ? d : null, t)) {
                        while (rs.next()) keys.add(rs.getString("COLUMN_NAME"));
                    } catch (SQLException ignored) {
                        // 有的库不给主键信息
                    }
                    for (JsonNode c : cols) if (keys.contains(c.path("name").asText())) ((ObjectNode) c).put("key", true);
                    String comment = "";
                    try (ResultSet rs = md.getTables(schemas ? null : d, schemas ? d : null, t, null)) {
                        if (rs.next()) comment = nz(rs.getString("REMARKS"));
                    } catch (SQLException ignored) {
                        // 表注释拿不到不影响
                    }
                    ObjectNode o = Json.obj();
                    o.put("database", d);
                    o.put("table", t);
                    o.put("comment", comment);
                    o.set("columns", cols);
                    o.putNull("row_count");
                    return o;
                }
            }
            throw new BizException("表不存在或没有权限：" + db + "." + tbIn);
        });
    }

    /** 名字原样、全大写、全小写都试一下（Oracle、达梦、Db2 里不加引号的名字是大写，PostgreSQL 是小写） */
    private static List<String> variants(String name) {
        Set<String> s = new LinkedHashSet<>();
        if (name == null || name.isBlank()) {
            s.add(null);
        } else {
            s.add(name);
            s.add(name.toUpperCase(Locale.ROOT));
            s.add(name.toLowerCase(Locale.ROOT));
        }
        return new ArrayList<>(s);
    }

    public ObjectNode sample(ToolPlugin p, String database, String table, String column, int limit) {
        String tb = ident(table);
        String col = ident(column);
        int n = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 200));
        int timeout = cfg(p).timeout();
        return with(p, database, (conn, pool) -> {
            String q = conn.getMetaData().getIdentifierQuoteString();
            q = q == null || q.isBlank() ? "" : q.trim();
            String db = database == null || database.isBlank() ? "" : ident(database.trim());
            String from = (db.isEmpty() ? "" : q + db + q + ".") + q + tb + q;
            String sql = "SELECT " + q + col + q + " AS v, COUNT(*) AS c FROM " + from + " GROUP BY " + q + col + q + " ORDER BY COUNT(*) DESC";
            try (Statement st = conn.createStatement()) {
                quiet(() -> st.setMaxRows(n));
                quiet(() -> st.setQueryTimeout(timeout));
                ArrayNode vals = Json.arr();
                try (ResultSet rs = st.executeQuery(sql)) {
                    while (rs.next()) {
                        ObjectNode v = Json.obj();
                        v.set("value", value(rs.getObject(1)));
                        v.put("count", rs.getLong(2));
                        vals.add(v);
                    }
                }
                ObjectNode o = Json.obj();
                o.set("values", vals);
                return o;
            }
        });
    }

    /** 把查询结果流式写成 CSV（UTF-8 BOM，Excel 能直接打开）；路径必须在 data/files 下 */
    public ObjectNode export(ToolPlugin p, String sql, String path, int maxRows, JsonNode mask, JsonNode headers, String database) {
        String s = checkReadonly(sql);
        Path root = storage.root().resolve("files").toAbsolutePath().normalize();
        Path target = Paths.get(path == null ? "" : path).toAbsolutePath().normalize();
        BizException.check(target.startsWith(root) && !target.equals(root), "导出路径必须在 data/files 下");
        int limit = Math.max(1, Math.min(maxRows <= 0 ? 100_000 : maxRows, 2_000_000));
        Set<String> masked = new LinkedHashSet<>();
        if (mask != null && mask.isArray()) mask.forEach(m -> masked.add(m.asText("").toLowerCase(Locale.ROOT)));
        int timeout = Math.max(cfg(p).timeout(), 600);
        return with(p, database, (conn, pool) -> {
            Files.createDirectories(target.getParent());
            long rows = 0;
            boolean truncated = false;
            try (Statement st = conn.createStatement(); OutputStream os = Files.newOutputStream(target);
                 BufferedWriter w = new BufferedWriter(new OutputStreamWriter(os, StandardCharsets.UTF_8))) {
                quiet(() -> st.setMaxRows(limit + 1));
                quiet(() -> st.setQueryTimeout(timeout));
                quiet(() -> st.setFetchSize(1000));
                w.write('﻿');
                try (ResultSet rs = st.executeQuery(s)) {
                    ResultSetMetaData md = rs.getMetaData();
                    int n = md.getColumnCount();
                    boolean[] hide = new boolean[n + 1];
                    int[] types = new int[n + 1];
                    List<String> head = new ArrayList<>();
                    for (int i = 1; i <= n; i++) {
                        hide[i] = masked.contains(md.getColumnLabel(i).toLowerCase(Locale.ROOT));
                        types[i] = md.getColumnType(i);
                        head.add(headers != null && headers.isArray() && headers.size() == n ? headers.get(i - 1).asText("") : md.getColumnLabel(i));
                    }
                    writeRow(w, head);
                    List<String> vals = new ArrayList<>(n);
                    while (rs.next()) {
                        if (rows >= limit) {
                            truncated = true;
                            break;
                        }
                        vals.clear();
                        for (int i = 1; i <= n; i++) {
                            JsonNode v = cell(rs, i, types[i]);
                            String t = v.isNull() ? null : v.isTextual() ? v.asText() : v.toString();
                            if (hide[i]) t = mask(t);
                            vals.add(t == null ? "" : t);
                        }
                        writeRow(w, vals);
                        rows++;
                    }
                }
            }
            ObjectNode o = Json.obj();
            o.put("path", target.toString());
            o.put("rows", rows);
            o.put("truncated", truncated);
            return o;
        });
    }

    private static void writeRow(BufferedWriter w, List<String> vals) throws IOException {
        for (int i = 0; i < vals.size(); i++) {
            if (i > 0) w.write(',');
            String v = vals.get(i);
            if (v.indexOf(',') >= 0 || v.indexOf('"') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) {
                w.write('"');
                w.write(v.replace("\"", "\"\""));
                w.write('"');
            } else {
                w.write(v);
            }
        }
        w.write("\r\n");
    }

    /** 和执行器 app/masking.py 的 mask_value 一致：保留前 3 位和后 2 位，中间打码；短值整体打码 */
    static String mask(String s) {
        if (s == null || s.isEmpty()) return s;
        int n = s.codePointCount(0, s.length());
        if (n <= 5) return "*".repeat(n);
        int[] cps = s.codePoints().toArray();
        return new String(cps, 0, 3) + "*".repeat(Math.min(6, n - 5)) + new String(cps, n - 2, 2);
    }

    // ------------------------------------------------------------------ 小工具

    private static String brief(SQLException e) {
        String m = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        m = m.replaceAll("\\s+", " ").trim();
        return m.length() <= 800 ? m : m.substring(0, 800);
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String limit(String s, int max) {
        return s == null ? null : s.length() <= max ? s : s.substring(0, max);
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        try {
            if (c != null) c.close();
        } catch (Exception ignored) {
            // 关不掉就算了
        }
    }

    private static void quietDelete(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            // 删不掉不影响
        }
    }
}
