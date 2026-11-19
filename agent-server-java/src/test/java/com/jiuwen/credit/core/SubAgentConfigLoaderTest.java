package com.jiuwen.credit.core;

import com.jiuwen.credit.config.AppProperties;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** sub-agents.yml 解析测试。 */
class SubAgentConfigLoaderTest {

    private final SubAgentConfigLoader loader = new SubAgentConfigLoader(new AppProperties());

    @Test
    void shouldLoadFourSubAgents() {
        Map<String, SubAgentConfig> configs = loader.load();
        assertThat(configs).containsOnlyKeys("customer", "enterprise", "loan", "guarantee");
    }

    @Test
    void shouldParseCustomerAgentFields() {
        SubAgentConfig customer = loader.load().get("customer");
        assertThat(customer.getName()).isEqualTo("客户调查子智能体");
        assertThat(customer.getKeywords()).contains("客户", "征信", "涉诉");
        assertThat(customer.getSkills()).contains("customer-basic-review", "customer-litigation-review");
        assertThat(customer.getSystemPrompt()).contains("客户调查分析专家").contains("get_data_by_topics");
    }

    @Test
    void shouldParseAllAgentFields() {
        for (SubAgentConfig cfg : loader.load().values()) {
            assertThat(cfg.getName()).isNotBlank();
            assertThat(cfg.getKeywords()).isNotEmpty();
            assertThat(cfg.getSkills()).isNotEmpty();
            assertThat(cfg.getSystemPrompt()).isNotBlank();
        }
    }

    @Test
    void shouldThrowWhenYmlMissing() {
        AppProperties bad = new AppProperties();
        bad.setResourcesDir("./target/no-such-resources");
        SubAgentConfigLoader badLoader = new SubAgentConfigLoader(bad);
        assertThatThrownBy(badLoader::load).isInstanceOf(IllegalStateException.class);
    }
}
