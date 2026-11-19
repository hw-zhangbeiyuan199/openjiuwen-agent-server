package com.jiuwen.credit.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** JsonExtractor 四级降级解析测试。 */
class JsonExtractorTest {

    @Test
    void shouldReturnNullForNull() {
        assertThat(JsonExtractor.extractJsonNode(null)).isNull();
    }

    @Test
    void shouldParsePlainJson() {
        Object result = JsonExtractor.extractJsonNode("{\"a\":1,\"summary\":\"x\"}");
        assertThat(result).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) result;
        assertThat(map).containsEntry("a", 1).containsEntry("summary", "x");
    }

    @Test
    void shouldStripMarkdownFence() {
        Object result = JsonExtractor.extractJsonNode("说明文字\n```json\n{\"a\": 2}\n```\n结尾");
        assertThat(result).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) result).get("a")).isEqualTo(2);
    }

    @Test
    void shouldUnwrapArrayTakeLastObject() {
        Object result = JsonExtractor.extractJsonNode("[{\"a\":1},{\"b\":2}]");
        assertThat(result).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) result).get("b")).isEqualTo(2);
    }

    @Test
    void shouldExtractEmbeddedObject() {
        Object result = JsonExtractor.extractJsonNode("前置说明 {\"conclusion\":\"APPROVED\"} 后置说明");
        assertThat(result).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) result).get("conclusion")).isEqualTo("APPROVED");
    }

    @Test
    void shouldExtractEmbeddedArray() {
        Object result = JsonExtractor.extractJsonNode("文本 [\"a\", \"b\"] 文本");
        assertThat(result).isInstanceOf(List.class);
        @SuppressWarnings("unchecked")
        List<Object> list = (List<Object>) result;
        assertThat(list).containsExactly("a", "b");
    }

    @Test
    void shouldExtractInnerObjectBeforeArrayLikePython() {
        // 对齐 Python 行为：先提取 {...} 再提取 [...]，故数组内嵌对象会返回内层对象
        Object result = JsonExtractor.extractJsonNode("文本 [{\"risk_id\":\"R0001\"}] 文本");
        assertThat(result).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) result).get("risk_id")).isEqualTo("R0001");
    }

    @Test
    void shouldReturnRawTextWhenAllFail() {
        String text = "这不是 JSON";
        assertThat(JsonExtractor.extractJsonNode(text)).isEqualTo(text);
    }

    @Test
    void shouldPassThroughMapInput() {
        Map<String, Object> input = Map.of("a", 1);
        assertThat(JsonExtractor.extractJsonNode(input)).isSameAs(input);
    }
}
