package com.jiuwen.credit.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * LLM 模型接入配置（OpenAI 兼容协议）。
 */
@Data
@ConfigurationProperties(prefix = "llm")
public class LlmProperties {

    /** 客户端 provider；AgentHint 开启时将被切到 AscendAffinity */
    private String clientProvider = "OpenAI";

    private String apiKey = "";

    private String apiBase = "";

    private String modelName = "";

    private double temperature = 0.3;

    /** 输出上限；skill 输出详细维度 JSON，8192 会截断（finish_reason=length）导致 JSON 解析降级为原始文本 */
    private Integer maxTokens = 16384;

    /** 单次模型调用超时（秒），对齐 Python 版 86400 不设实际上限 */
    private double timeout = 86400.0;

    private int maxRetries = 2;

    private boolean verifySsl = false;

    public boolean hasLlm() {
        return apiKey != null && !apiKey.isBlank()
                && apiBase != null && !apiBase.isBlank()
                && modelName != null && !modelName.isBlank();
    }
}
