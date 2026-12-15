package com.get.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.get.common.BizException;
import com.get.common.Crypto;
import com.get.common.Json;
import com.get.config.AppProperties;
import com.get.entity.ModelEntities.ModelDef;
import com.get.entity.ModelEntities.ModelProvider;
import com.get.mapper.Mappers.ModelDefMapper;
import com.get.mapper.Mappers.ModelProviderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** 模型引用解析：providerKey/modelId -> 执行器调用参数；费用计算 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ModelService {
    private final ModelProviderMapper providerMapper;
    private final ModelDefMapper defMapper;
    private final Crypto crypto;
    private final AppProperties props;

    public record Resolved(ModelProvider provider, ModelDef model) {
        public String ref() {
            return provider.getProviderKey() + "/" + model.getModelId();
        }
    }

    public Resolved resolve(String spaceId, String ref) {
        if (ref == null || !ref.contains("/")) throw new BizException("未配置模型，请先在「空间配置 → 模型管理」添加模型");
        int i = ref.indexOf('/');
        String pk = ref.substring(0, i), mid = ref.substring(i + 1);
        ModelProvider p = providerMapper.selectOne(new LambdaQueryWrapper<ModelProvider>()
                .eq(ModelProvider::getSpaceId, spaceId).eq(ModelProvider::getProviderKey, pk));
        if (p == null) throw new BizException("模型 Provider 不存在: " + pk);
        ModelDef d = defMapper.selectOne(new LambdaQueryWrapper<ModelDef>()
                .eq(ModelDef::getProviderId, p.getId()).eq(ModelDef::getModelId, mid).last("limit 1"));
        if (d == null) throw new BizException("模型不存在: " + ref);
        return new Resolved(p, d);
    }

    /** 当前空间默认模型（is_default 优先，否则第一个） */
    public String defaultRef(String spaceId) {
        var providers = providerMapper.selectList(new LambdaQueryWrapper<ModelProvider>().eq(ModelProvider::getSpaceId, spaceId));
        String first = null;
        for (ModelProvider p : providers) {
            for (ModelDef d : defMapper.selectList(new LambdaQueryWrapper<ModelDef>().eq(ModelDef::getProviderId, p.getId()))) {
                String ref = p.getProviderKey() + "/" + d.getModelId();
                if (Boolean.TRUE.equals(d.getIsDefault())) return ref;
                if (first == null) first = ref;
            }
        }
        return first;
    }

    /** ref 为空时取空间默认模型 */
    public Resolved resolveOrDefault(String spaceId, String ref) {
        return resolve(spaceId, ref == null || ref.isBlank() ? defaultRef(spaceId) : ref);
    }

    /** 给执行器的模型调用参数（含解密后的 key） */
    public ObjectNode toExecutorSpec(Resolved r) {
        ObjectNode n = Json.obj();
        n.put("ref", r.ref());
        n.put("provider", r.provider().getProviderKey());
        n.put("model", r.model().getModelId());
        n.put("base_url", r.provider().getBaseUrl());
        n.put("api_key", crypto.decrypt(r.provider().getApiKeyEnc()));
        n.put("api_type", r.provider().getApiType());
        n.put("max_tokens", r.model().getMaxTokens());
        n.put("level", r.model().getLevel());
        if (r.model().getExtra() != null) n.set("extra", r.model().getExtra());
        return n;
    }

    /** 执行器的 models 数组：[主模型]；ref 为空用空间默认模型 */
    public ArrayNode specs(String spaceId, String refOrNull) {
        ArrayNode a = Json.arr();
        a.add(toExecutorSpec(resolveOrDefault(spaceId, refOrNull)));
        return a;
    }

    /** 元/百万 token；任一价格缺失返回 null（前端显示“未配置价格”） */
    public BigDecimal cost(Resolved r, long in, long out, long cacheRead) {
        ModelDef d = r.model();
        if (d.getInputPrice() == null || d.getOutputPrice() == null) return null;
        BigDecimal m = BigDecimal.valueOf(1_000_000);
        BigDecimal cachePrice = d.getCachePrice() == null ? d.getInputPrice() : d.getCachePrice();
        long freshIn = Math.max(0, in - cacheRead);
        return d.getInputPrice().multiply(BigDecimal.valueOf(freshIn))
                .add(cachePrice.multiply(BigDecimal.valueOf(cacheRead)))
                .add(d.getOutputPrice().multiply(BigDecimal.valueOf(out)))
                .divide(m, 6, RoundingMode.HALF_UP);
    }

    /** 第一个空间：把环境变量里的模型网关写成默认 Provider + 默认模型 */
    @EventListener
    public void onSpaceCreated(SpaceCreatedEvent e) {
        try {
            AppProperties.Seed seed = props.getSeed();
            if (!e.first() || isBlank(seed.getLlmBaseUrl()) || isBlank(seed.getLlmApiKey())) return;
            ModelProvider p = new ModelProvider();
            p.setSpaceId(e.spaceId());
            p.setProviderKey("default");
            p.setName("默认模型网关");
            p.setBaseUrl(seed.getLlmBaseUrl().trim());
            p.setApiKeyEnc(crypto.encrypt(seed.getLlmApiKey().trim()));
            p.setApiType(isBlank(seed.getLlmApiType()) ? "anthropic" : seed.getLlmApiType());
            p.setStatus("available");
            p.setCreatedBy(e.ownerId());
            providerMapper.insert(p);
            ModelDef d = new ModelDef();
            d.setProviderId(p.getId());
            d.setModelId(isBlank(seed.getLlmModel()) ? "claude-opus-5-5" : seed.getLlmModel().trim());
            d.setDisplayName(d.getModelId());
            d.setLevel("medium");
            d.setContextWindow(200000);
            d.setMaxTokens(16000);
            d.setIsDefault(true);
            defMapper.insert(d);
            log.info("seeded default model provider for space {}", e.spaceId());
        } catch (Exception ex) {
            log.warn("seed model provider failed: {}", ex.getMessage());
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
