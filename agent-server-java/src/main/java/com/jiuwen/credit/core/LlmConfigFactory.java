package com.jiuwen.credit.core;

import com.jiuwen.credit.config.AgentHintProperties;
import com.jiuwen.credit.config.LlmProperties;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * LLM 双层配置工厂（ModelClientConfig 连接层 + ModelRequestConfig 请求层）。
 *
 * <p>AgentHint 开关在连接层生效：开启时 provider 切到 AscendAffinity 并声明
 * {@code extensions.kv_cache.mode=affinity}（参考 qa-agent-demo），
 * 框架 OpenAIModelClient 据此在每轮推理的请求体顶层注入 agent_hint 字段；
 * 关闭时不携带任何 affinity 声明，agent_hint 完全不出现。</p>
 */
@Component
@RequiredArgsConstructor
public class LlmConfigFactory {

    private final LlmProperties llmProperties;
    private final AgentHintProperties agentHintProperties;

    public ModelClientConfig createClientConfig() {
        ModelClientConfig.Builder builder = ModelClientConfig.builder()
                .apiKey(llmProperties.getApiKey())
                .apiBase(llmProperties.getApiBase())
                .timeout(llmProperties.getTimeout())
                .maxRetries(llmProperties.getMaxRetries())
                .verifySsl(llmProperties.isVerifySsl());
        if (agentHintProperties.isEnabled()) {
            builder.clientProvider("AscendAffinity")
                    .extraFields(Map.of(
                            "extensions", Map.of(
                                    "kv_cache", Map.of("mode", "affinity"))));
        } else {
            builder.clientProvider(llmProperties.getClientProvider());
        }
        return builder.build();
    }

    public ModelRequestConfig createRequestConfig() {
        return ModelRequestConfig.builder()
                .modelName(llmProperties.getModelName())
                .temperature(llmProperties.getTemperature())
                .maxTokens(llmProperties.getMaxTokens())
                .build();
    }
}
