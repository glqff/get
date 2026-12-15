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
import com.get.common.Crypto;
import com.get.common.Json;
import com.get.common.R;
import com.get.entity.Agent;
import com.get.entity.ModelEntities.ModelDef;
import com.get.entity.ModelEntities.ModelProvider;
import com.get.mapper.Mappers.AgentMapper;
import com.get.mapper.Mappers.ModelDefMapper;
import com.get.mapper.Mappers.ModelProviderMapper;
import com.get.service.ExecutorClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 模型配置：Provider（网关地址 + 密钥 + 协议类型）与模型；密钥只返回掩码 */
@Slf4j
@RestController
@RequestMapping("/api/models")
@RequiredArgsConstructor
public class ModelController {
    private static final Set<String> API_TYPES = Set.of("anthropic", "openai-completions", "openai-responses");
    private static final Set<String> LEVELS = Set.of("low", "medium", "high", "xhigh", "max");
    private static final Pattern PROVIDER_KEY = Pattern.compile("^[a-zA-Z][a-zA-Z0-9_-]{0,62}$");

    private final ModelProviderMapper providerMapper;
    private final ModelDefMapper defMapper;
    private final AgentMapper agentMapper;
    private final Crypto crypto;
    private final ExecutorClient executor;

    // ------------------------------------------------------------------ Provider

    @GetMapping("/providers")
    public R<List<ObjectNode>> providers() {
        List<ObjectNode> out = new ArrayList<>();
        for (ModelProvider p : listProviders(UserContext.spaceId())) out.add(view(p));
        return R.ok(out);
    }

    @PostMapping("/providers")
    @RequirePerm(Perm.MODEL_MANAGE)
    public R<ObjectNode> createProvider(@RequestBody JsonNode b) {
        String spaceId = UserContext.spaceId();
        String key = text(b, "providerKey");
        BizException.check(key != null && PROVIDER_KEY.matcher(key).matches(), "Provider 标识须以字母开头，只能包含字母、数字、下划线、横线");
        BizException.check(providerMapper.selectCount(new LambdaQueryWrapper<ModelProvider>()
                .eq(ModelProvider::getSpaceId, spaceId).eq(ModelProvider::getProviderKey, key)) == 0, "Provider 标识已存在: " + key);
        ModelProvider p = new ModelProvider();
        p.setSpaceId(spaceId);
        p.setProviderKey(key);
        p.setStatus("available");
        p.setCreatedBy(UserContext.userId());
        apply(p, b, true);
        providerMapper.insert(p);
        return R.ok(view(providerMapper.selectById(p.getId())));
    }

    @PutMapping("/providers/{id}")
    @RequirePerm(Perm.MODEL_MANAGE)
    public R<ObjectNode> updateProvider(@PathVariable Long id, @RequestBody JsonNode b) {
        ModelProvider p = provider(UserContext.spaceId(), id);
        String key = text(b, "providerKey");
        BizException.check(key == null || key.isEmpty() || key.equals(p.getProviderKey()), "Provider 标识创建后不可修改（Agent 与用量记录会引用它）");
        apply(p, b, false);
        providerMapper.updateById(p);
        return R.ok(view(providerMapper.selectById(p.getId())));
    }

    @DeleteMapping("/providers/{id}")
    @RequirePerm(Perm.MODEL_MANAGE)
    public R<Void> deleteProvider(@PathVariable Long id) {
        String spaceId = UserContext.spaceId();
        ModelProvider p = provider(spaceId, id);
        defMapper.delete(new LambdaQueryWrapper<ModelDef>().eq(ModelDef::getProviderId, p.getId()));
        providerMapper.deleteById(p.getId());
        // 引用了该 Provider 的 Agent 回退为空间默认模型
        agentMapper.update(null, new LambdaUpdateWrapper<Agent>().eq(Agent::getSpaceId, spaceId)
                .likeRight(Agent::getModelRef, p.getProviderKey() + "/").set(Agent::getModelRef, null));
        return R.ok();
    }

