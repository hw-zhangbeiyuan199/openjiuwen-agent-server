package com.jiuwen.credit.observability;

import com.jiuwen.credit.config.LangfuseProperties;
import com.openjiuwen.core.session.tracer.TracerHandlerRegistry;
import com.openjiuwen.extensions.tracerotel.OtelAgentHandler;
import com.openjiuwen.extensions.tracerotel.OtelTracerConfig;
import com.openjiuwen.extensions.tracerotel.OtelTracerSetup;
import com.openjiuwen.extensions.tracerotel.OtelWorkflowHandler;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Langfuse 遥测装配（对齐示例 22_java_langfuse 的三层机制，Spring 生命周期化）：
 *
 * <ol>
 *   <li>OTel SDK：OtelTracerConfig → OTLP/HTTP exporter → BatchSpanProcessor → SdkTracerProvider</li>
 *   <li>全局 handler：OtelAgentHandler（agent/LLM/tool span，含 gen_ai.usage token 数）
 *       + OtelWorkflowHandler（工作流组件 span）注册到 TracerHandlerRegistry</li>
 *   <li>每个子 ReActAgent 由 AgentBuilderFactory 挂 OtelRail + LangfuseLabelRail</li>
 * </ol>
 *
 * <p>handler 注册是进程级静态操作，发生在 @PostConstruct；agent 惰性构建晚于此，顺序天然满足。
 * 上报失败仅 SDK 告警，不影响业务。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LangfuseTelemetry {

    public static final String AGENT_HANDLER_ID = "credit_langfuse_agent";
    public static final String WORKFLOW_HANDLER_ID = "credit_langfuse_workflow";
    public static final String TRACER_NAME = "jiuwen.credit.survey";
    private static final String INGESTION_VERSION = "4";
    private static final int MAX_ATTR_LENGTH = 32768;

    private final LangfuseProperties properties;

    private SdkTracerProvider provider;

    @PostConstruct
    void start() {
        if (!properties.isEnabled()) {
            log.info("Langfuse 遥测未启用（langfuse.enabled=false）");
            return;
        }
        if (!properties.isConfigured()) {
            log.warn("Langfuse 已启用但 base-url/public-key/secret-key 未配置，遥测跳过");
            return;
        }
        OtelTracerConfig config = buildConfig();
        provider = SdkTracerProvider.builder()
                .setResource(Resource.getDefault().merge(Resource.create(Attributes.builder()
                        .put("service.name", properties.getServiceName())
                        .put("service.version", properties.getServiceVersion())
                        .build())))
                .addSpanProcessor(BatchSpanProcessor.builder(OtelTracerSetup.createOtlpExporter(config)).build())
                .build();
        Tracer tracer = provider.get(TRACER_NAME);
        TracerHandlerRegistry.registerHandler(AGENT_HANDLER_ID, new OtelAgentHandler(tracer, config));
        TracerHandlerRegistry.registerHandler(WORKFLOW_HANDLER_ID, new OtelWorkflowHandler(tracer, config));
        log.info("Langfuse 遥测已启用: {} (endpoint={})", properties.getBaseUrl(), config.getExporterEndpoint());
    }

    /** 构建 Langfuse OTLP 配置：endpoint = base-url + /api/public/otel，Basic 认证 + ingestion v4 协议头。 */
    OtelTracerConfig buildConfig() {
        String auth = "Basic " + Base64.getEncoder().encodeToString(
                (properties.getPublicKey() + ":" + properties.getSecretKey()).getBytes(StandardCharsets.UTF_8));
        return OtelTracerConfig.builder()
                .exporterType("otlp")
                .protocol("http")
                .exporterEndpoint(normalizeBaseUrl() + "/api/public/otel")
                .headers(Map.of(
                        "Authorization", auth,
                        "x-langfuse-ingestion-version", INGESTION_VERSION))
                .isRedactionEnabled(properties.isRedactionEnabled())
                .maxAttrLength(MAX_ATTR_LENGTH)
                .build();
    }

    private String normalizeBaseUrl() {
        return properties.getBaseUrl().replaceAll("/+$", "");
    }

    /** 遥测是否真正激活（供 AgentBuilderFactory 决定是否挂 rail）。 */
    public boolean isEnabled() {
        return provider != null;
    }

    @PreDestroy
    void stop() {
        if (provider == null) {
            return;
        }
        try {
            TracerHandlerRegistry.unregisterHandler(AGENT_HANDLER_ID);
            TracerHandlerRegistry.unregisterHandler(WORKFLOW_HANDLER_ID);
            provider.forceFlush().join(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("Langfuse flush 异常: {}", e.getMessage());
        } finally {
            provider.close();
            provider = null;
        }
        log.info("Langfuse 遥测已停止");
    }
}
