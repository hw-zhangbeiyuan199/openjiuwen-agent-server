package com.jiuwen.credit;

import com.jiuwen.credit.config.AgentHintProperties;
import com.jiuwen.credit.core.AgentBuilderFactory;
import com.jiuwen.credit.core.LlmConfigFactory;
import com.jiuwen.credit.service.SkillExecutorService;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * skill 并行执行接口冒烟测试（无 LLM 调用）：
 * agent 构建（7 个 skill、工具、AgentHint 全局开关）+ REST 校验。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SkillExecutorSmokeTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private SkillExecutorService skillExecutorService;

    @Autowired
    private AgentBuilderFactory agentBuilderFactory;

    @Autowired
    private LlmConfigFactory llmConfigFactory;

    @Autowired
    private AgentHintProperties agentHintProperties;

    @Test
    void shouldBuildSevenSkillAgentsWithTools() {
        Map<String, SkillExecutorService.SkillAgent> agents = skillExecutorService.getOrBuildSkillAgents();
        assertThat(agents).containsOnlyKeys(
                "customer-basic-review", "customer-litigation-review",
                "enterprise-biz-change-review", "enterprise-address-review",
                "loan-purpose-review", "loan-collateral-review",
                "guarantee-review");
        for (SkillExecutorService.SkillAgent sa : agents.values()) {
            List<String> toolNames = sa.agent().getAbilityManager().listToolInfo().stream()
                    .map(ToolInfo::getName).toList();
            assertThat(toolNames).contains("get_data_by_topics", "read_file");
            assertThat(sa.agent().getConfig()).isInstanceOf(ReActAgentConfig.class);
        }
    }

    @Test
    void agentHintShouldBeOffByDefault() {
        assertThat(agentHintProperties.isEnabled()).isFalse();
        Map<String, SkillExecutorService.SkillAgent> agents = skillExecutorService.getOrBuildSkillAgents();
        for (SkillExecutorService.SkillAgent sa : agents.values()) {
            ReActAgentConfig config = (ReActAgentConfig) sa.agent().getConfig();
            assertThat(config.isEnableKvCacheAffinity()).isFalse();
        }
        ModelClientConfig clientConfig = llmConfigFactory.createClientConfig();
        assertThat(clientConfig.getClientProvider()).isEqualTo("OpenAI");
        assertThat(clientConfig.getExtraFields()).isNullOrEmpty();
    }

    @Test
    void agentHintShouldApplyGloballyWhenEnabled() {
        // 全局开关打开：agent 级 + client 级双开关同时生效（新建 skill agent 验证）
        ReflectionTestUtils.setField(agentHintProperties, "enabled", true);
        try {
            ReActAgent agent = agentBuilderFactory.build(
                    "survey-skill-hint-check", "hint-check", "agenthint 验证",
                    "只负责执行 skill「hint-check」", List.of());
            ReActAgentConfig config = (ReActAgentConfig) agent.getConfig();
            assertThat(config.isEnableKvCacheAffinity()).isTrue();

            ModelClientConfig clientConfig = llmConfigFactory.createClientConfig();
            assertThat(clientConfig.getClientProvider()).isEqualTo("AscendAffinity");
            assertThat(clientConfig.getExtraFields())
                    .isEqualTo(Map.of("extensions", Map.of("kv_cache", Map.of("mode", "affinity"))));
        } finally {
            ReflectionTestUtils.setField(agentHintProperties, "enabled", false);
        }
    }

    @Test
    void executeShouldRejectBlankApprovalNo() throws Exception {
        mockMvc.perform(post("/api/agents/survey/skills/execute")
                        .contentType("application/json")
                        .content("{\"approvalNo\":\"\",\"task\":\"客户信息调查\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void executeShouldRejectMissingBody() throws Exception {
        mockMvc.perform(post("/api/agents/survey/skills/execute")
                        .contentType("application/json")
                        .content("{}"))
                .andExpect(status().isBadRequest());
    }
}