    /** 连通性测试：让执行器用该 Provider 发一次最小请求 */
    @PostMapping("/providers/{id}/test")
    @RequirePerm(Perm.MODEL_MANAGE)
    public R<ObjectNode> testProvider(@PathVariable Long id, @RequestBody(required = false) JsonNode b) {
        ModelProvider p = provider(UserContext.spaceId(), id);
        String modelId = b == null ? null : text(b, "modelId");
        if (modelId == null || modelId.isEmpty()) {
            List<ModelDef> defs = defs(p.getId());
            BizException.check(!defs.isEmpty(), "请先为该 Provider 添加模型，或填写要测试的模型 ID");
            modelId = defs.stream().filter(d -> Boolean.TRUE.equals(d.getIsDefault())).findFirst().orElse(defs.get(0)).getModelId();
        }
        ObjectNode out = Json.obj();
        out.put("modelId", modelId);
        long t0 = System.currentTimeMillis();
        try {
            ObjectNode spec = Json.obj();
            spec.put("ref", p.getProviderKey() + "/" + modelId);
            spec.put("provider", p.getProviderKey());
            spec.put("model", modelId);
            spec.put("base_url", p.getBaseUrl());
            spec.put("api_key", crypto.decrypt(p.getApiKeyEnc()));
            spec.put("api_type", p.getApiType());
            spec.put("max_tokens", 256);
            ObjectNode body = Json.obj();
            body.set("model", spec);
            body.set("messages", Json.arr().add(Json.obj().put("role", "user").put("content", "请只回复：连接成功")));
            body.put("max_tokens", 256);
            JsonNode res = executor.post("/llm/complete", body, 90);
            out.put("ok", true);
            out.put("text", res.path("text").asText(""));
            out.put("durationMs", res.path("duration_ms").asLong(System.currentTimeMillis() - t0));
            if (res.has("usage")) out.set("usage", res.get("usage"));
            out.putNull("error");
        } catch (BizException e) {
            out.put("ok", false);
            out.put("text", "");
            out.put("durationMs", System.currentTimeMillis() - t0);
            out.put("error", e.getMessage());
        }
        return R.ok(out);
    }

    // ------------------------------------------------------------------ 模型

    @PostMapping("/providers/{id}/models")
    @RequirePerm(Perm.MODEL_MANAGE)
    public R<ObjectNode> createModel(@PathVariable Long id, @RequestBody JsonNode b) {
        String spaceId = UserContext.spaceId();
        ModelProvider p = provider(spaceId, id);
        String modelId = text(b, "modelId");
        BizException.check(modelId != null && !modelId.isEmpty() && modelId.length() <= 128, "模型 ID 不能为空且最长 128 个字符");
        BizException.check(defMapper.selectCount(new LambdaQueryWrapper<ModelDef>()
                .eq(ModelDef::getProviderId, p.getId()).eq(ModelDef::getModelId, modelId)) == 0, "该 Provider 下已存在模型: " + modelId);
        ModelDef d = new ModelDef();
        d.setProviderId(p.getId());
        d.setModelId(modelId);
        d.setLevel("medium");
        d.setContextWindow(200000);
        d.setMaxTokens(16000);
        d.setIsDefault(false);
        apply(d, b);
        // 空间里的第一个模型自动成为默认模型
        boolean makeDefault = Boolean.TRUE.equals(d.getIsDefault()) || spaceDefs(spaceId).isEmpty();
        d.setIsDefault(makeDefault);
        defMapper.insert(d);
        if (makeDefault) clearOtherDefaults(spaceId, d.getId());
        return R.ok(view(p, defMapper.selectById(d.getId())));
    }

    @PutMapping("/defs/{id}")
    @RequirePerm(Perm.MODEL_MANAGE)
    public R<ObjectNode> updateModel(@PathVariable Long id, @RequestBody JsonNode b) {
        String spaceId = UserContext.spaceId();
        ModelDef d = def(id);
        ModelProvider p = provider(spaceId, d.getProviderId());
        String oldRef = p.getProviderKey() + "/" + d.getModelId();
        String modelId = text(b, "modelId");
        if (modelId != null && !modelId.isEmpty() && !modelId.equals(d.getModelId())) {
            BizException.check(modelId.length() <= 128, "模型 ID 最长 128 个字符");
            BizException.check(defMapper.selectCount(new LambdaQueryWrapper<ModelDef>()
                    .eq(ModelDef::getProviderId, p.getId()).eq(ModelDef::getModelId, modelId)) == 0, "该 Provider 下已存在模型: " + modelId);
            d.setModelId(modelId);
        }
        apply(d, b);
        defMapper.updateById(d);
        if (Boolean.TRUE.equals(d.getIsDefault())) clearOtherDefaults(spaceId, d.getId());
        String newRef = p.getProviderKey() + "/" + d.getModelId();
        if (!newRef.equals(oldRef)) {
            agentMapper.update(null, new LambdaUpdateWrapper<Agent>().eq(Agent::getSpaceId, spaceId)
                    .eq(Agent::getModelRef, oldRef).set(Agent::getModelRef, newRef));
        }
        return R.ok(view(p, defMapper.selectById(d.getId())));
    }

