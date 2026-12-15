package com.get.service;

import com.get.common.Json;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 会话事件广播：执行中的事件实时推送到所有订阅该会话的浏览器。
 * 事件名：event（SessionEvent）/ delta（{turnId, block, text}）/ turn（ChatTurn）/ session（ChatSession）
 */
@Slf4j
@Component
public class SessionHub {
    private final Map<String, List<SseEmitter>> subs = new ConcurrentHashMap<>();

    public SseEmitter subscribe(String sessionId) {
        SseEmitter e = new SseEmitter(0L);
        subs.computeIfAbsent(sessionId, k -> new CopyOnWriteArrayList<>()).add(e);
        Runnable rm = () -> {
            List<SseEmitter> l = subs.get(sessionId);
            if (l != null) l.remove(e);
        };
        e.onCompletion(rm);
        e.onTimeout(rm);
        e.onError(t -> rm.run());
        try {
            e.send(SseEmitter.event().name("ready").data("{}"));
        } catch (Exception ignored) {
        }
        return e;
    }

    public void publish(String sessionId, String name, Object data) {
        List<SseEmitter> l = subs.get(sessionId);
        if (l == null || l.isEmpty()) return;
        String json = data instanceof String s ? s : Json.write(data);
        for (SseEmitter e : l) {
            try {
                e.send(SseEmitter.event().name(name).data(json));
            } catch (Exception ex) {
                l.remove(e);
            }
        }
    }
}
