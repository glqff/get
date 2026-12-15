package com.get.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Json;
import com.get.service.OpenMcpService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

/**
 * GET 自己的 MCP 服务（Model Context Protocol，Streamable HTTP 传输）。
 * 对外地址是 {GET_PUBLIC_URL}/mcp（Nginx 转到这里的 /api/open/mcp），请求头带 Authorization: Bearer 访问令牌。
 *
 * 实现的是协议里「无状态、只有工具」的最小子集：
 * - POST 一条 JSON-RPC 请求，直接以 application/json 返回结果（不开事件流）；通知和客户端回应返回 202。
 * - 支持 initialize / ping / tools/list / tools/call；资源和提示词的清单返回空。
 * - GET、DELETE 返回 405：没有服务端主动推送，也没有需要显式结束的会话。
 * 身份校验在 AuthInterceptor：访问令牌只能用于这里，身份和空间以令牌登记的为准。工具本身在 OpenMcpService。
 */
@Slf4j
@RestController
@RequestMapping("/api/open/mcp")
@RequiredArgsConstructor
public class OpenMcpController {
    /** 支持的协议版本，新的在前；客户端要的版本在这里面就用它的，否则回最新的 */
    public static final List<String> VERSIONS = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
    private static final String INSTRUCTIONS = "GET 是一个智能问数（Chat BI）平台。想要数据时用 ask_data 直接用自然语言提问，"
            + "它会选表、套用登记的指标口径、经过数据权限过滤后查询，并返回回答、关键数字、数据表和 SQL；"
            + "一次提问通常要 30~90 秒，没等到结果就用 get_answer 继续取。"
            + "想先了解有什么数据：list_tables / describe_table / list_metrics。报表用 list_reports / get_report。"
            + "空间里登记的命令行工具（如飞书 CLI）用 list_cli_tools / cli_help / run_cli，写操作默认是关着的。";

    private final OpenMcpService service;

    @PostMapping
    public ResponseEntity<String> post(@RequestBody(required = false) String raw, HttpServletRequest req) {
        checkOrigin(req);
        JsonNode body = raw == null || raw.isBlank() ? null : Json.readQuiet(raw);
        if (body == null) return json(error(null, -32700, "Parse error"));
        if (body.isArray()) {
            // 旧版本协议允许一次发一批
            ArrayNode out = Json.arr();
            for (JsonNode m : body) {
                ObjectNode r = handle(m);
                if (r != null) out.add(r);
            }
            return out.size() == 0 ? ResponseEntity.accepted().build() : json(out);
        }
        ObjectNode r = handle(body);
        return r == null ? ResponseEntity.accepted().build() : json(r);
    }

    @GetMapping
    public ResponseEntity<String> get() {
        return notAllowed();
    }

    @DeleteMapping
    public ResponseEntity<String> delete() {
        return notAllowed();
    }

    // ------------------------------------------------------------------ JSON-RPC

    private ObjectNode handle(JsonNode m) {
        if (m == null || !m.isObject() || !"2.0".equals(m.path("jsonrpc").asText())) {
            return error(m == null ? null : m.get("id"), -32600, "Invalid Request");
        }
        JsonNode id = m.get("id");
        String method = m.path("method").asText("");
        // 没有 id 的是通知（如 notifications/initialized）；没有 method 的是客户端对服务端请求的回应。都不需要回应
        if (id == null || id.isNull() || method.isEmpty()) return null;
        JsonNode params = m.path("params");
        try {
            switch (method) {
                case "initialize": {
                    String want = params.path("protocolVersion").asText("");
                    ObjectNode r = Json.obj();
                    r.put("protocolVersion", VERSIONS.contains(want) ? want : VERSIONS.get(0));
                    ObjectNode caps = Json.obj();
                    caps.set("tools", Json.obj().put("listChanged", false));
                    r.set("capabilities", caps);
                    r.set("serverInfo", Json.obj().put("name", "get").put("title", "GET 智能问数").put("version", "1.0.0"));
                    r.put("instructions", INSTRUCTIONS);
                    return result(id, r);
                }
                case "ping":
                    return result(id, Json.obj());
                case "tools/list": {
                    ObjectNode r = Json.obj();
                    r.set("tools", service.listTools());
                    return result(id, r);
                }
                case "tools/call": {
                    String name = params.path("name").asText("");
                    ObjectNode r = service.call(name, params.path("arguments"));
                    if (r == null) return error(id, -32602, "Unknown tool: " + name);
                    return result(id, r);
                }
                case "resources/list":
                    return result(id, emptyList("resources"));
                case "resources/templates/list":
                    return result(id, emptyList("resourceTemplates"));
                case "prompts/list":
                    return result(id, emptyList("prompts"));
                case "logging/setLevel":
                    return result(id, Json.obj());
                default:
                    return error(id, -32601, "Method not found: " + method);
            }
        } catch (BizException e) {
            return error(id, -32000, e.getMessage());
        } catch (Exception e) {
            log.warn("mcp {} failed", method, e);
            return error(id, -32603, "Internal error");
        }
    }

    private static ObjectNode emptyList(String key) {
        ObjectNode r = Json.obj();
        r.set(key, Json.arr());
        return r;
    }

    private static ObjectNode result(JsonNode id, JsonNode result) {
        ObjectNode o = Json.obj();
        o.put("jsonrpc", "2.0");
        o.set("id", id);
        o.set("result", result);
        return o;
    }

    private static ObjectNode error(JsonNode id, int code, String message) {
        ObjectNode o = Json.obj();
        o.put("jsonrpc", "2.0");
        o.set("id", id == null ? Json.M.nullNode() : id);
        o.set("error", Json.obj().put("code", code).put("message", message));
        return o;
    }

    private static ResponseEntity<String> json(JsonNode body) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(Json.write(body));
    }

    private static ResponseEntity<String> notAllowed() {
        return ResponseEntity.status(405).header("Allow", "POST").contentType(MediaType.APPLICATION_JSON)
                .body("{\"error\":\"这个 MCP 服务只接受 POST：没有服务端推送的事件流，也没有需要显式结束的会话\"}");
    }

    /** 浏览器发来的请求必须同源（防止别的网页借用户的浏览器来调用）；命令行和 AI 客户端不带 Origin，不受影响 */
    private static void checkOrigin(HttpServletRequest req) {
        String origin = req.getHeader("Origin");
        if (origin == null || origin.isBlank()) return;
        String host = req.getHeader("Host");
        try {
            URI u = URI.create(origin);
            String withPort = u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
            if (host != null && (host.equalsIgnoreCase(withPort) || host.equalsIgnoreCase(u.getHost()))) return;
        } catch (Exception ignored) {
            // 落到下面统一拒绝
        }
        throw new BizException(403, "不接受来自其他网页的调用");
    }
}