    @DeleteMapping("/defs/{id}")
    @RequirePerm(Perm.MODEL_MANAGE)
    public R<Void> deleteModel(@PathVariable Long id) {
        String spaceId = UserContext.spaceId();
        ModelDef d = def(id);
        ModelProvider p = provider(spaceId, d.getProviderId());
        defMapper.deleteById(d.getId());
        agentMapper.update(null, new LambdaUpdateWrapper<Agent>().eq(Agent::getSpaceId, spaceId)
                .eq(Agent::getModelRef, p.getProviderKey() + "/" + d.getModelId()).set(Agent::getModelRef, null));
        return R.ok();
    }

    /** 下拉选项：[{providerKey, providerName, models:[{modelId, ref, displayName, level, isDefault}]}] */
    @GetMapping("/options")
    public R<List<ObjectNode>> options() {
        List<ObjectNode> out = new ArrayList<>();
        for (ModelProvider p : listProviders(UserContext.spaceId())) {
            ArrayNode models = Json.arr();
            for (ModelDef d : defs(p.getId())) {
                ObjectNode m = Json.obj();
                m.put("modelId", d.getModelId());
                m.put("ref", p.getProviderKey() + "/" + d.getModelId());
                m.put("displayName", d.getDisplayName() == null || d.getDisplayName().isBlank() ? d.getModelId() : d.getDisplayName());
                m.put("level", d.getLevel());
                m.put("isDefault", Boolean.TRUE.equals(d.getIsDefault()));
                m.put("contextWindow", d.getContextWindow());
                models.add(m);
            }
            if (models.isEmpty()) continue;
            ObjectNode o = Json.obj();
            o.put("providerKey", p.getProviderKey());
            o.put("providerName", p.getName());
            o.put("apiType", p.getApiType());
            o.set("models", models);
            out.add(o);
        }
        return R.ok(out);
    }

