package com.jiuwen.credit;

import com.jiuwen.credit.core.SubAgentConfig;
import com.jiuwen.credit.core.SubAgentConfigLoader;
import com.jiuwen.credit.service.SurveyService;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.workflow.Workflow;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 冒烟测试（对齐 Python 版 test_smoke.py：无需 LLM Key 即可运行）：
 * 上下文启动、子智能体/skill/工具注册、工作流构建、REST 基础行为。
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SurveySmokeTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private SurveyService surveyService;

    @Autowired
    private SubAgentConfigLoader subAgentConfigLoader;

    @Test
    void healthShouldReturnUp() throws Exception {
        mockMvc.perform(get("/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void executeShouldRejectBlankApprovalNo() throws Exception {
        mockMvc.perform(post("/api/agents/survey/execute")
                        .contentType("application/json")
                        .content("{\"approvalNo\":\"\",\"task\":\"客户信息调查\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void executeShouldRejectMissingBody() throws Exception {
        mockMvc.perform(post("/api/agents/survey/execute")
                        .contentType("application/json")
                        .content("{}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void shouldBuildFourSubAgentsWithSkillsAndTools() {
        Map<String, ReActAgent> agents = surveyService.getOrBuildAgents();
        assertThat(agents).containsOnlyKeys("customer", "enterprise", "loan", "guarantee");

        for (Map.Entry<String, ReActAgent> entry : agents.entrySet()) {
            ReActAgent agent = entry.getValue();
            List<String> toolNames = agent.getAbilityManager().listToolInfo().stream()
                    .map(ToolInfo::getName).toList();
            // 信贷取数工具 + read_file（skill.md 渐进式披露的读取通道）
            assertThat(toolNames).contains("get_data_by_topics", "read_file");
            // skill 注册成功后按需加载元工具（skill_tool）会自动出现
            assertThat(toolNames).anyMatch(name -> name.toLowerCase().contains("skill"));
        }

        // 每个 yml 声明的 skill 配置完整
        for (SubAgentConfig cfg : subAgentConfigLoader.load().values()) {
            assertThat(cfg.getSkills()).isNotEmpty();
        }
    }

    @Autowired
    private com.jiuwen.credit.workflow.SurveyWorkflowBuilder workflowBuilder;

    @Test
    void shouldBuildForkJoinWorkflow() {
        Map<String, ReActAgent> agents = surveyService.getOrBuildAgents();
        Workflow workflow = workflowBuilder.build(agents);
        assertThat(workflow).isNotNull();
        assertThat(workflow.getCard().getId()).isEqualTo("survey");
        assertThat(workflow.getCard().getName()).isEqualTo("贷前调查");
    }
}
