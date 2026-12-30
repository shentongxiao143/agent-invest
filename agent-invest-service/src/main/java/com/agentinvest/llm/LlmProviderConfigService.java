package com.agentinvest.llm;

import com.agentinvest.agent.core.port.LlmProviderPort;
import com.agentinvest.common.exception.BusinessException;
import com.agentinvest.common.result.ResultCode;
import com.agentinvest.common.util.SensitiveDataEncryptor;
import com.agentinvest.llm.entity.LlmProviderConfigEntity;
import com.agentinvest.llm.form.LlmProviderConfigForm;
import com.agentinvest.llm.form.TestConnectionForm;
import com.agentinvest.llm.mapper.LlmProviderConfigMapper;
import com.agentinvest.llm.vo.LlmProviderConfigVO;
import com.agentinvest.llm.vo.TestConnectionResultVO;
import com.agentinvest.security.OutboundHttpClientFactory;
import com.agentinvest.security.OutboundUrlValidator;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.URI;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * LLM 提供商配置服务
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LlmProviderConfigService extends ServiceImpl<LlmProviderConfigMapper, LlmProviderConfigEntity> {

    private final ObjectMapper objectMapper;
    private final SensitiveDataEncryptor sensitiveDataEncryptor;
    private final OutboundHttpClientFactory httpClientFactory;
    private final OutboundUrlValidator outboundUrlValidator;
    private final LlmProviderPort llmProviderPort;
    private final TransactionTemplate transactionTemplate;

    public List<LlmProviderConfigVO> listConfigs() {
        List<LlmProviderConfigEntity> rows = list(new LambdaQueryWrapper<LlmProviderConfigEntity>()
                .orderByAsc(LlmProviderConfigEntity::getSortOrder)
                .orderByAsc(LlmProviderConfigEntity::getId));
        return rows.stream().map(row -> {
            LlmProviderConfigVO vo = new LlmProviderConfigVO();
            vo.setProviderId(row.getProviderId());
            vo.setProviderName(row.getProviderName());
            vo.setModelName(row.getModelName());
            vo.setBaseUrl(row.getBaseUrl());
            vo.setTemperature(row.getTemperature());
            vo.setMaxTokens(row.getMaxTokens());
            vo.setActiveFlag(row.getIsActive());
            vo.setSortOrder(row.getSortOrder());
            vo.setApiKeyConfigured(row.getApiKeyEncrypted() != null && !row.getApiKeyEncrypted().isBlank());
            return vo;
        }).toList();
    }

    public void upsertConfig(String providerId, LlmProviderConfigForm form) {
        PreparedProviderConfig prepared = prepareUpsert(providerId, form);
        transactionTemplate.executeWithoutResult(status -> savePreparedConfig(prepared));
        llmProviderPort.reloadProviders();
    }

    private PreparedProviderConfig prepareUpsert(String providerId, LlmProviderConfigForm form) {
        if (providerId == null || providerId.isBlank()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "providerId 不能为空");
        }
        if (form.getProviderName() == null || form.getProviderName().isBlank()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "providerName 不能为空");
        }
        if (form.getModelName() == null || form.getModelName().isBlank()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "modelName 不能为空");
        }
        if (form.getBaseUrl() == null || form.getBaseUrl().isBlank()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "baseUrl 不能为空");
        }

        String normalizedBaseUrl = normalizeBaseUrl(form.getBaseUrl());
        outboundUrlValidator.validateHttpUrl(normalizedBaseUrl, "LLM provider " + providerId + " baseUrl");

        LlmProviderConfigEntity existing = getOne(new LambdaQueryWrapper<LlmProviderConfigEntity>()
                .eq(LlmProviderConfigEntity::getProviderId, providerId)
                .last("LIMIT 1"));
        if ((form.getApiKey() == null || form.getApiKey().isBlank())
                && existing != null
                && existing.getApiKeyEncrypted() != null
                && !existing.getApiKeyEncrypted().isBlank()
                && !sameBaseUrl(normalizedBaseUrl, existing.getBaseUrl())) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "baseUrl 变更时必须重新填写 apiKey");
        }

        // 启用前先验证连接可用性
        if (Boolean.TRUE.equals(form.getActiveFlag())) {
            String apiKey = form.getApiKey();
            if ((apiKey == null || apiKey.isBlank()) && existing != null) {
                apiKey = sensitiveDataEncryptor.decrypt(existing.getApiKeyEncrypted());
            }
            TestConnectionForm testForm = new TestConnectionForm();
            testForm.setBaseUrl(form.getBaseUrl());
            testForm.setModelName(form.getModelName());
            testForm.setApiKey(apiKey);
            TestConnectionResultVO testResult = testConnection(testForm);
            if (!testResult.getSuccessFlag()) {
                throw new BusinessException(ResultCode.BAD_REQUEST,
                        "连接测试失败，无法启用: " + testResult.getMessage());
            }
        }

        return new PreparedProviderConfig(
                providerId,
                form.getProviderName(),
                form.getModelName(),
                normalizedBaseUrl,
                form.getApiKey(),
                form.getTemperature(),
                form.getMaxTokens(),
                form.getActiveFlag(),
                form.getSortOrder(),
                existing != null ? existing.getId() : null);
    }

    private void savePreparedConfig(PreparedProviderConfig prepared) {
        if (prepared.existingId() != null) {
            LlmProviderConfigEntity existing = getById(prepared.existingId());
            if (existing == null) {
                throw new BusinessException(ResultCode.LLM_PROVIDER_NOT_FOUND, "provider 不存在");
            }
            existing.setProviderName(prepared.providerName());
            existing.setModelName(prepared.modelName());
            existing.setBaseUrl(prepared.baseUrl());
            existing.setTemperature(prepared.temperature());
            existing.setMaxTokens(prepared.maxTokens());
            existing.setIsActive(prepared.activeFlag());
            existing.setSortOrder(prepared.sortOrder());
            if (prepared.apiKey() != null && !prepared.apiKey().isBlank()) {
                existing.setApiKeyEncrypted(sensitiveDataEncryptor.encrypt(prepared.apiKey()));
            }
            updateById(existing);
            return;
        }

        LlmProviderConfigEntity entity = new LlmProviderConfigEntity();
        entity.setProviderId(prepared.providerId());
        entity.setProviderName(prepared.providerName());
        entity.setModelName(prepared.modelName());
        if (prepared.apiKey() != null && !prepared.apiKey().isBlank()) {
            entity.setApiKeyEncrypted(sensitiveDataEncryptor.encrypt(prepared.apiKey()));
        }
        entity.setBaseUrl(prepared.baseUrl());
        entity.setTemperature(prepared.temperature());
        entity.setMaxTokens(prepared.maxTokens());
        entity.setIsActive(prepared.activeFlag());
        entity.setSortOrder(prepared.sortOrder());
        save(entity);
    }

    public void deleteConfig(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            throw new BusinessException(ResultCode.BAD_REQUEST, "providerId 不能为空");
        }
        boolean removed = Boolean.TRUE.equals(transactionTemplate.execute(status ->
                remove(new LambdaQueryWrapper<LlmProviderConfigEntity>()
                        .eq(LlmProviderConfigEntity::getProviderId, providerId))));
        if (!removed) {
            throw new BusinessException(ResultCode.LLM_PROVIDER_NOT_FOUND, "provider 不存在");
        }
        llmProviderPort.reloadProviders();
    }

    /**
     * 通过 providerId 测试已存储的连接配置
     * 服务端自行读取加密存储的 apiKey，前端无需传递明文 Key
     */
    public TestConnectionResultVO testConnectionByProviderId(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return TestConnectionResultVO.fail("providerId 不能为空");
        }
        LlmProviderConfigEntity entity = getOne(new LambdaQueryWrapper<LlmProviderConfigEntity>()
                .eq(LlmProviderConfigEntity::getProviderId, providerId)
                .last("LIMIT 1"));
        if (entity == null) {
            return TestConnectionResultVO.fail("未找到 provider: " + providerId);
        }
        TestConnectionForm form = new TestConnectionForm();
        form.setProviderId(providerId);
        form.setBaseUrl(entity.getBaseUrl());
        form.setModelName(entity.getModelName());
        return testConnection(form);
    }

    public TestConnectionResultVO testConnection(TestConnectionForm form) {
        if (form.getBaseUrl() == null || form.getBaseUrl().isBlank()) {
            return TestConnectionResultVO.fail("baseUrl 不能为空");
        }
        if (form.getModelName() == null || form.getModelName().isBlank()) {
            return TestConnectionResultVO.fail("modelName 不能为空");
        }
        String apiKey = resolveApiKey(form);
        if (apiKey == null || apiKey.isBlank()) {
            return TestConnectionResultVO.fail("apiKey 不能为空");
        }

        try {
            String requestUrl = normalizeBaseUrl(form.getBaseUrl()) + "/chat/completions";
            URI requestUri = outboundUrlValidator.validateHttpUrl(requestUrl, "LLM provider test connection");
            // 探测请求不传 temperature：部分模型（如推理模型）只接受特定温度（常见为 1），
            // 传入固定值会导致“连接测试”误报失败；不传时由服务端使用模型默认值。
            Map<String, Object> body = Map.of(
                    "model", form.getModelName(),
                    "messages", List.of(Map.of("role", "user", "content", "ping")),
                    "max_tokens", 1
            );
            String bodyJson = objectMapper.writeValueAsString(body);

            ResponseEntity<String> response = testConnectionClient()
                    .post()
                    .uri(requestUri)
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .body(bodyJson)
                    .retrieve()
                    .toEntity(String.class);

            if (response.getStatusCode().is2xxSuccessful()) {
                return TestConnectionResultVO.success("连接成功");
            }

            String message = "连接失败，status=" + response.getStatusCode().value();
            if (response.getBody() != null && !response.getBody().isBlank()) {
                message = message + ", body=" + truncate(response.getBody(), 240);
            }
            return TestConnectionResultVO.fail(message);
        } catch (RestClientResponseException ex) {
            String message = "连接失败，status=" + ex.getStatusCode().value();
            if (ex.getResponseBodyAsString() != null && !ex.getResponseBodyAsString().isBlank()) {
                message = message + ", body=" + truncate(ex.getResponseBodyAsString(), 240);
            }
            return TestConnectionResultVO.fail(message);
        } catch (JsonProcessingException ex) {
            log.warn("llm_provider_test_request_encode_failed baseUrl={} model={} message={}",
                    form.getBaseUrl(), form.getModelName(), ex.getMessage(), ex);
            return TestConnectionResultVO.fail("请求编码失败: " + ex.getMessage());
        } catch (RuntimeException ex) {
            log.warn("llm_provider_test_runtime_failed baseUrl={} model={} message={}",
                    form.getBaseUrl(), form.getModelName(), ex.getMessage(), ex);
            return TestConnectionResultVO.fail("连接异常: " + ex.getMessage());
        }
    }

    private RestClient testConnectionClient() {
        Duration timeout = Duration.ofSeconds(10);
        return httpClientFactory.restClient(timeout, timeout);
    }

    String resolveApiKey(TestConnectionForm form) {
        if (form.getApiKey() != null && !form.getApiKey().isBlank()) {
            return form.getApiKey();
        }
        if (form.getProviderId() == null || form.getProviderId().isBlank()) {
            return null;
        }
        LlmProviderConfigEntity entity = getOne(new LambdaQueryWrapper<LlmProviderConfigEntity>()
                .eq(LlmProviderConfigEntity::getProviderId, form.getProviderId())
                .last("LIMIT 1"));
        if (entity == null || entity.getApiKeyEncrypted() == null || entity.getApiKeyEncrypted().isBlank()) {
            return null;
        }
        if (!sameBaseUrl(form.getBaseUrl(), entity.getBaseUrl())) {
            return null;
        }
        return sensitiveDataEncryptor.decrypt(entity.getApiKeyEncrypted());
    }

    private boolean sameBaseUrl(String left, String right) {
        return left != null && right != null
                && normalizeBaseUrl(left).equals(normalizeBaseUrl(right));
    }

    private String normalizeBaseUrl(String baseUrl) {
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private String truncate(String value, int maxLen) {
        if (value == null || value.length() <= maxLen) {
            return value;
        }
        return value.substring(0, maxLen) + "...";
    }

    private record PreparedProviderConfig(
            String providerId,
            String providerName,
            String modelName,
            String baseUrl,
            String apiKey,
            BigDecimal temperature,
            Integer maxTokens,
            Boolean activeFlag,
            Integer sortOrder,
            Long existingId
    ) {}
}