    /** 向量模型与 Milvus 状态（执行器 /health/deep） */
    @GetMapping("/embedding")
    public R<JsonNode> embedding() {
        try {
            return R.ok(executor.call("GET", "/health/deep", null, 30));
        } catch (BizException e) {
            return R.ok(Json.obj().put("ok", false).put("error", e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ 辅助

    private void apply(ModelProvider p, JsonNode b, boolean creating) {
        String name = text(b, "name");
        if (name != null && !name.isEmpty()) p.setName(name);
        if (creating && (p.getName() == null || p.getName().isBlank())) p.setName(p.getProviderKey());
        BizException.check(p.getName().length() <= 128, "名称最长 128 个字符");

        String baseUrl = text(b, "baseUrl");
        if (baseUrl != null && !baseUrl.isEmpty()) {
            while (baseUrl.endsWith("/")) baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
            p.setBaseUrl(baseUrl);
        }
        BizException.check(p.getBaseUrl() != null && (p.getBaseUrl().startsWith("http://") || p.getBaseUrl().startsWith("https://")),
                "Base URL 必须以 http:// 或 https:// 开头");
        BizException.check(p.getBaseUrl().length() <= 512, "Base URL 过长");

        String apiType = text(b, "apiType");
        if (apiType != null && !apiType.isEmpty()) p.setApiType(apiType);
        if (p.getApiType() == null) p.setApiType("anthropic");
        BizException.check(API_TYPES.contains(p.getApiType()), "协议类型只能是 anthropic / openai-completions / openai-responses");

        // 密钥：留空 = 不修改
        String apiKey = text(b, "apiKey");
        if (apiKey != null && !apiKey.isEmpty()) p.setApiKeyEnc(crypto.encrypt(apiKey));

        String status = text(b, "status");
        if (status != null && !status.isEmpty()) {
            BizException.check(status.equals("available") || status.equals("disabled"), "状态只能是 available / disabled");
            p.setStatus(status);
        }
    }

    private void apply(ModelDef d, JsonNode b) {
        if (b.has("displayName")) {
            String dn = text(b, "displayName");
            BizException.check(dn == null || dn.length() <= 128, "显示名最长 128 个字符");
            d.setDisplayName(dn == null || dn.isEmpty() ? null : dn);
        }
        String level = text(b, "level");
        if (level != null && !level.isEmpty()) {
            BizException.check(LEVELS.contains(level), "推理强度只能是 low / medium / high / xhigh / max");
            d.setLevel(level);
        }
        if (b.hasNonNull("contextWindow")) {
            int v = b.get("contextWindow").asInt();
            BizException.check(v >= 1000, "上下文窗口至少 1000");
            d.setContextWindow(v);
        }
        if (b.hasNonNull("maxTokens")) {
            int v = b.get("maxTokens").asInt();
            BizException.check(v >= 256 && v <= 128000, "最大输出 token 需在 256 ~ 128000 之间");
            d.setMaxTokens(v);
        }
        if (b.has("inputPrice")) d.setInputPrice(price(b.get("inputPrice")));
        if (b.has("outputPrice")) d.setOutputPrice(price(b.get("outputPrice")));
        if (b.has("cachePrice")) d.setCachePrice(price(b.get("cachePrice")));
        if (b.hasNonNull("isDefault")) d.setIsDefault(b.get("isDefault").asBoolean());
        if (b.has("extra")) {
            JsonNode extra = b.get("extra");
            BizException.check(extra.isNull() || extra.isObject(), "extra 必须是 JSON 对象");
            d.setExtra(extra.isNull() ? Json.obj() : extra);
        }
    }

    private static BigDecimal price(JsonNode n) {
        if (n == null || n.isNull() || (n.isTextual() && n.asText().isBlank())) return null;
        try {
            BigDecimal v = new BigDecimal(n.asText().trim());
            BizException.check(v.signum() >= 0, "价格不能为负数");
            return v;
        } catch (NumberFormatException e) {
            throw new BizException("价格格式不正确: " + n.asText());
        }
    }

    private void clearOtherDefaults(String spaceId, Long keepId) {
        List<Long> providerIds = listProviders(spaceId).stream().map(ModelProvider::getId).toList();
        if (providerIds.isEmpty()) return;
        defMapper.update(null, new LambdaUpdateWrapper<ModelDef>().in(ModelDef::getProviderId, providerIds)
                .ne(ModelDef::getId, keepId).set(ModelDef::getIsDefault, false));
    }

    private List<ModelProvider> listProviders(String spaceId) {
        return providerMapper.selectList(new LambdaQueryWrapper<ModelProvider>()
                .eq(ModelProvider::getSpaceId, spaceId).orderByAsc(ModelProvider::getId));
    }

    private List<ModelDef> defs(Long providerId) {
        return defMapper.selectList(new LambdaQueryWrapper<ModelDef>()
                .eq(ModelDef::getProviderId, providerId).orderByDesc(ModelDef::getIsDefault).orderByAsc(ModelDef::getId));
    }

    private List<ModelDef> spaceDefs(String spaceId) {
        List<Long> providerIds = listProviders(spaceId).stream().map(ModelProvider::getId).toList();
        if (providerIds.isEmpty()) return List.of();
        return defMapper.selectList(new LambdaQueryWrapper<ModelDef>().in(ModelDef::getProviderId, providerIds));
    }

    private ModelProvider provider(String spaceId, Long id) {
        ModelProvider p = id == null ? null : providerMapper.selectById(id);
        if (p == null || !p.getSpaceId().equals(spaceId)) throw BizException.notFound("模型 Provider");
        return p;
    }

    private ModelDef def(Long id) {
        ModelDef d = id == null ? null : defMapper.selectById(id);
        if (d == null) throw BizException.notFound("模型");
        return d;
    }

    private ObjectNode view(ModelProvider p) {
        ObjectNode o = (ObjectNode) Json.tree(p);
        boolean hasKey = p.getApiKeyEnc() != null && !p.getApiKeyEnc().isEmpty();
        o.put("hasApiKey", hasKey);
        o.put("apiKeyMasked", hasKey ? maskKey(p.getApiKeyEnc()) : "");
        ArrayNode models = Json.arr();
        for (ModelDef d : defs(p.getId())) models.add(view(p, d));
        o.set("models", models);
        return o;
    }

    private ObjectNode view(ModelProvider p, ModelDef d) {
        ObjectNode o = (ObjectNode) Json.tree(d);
        o.put("ref", p.getProviderKey() + "/" + d.getModelId());
        o.put("providerKey", p.getProviderKey());
        return o;
    }

    private String maskKey(String enc) {
        try {
            return Crypto.mask(crypto.decrypt(enc));
        } catch (Exception e) {
            return "（密钥无法解密，请重新填写）";
        }
    }

    private static String text(JsonNode b, String field) {
        JsonNode v = b == null ? null : b.get(field);
        return v == null || v.isNull() ? null : v.asText().trim();
    }
}
