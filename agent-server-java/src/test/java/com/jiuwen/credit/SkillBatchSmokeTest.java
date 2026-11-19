package com.jiuwen.credit;

import com.jiuwen.credit.service.SkillBatchService;
import com.jiuwen.credit.core.AgentBuilderFactory;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * skill 批量并行执行接口冒烟测试（无 LLM 调用）：
 * 通用模板一致性（所有 skill agent 的 system 完全相同）、工具装配、REST 校验。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SkillBatchSmokeTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private SkillBatchService skillBatchService;

    @Autowired
    private AgentBuilderFactory agentBuilderFactory;

    @Test
    void allSkillAgentsShouldShareIdenticalSystemPrompt() {
        ReActAgent customer = skillBatchService.buildSkillAgent("customer-basic-review");
        ReActAgent guarantee = skillBatchService.buildSkillAgent("guarantee-review");
        String customerPrompt = systemPromptOf(customer);
        String guaranteePrompt = systemPromptOf(guarantee);
        // 通用模板：两个 skill 的 system 完全一致
        assertThat(customerPrompt).isEqualTo(guaranteePrompt);
        assertThat(customerPrompt).isEqualTo(SkillBatchService.COMMON_SYSTEM_PROMPT);
    }

    @Test
    void builtAgentShouldCarryToolsAndSingleSkill() {
        ReActAgent agent = skillBatchService.buildSkillAgent("guarantee-review");
        List<String> toolNames = agent.getAbilityManager().listToolInfo().stream()
                .map(ToolInfo::getName).toList();
        assertThat(toolNames).contains("get_data_by_topics", "read_file");
        assertThat(agent.getConfig()).isInstanceOf(ReActAgentConfig.class);
    }

    @Test
    void availableSkillNamesShouldContainAllThirteen() {
        List<String> available = agentBuilderFactory.listAvailableSkillNames();
        assertThat(available).hasSize(13);
        assertThat(available).contains(
                "customer-basic-review", "guarantee-review", "loan-purpose-review",
                "enterprise-address-review");
    }

    @Test
    void executeShouldRejectBlankApprovalNo() throws Exception {
        mockMvc.perform(post("/api/agents/survey/skills/batch/execute")
                        .contentType("application/json")
                        .content("{\"approvalNo\":\"\",\"task\":\"客户信息调查\",\"skills\":[\"guarantee-review\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void executeShouldRejectEmptySkillList() throws Exception {
        mockMvc.perform(post("/api/agents/survey/skills/batch/execute")
                        .contentType("application/json")
                        .content("{\"approvalNo\":\"AP1\",\"task\":\"\",\"skills\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void executeShouldRejectMissingBody() throws Exception {
        mockMvc.perform(post("/api/agents/survey/skills/batch/execute")
                        .contentType("application/json")
                        .content("{}"))
                .andExpect(status().isBadRequest());
    }

    private static String systemPromptOf(ReActAgent agent) {
        ReActAgentConfig config = (ReActAgentConfig) agent.getConfig();
        List<Map<String, Object>> template = config.getPromptTemplate();
        assertThat(template).isNotEmpty();
        return String.valueOf(template.get(0).get("content"));
    }
}
