package com.jiuwen.credit.observability;

import com.jiuwen.credit.config.LangfuseProperties;
import com.openjiuwen.core.session.tracer.TracerHandlerRegistry;
import com.openjiuwen.extensions.tracerotel.OtelTracerConfig;
import com.openjiuwen.extensions.tracerotel.OtelTracerSetup;
import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import org.junit.jupiter.api.Test;

import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** LangfuseTelemetry 单元测试：配置拼接、开关行为、handler 注册/注销、OTLP 传输协议。 */
class LangfuseTelemetryTest {

    private LangfuseProperties props(String baseUrl, String publicKey, String secretKey) {
        LangfuseProperties p = new LangfuseProperties();
        p.setEnabled(true);
        p.setBaseUrl(baseUrl);
        p.setPublicKey(publicKey);
        p.setSecretKey(secretKey);
        return p;
    }

    @Test
    void shouldBuildEndpointAndAuthHeaders() {
        LangfuseTelemetry telemetry = new LangfuseTelemetry(
                props("http://172.27.245.183:3000/", "pk-test", "sk-test"));
        OtelTracerConfig config = telemetry.buildConfig();
        assertThat(config.getExporterEndpoint())
                .isEqualTo("http://172.27.245.183:3000/api/public/otel");
        assertThat(config.getProtocol()).isEqualTo("http");
        assertThat(config.getExporterType()).isEqualTo("otlp");
        assertThat(config.getHeaders()).containsEntry("x-langfuse-ingestion-version", "4");
        String auth = config.getHeaders().get("Authorization");
        assertThat(auth).startsWith("Basic ");
        String decoded = new String(
                Base64.getDecoder().decode(auth.substring("Basic ".length())), StandardCharsets.UTF_8);
        assertThat(decoded).isEqualTo("pk-test:sk-test");
    }

    @Test
    void disabledShouldNotRegisterHandlers() {
        LangfuseProperties p = props("http://172.27.245.183:3000", "pk", "sk");
        p.setEnabled(false);
        LangfuseTelemetry telemetry = new LangfuseTelemetry(p);
        telemetry.start();
        try {
            assertThat(telemetry.isEnabled()).isFalse();
            assertThat(TracerHandlerRegistry.getAgentHandlers())
                    .doesNotContainKey(LangfuseTelemetry.AGENT_HANDLER_ID);
            assertThat(TracerHandlerRegistry.getWorkflowHandlers())
                    .doesNotContainKey(LangfuseTelemetry.WORKFLOW_HANDLER_ID);
        } finally {
            telemetry.stop();
        }
    }

    @Test
    void missingKeysShouldSkipTelemetry() {
        LangfuseTelemetry telemetry = new LangfuseTelemetry(
                props("http://172.27.245.183:3000", "", ""));
        telemetry.start();
        try {
            assertThat(telemetry.isEnabled()).isFalse();
        } finally {
            telemetry.stop();
        }
    }

    @Test
    void enabledShouldRegisterAndUnregisterHandlers() {
        // 指向本地不可达地址：handler 注册本身不产生 span，无上报流量
        LangfuseTelemetry telemetry = new LangfuseTelemetry(
                props("http://127.0.0.1:1", "pk", "sk"));
        telemetry.start();
        try {
            assertThat(telemetry.isEnabled()).isTrue();
            assertThat(TracerHandlerRegistry.getAgentHandlers())
                    .containsKey(LangfuseTelemetry.AGENT_HANDLER_ID);
            assertThat(TracerHandlerRegistry.getWorkflowHandlers())
                    .containsKey(LangfuseTelemetry.WORKFLOW_HANDLER_ID);
        } finally {
            telemetry.stop();
        }
        assertThat(TracerHandlerRegistry.getAgentHandlers())
                .doesNotContainKey(LangfuseTelemetry.AGENT_HANDLER_ID);
        assertThat(TracerHandlerRegistry.getWorkflowHandlers())
                .doesNotContainKey(LangfuseTelemetry.WORKFLOW_HANDLER_ID);
    }

    @Test
    void batchProcessorShouldPostToLangfuseOtlpPathWithAuth() throws Exception {
        AtomicReference<String> path = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicReference<String> ingestion = new AtomicReference<>();
        AtomicReference<byte[]> body = new AtomicReference<>();
        HttpServer receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/", request -> {
            path.set(request.getRequestURI().getPath());
            authorization.set(request.getRequestHeaders().getFirst("Authorization"));
            ingestion.set(request.getRequestHeaders().getFirst("x-langfuse-ingestion-version"));
            body.set(request.getRequestBody().readAllBytes());
            request.getResponseHeaders().set("Content-Type", "application/x-protobuf");
            request.sendResponseHeaders(200, -1);
            request.close();
        });
        receiver.start();
        try {
            LangfuseTelemetry telemetry = new LangfuseTelemetry(
                    props("http://127.0.0.1:" + receiver.getAddress().getPort(), "public-test", "secret-test"));
            OtelTracerConfig config = telemetry.buildConfig();
            try (SdkTracerProvider provider = SdkTracerProvider.builder()
                    .addSpanProcessor(BatchSpanProcessor.builder(OtelTracerSetup.createOtlpExporter(config)).build())
                    .build()) {
                provider.get("unit-test").spanBuilder("transport-check").startSpan().end();
                assertThat(provider.forceFlush().join(10, TimeUnit.SECONDS).isSuccess()).isTrue();
            }
            assertThat(path.get()).isEqualTo("/api/public/otel/v1/traces");
            assertThat(new String(Base64.getDecoder().decode(
                    authorization.get().substring("Basic ".length())), StandardCharsets.UTF_8))
                    .isEqualTo("public-test:secret-test");
            assertThat(ingestion.get()).isEqualTo("4");
            assertThat(body.get().length).isPositive();
        } finally {
            receiver.stop(0);
        }
    }
}
