package com.jiuwen.credit.observability;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** LangfuseLabelRail 展示字段写入测试（InMemorySpanExporter，无网络/LLM）。 */
class LangfuseLabelRailTest {

    @Test
    void shouldMapBusinessFieldsOntoCurrentSpan() {
        InMemorySpanExporter memory = InMemorySpanExporter.create();
        try (SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(memory)).build()) {
            LangfuseLabelRail rail = new LangfuseLabelRail("贷前调查", "客户调查子智能体",
                    Map.of("model", "Deepseek-v4-flash", "temperature", 0.3));
            Span span = provider.get("unit-test").spanBuilder("survey-check").startSpan();
            try (Scope ignored = span.makeCurrent()) {
                rail.labelCurrentSpan("AP2026042200001", "tool",
                        Map.of("data_requirements", "担保信息"),
                        Map.of("result", "APPROVED"));
            } finally {
                span.end();
            }
            var attrs = memory.getFinishedSpanItems().get(0).getAttributes();
            assertThat(attrs.get(AttributeKey.stringKey("langfuse.observation.type"))).isEqualTo("tool");
            assertThat(attrs.get(AttributeKey.stringKey("langfuse.session.id"))).isEqualTo("AP2026042200001");
            assertThat(attrs.get(AttributeKey.stringKey("langfuse.trace.name"))).isEqualTo("贷前调查");
            assertThat(attrs.get(AttributeKey.stringKey("langfuse.trace.metadata.sub_agent")))
                    .isEqualTo("客户调查子智能体");
            assertThat(attrs.get(AttributeKey.stringKey("langfuse.observation.input")))
                    .contains("担保信息");
            assertThat(attrs.get(AttributeKey.stringKey("langfuse.observation.output")))
                    .contains("APPROVED");
            assertThat(attrs.get(AttributeKey.stringKey("langfuse.version"))).isEqualTo("jiuwen-java-guangfa");
        }
    }

    @Test
    void shouldNotFailOnUnparseableInput() {
        InMemorySpanExporter memory = InMemorySpanExporter.create();
        try (SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(memory)).build()) {
            LangfuseLabelRail rail = new LangfuseLabelRail("贷前调查", "测试", null);
            Span span = provider.get("unit-test").spanBuilder("cyclic").startSpan();
            // 自引用对象触发 Jackson 序列化失败也不应抛异常
            Object[] cyclic = new Object[1];
            cyclic[0] = cyclic;
            try (Scope ignored = span.makeCurrent()) {
                rail.labelCurrentSpan("AP1", "agent", cyclic, null);
            } finally {
                span.end();
            }
            var attrs = memory.getFinishedSpanItems().get(0).getAttributes();
            assertThat(attrs.get(AttributeKey.stringKey("langfuse.observation.type"))).isEqualTo("agent");
        }
    }

    @Test
    void defaultPriorityShouldRemainAboveOtelRail() {
        LangfuseLabelRail rail = new LangfuseLabelRail("贷前调查", "测试", null);
        // 保持默认 priority=50（>OtelRail 的 0），label 在 span end 前写入
        assertThat(rail.getPriority()).isGreaterThan(0);
    }
}
