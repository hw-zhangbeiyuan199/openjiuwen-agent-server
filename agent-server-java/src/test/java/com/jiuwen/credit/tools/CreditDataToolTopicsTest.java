package com.jiuwen.credit.tools;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** CreditDataTool 取数主题参数解析测试：schema 参数名优先 + topics 历史参数名兼容回退。 */
class CreditDataToolTopicsTest {

    @Test
    void shouldReadDataRequirementsFirst() {
        List<String> topics = CreditDataTool.resolveTopics(Map.of(
                "data_requirements", List.of("信用信息", "影像资料提取信息")));
        assertThat(topics).containsExactly("信用信息", "影像资料提取信息");
    }

    @Test
    void shouldFallbackToLegacyTopicsParam() {
        // 历史 skill 文档以 topics 传参（LLM 按文档调用时 data_requirements 缺失）
        List<String> topics = CreditDataTool.resolveTopics(Map.of(
                "topics", List.of("信用信息")));
        assertThat(topics).containsExactly("信用信息");
    }

    @Test
    void shouldFallbackWhenDataRequirementsEmpty() {
        List<String> topics = CreditDataTool.resolveTopics(Map.of(
                "data_requirements", List.of(),
                "topics", List.of("风险引擎信息")));
        assertThat(topics).containsExactly("风险引擎信息");
    }

    @Test
    void shouldReturnEmptyWhenNoParam() {
        assertThat(CreditDataTool.resolveTopics(Map.of())).isEmpty();
        assertThat(CreditDataTool.resolveTopics(null)).isEmpty();
    }

    @Test
    void shouldAcceptSingleStringTopic() {
        List<String> topics = CreditDataTool.resolveTopics(Map.of(
                "data_requirements", "信用信息"));
        assertThat(topics).containsExactly("信用信息");
    }
}
