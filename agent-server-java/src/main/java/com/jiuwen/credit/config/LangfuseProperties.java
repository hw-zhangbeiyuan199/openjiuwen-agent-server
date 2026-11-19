package com.jiuwen.credit.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Langfuse 可观测性配置（OpenTelemetry 原生接入，OTLP/HTTP 上报）。
 *
 * <p>链路：ReActAgent → OtelRail → OtelAgentHandler/OtelWorkflowHandler
 * → BatchSpanProcessor → Langfuse /api/public/otel/v1/traces。
 * 采集失败（401/网络）仅记录警告，不影响业务主流程。</p>
 *
 * <p>可用环境变量覆盖：LANGFUSE_ENABLED / LANGFUSE_BASE_URL /
 * LANGFUSE_PUBLIC_KEY / LANGFUSE_SECRET_KEY。</p>
 */
@Data
@ConfigurationProperties(prefix = "langfuse")
public class LangfuseProperties {

    /** 总开关：false 时不注册任何遥测 handler / rail */
    private boolean enabled = true;

    /** Langfuse 根地址（不含 /api/public/otel，代码自动拼接） */
    private String baseUrl = "http://172.27.245.183:3000";

    /** 项目 Public Key */
    private String publicKey = "";

    /** 项目 Secret Key */
    private String secretKey = "";

    /** OTel Resource service.name */
    private String serviceName = "jiuwen-credit-survey-agent";

    /** OTel Resource service.version */
    private String serviceVersion = "0.1.0";

    /** Langfuse 展示的 trace 名称 */
    private String traceName = "贷前调查";

    /** 脱敏开关（默认关闭=明文上报输入输出，与示例一致） */
    private boolean redactionEnabled = false;

    public boolean isConfigured() {
        return baseUrl != null && !baseUrl.isBlank()
                && publicKey != null && !publicKey.isBlank()
                && secretKey != null && !secretKey.isBlank();
    }
}
