package com.get.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.get.entity.AgentRun;
import com.get.mapper.Mappers.AgentRunMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * 把一次模型调用（评测、记忆 Agent、指标登记、总结等非会话执行）记成一条 agent_run，
 * 用量页面才能统计到全部消耗。usage 形如 {input_tokens, output_tokens, cache_read, cache_write, model_calls, tool_calls}。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UsageRecorder {
    private final AgentRunMapper runMapper;
    private final ModelService modelService;

    public AgentRun record(String spaceId, String agentId, String sessionId, Long turnId, Long userId, String trigger,
                           String purpose, String modelRef, JsonNode usage, long durationMs, String status,
                           String error, JsonNode detail) {
        AgentRun r = new AgentRun();
        r.setSpaceId(spaceId);
        r.setAgentId(agentId);
        r.setSessionId(sessionId);
        r.setTurnId(turnId);
        r.setUserId(userId);
        r.setTriggerType(trigger);
        r.setPurpose(purpose);
        r.setModelRef(modelRef);
        r.setStatus(status == null ? "success" : status);
        long in = usage == null ? 0 : usage.path("input_tokens").asLong();
        long out = usage == null ? 0 : usage.path("output_tokens").asLong();
        long cr = usage == null ? 0 : usage.path("cache_read").asLong();
        r.setInputTokens(in);
        r.setOutputTokens(out);
        r.setCacheRead(cr);
        r.setCacheWrite(usage == null ? 0 : usage.path("cache_write").asLong());
        r.setTurns(usage == null ? 0 : usage.path("model_calls").asInt(in + out > 0 ? 1 : 0));
        r.setToolCalls(usage == null ? 0 : usage.path("tool_calls").asInt());
        r.setDurationMs(durationMs);
        r.setError(error);
        r.setDetail(detail);
        r.setStartedAt(LocalDateTime.now().minusNanos(durationMs * 1_000_000L));
        r.setFinishedAt(LocalDateTime.now());
        try {
            if (modelRef != null && (in > 0 || out > 0)) r.setCost(modelService.cost(modelService.resolve(spaceId, modelRef), in, out, cr));
        } catch (Exception ignored) {
            r.setCost(null);
        }
        try {
            runMapper.insert(r);
        } catch (Exception e) {
            log.warn("record usage failed: {}", e.getMessage());
        }
        return r;
    }
}
