package com.get.common;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.fasterxml.jackson.datatype.jsr310.ser.LocalDateTimeSerializer;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/** Jackson 工具。时间格式与 Spring MVC 输出一致（yyyy-MM-dd HH:mm:ss），SSE 推送与接口返回保持统一。 */
public final class Json {
    public static final ObjectMapper M = new ObjectMapper()
            .registerModule(new JavaTimeModule().addSerializer(LocalDateTime.class,
                    new LocalDateTimeSerializer(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))))
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private Json() {}

    public static String write(Object o) {
        try {
            return M.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static JsonNode read(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return M.readTree(s);
        } catch (Exception e) {
            throw new BizException("JSON 格式错误: " + e.getMessage());
        }
    }

    /** 解析失败时返回 null，不抛异常 */
    public static JsonNode readQuiet(String s) {
        try {
            return s == null || s.isBlank() ? null : M.readTree(s);
        } catch (Exception e) {
            return null;
        }
    }

    public static JsonNode tree(Object o) {
        return o == null ? null : M.valueToTree(o);
    }

    public static <T> T convert(Object o, Class<T> type) {
        return M.convertValue(o, type);
    }

    public static ObjectNode obj() {
        return M.createObjectNode();
    }

    public static ArrayNode arr() {
        return M.createArrayNode();
    }

    public static ArrayNode arr(Collection<String> items) {
        ArrayNode a = M.createArrayNode();
        if (items != null) items.forEach(a::add);
        return a;
    }

    public static String text(JsonNode n, String field, String def) {
        if (n == null) return def;
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? def : v.asText();
    }

    /** JSON 数组 -> 字符串列表（非数组返回空列表） */
    public static List<String> strings(JsonNode n) {
        List<String> out = new ArrayList<>();
        if (n != null && n.isArray()) n.forEach(x -> out.add(x.asText()));
        return out;
    }

    public static String uuid() {
        return UUID.randomUUID().toString();
    }
}
