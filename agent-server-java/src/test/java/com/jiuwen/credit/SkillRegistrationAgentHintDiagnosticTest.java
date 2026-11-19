package com.jiuwen.credit;

import com.jiuwen.credit.core.AgentBuilderFactory;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * skill 注册诊断（AgentHint 开启变体）：复现真实服务器的 agent-hint.enabled=true 环境，
 * 验证 skill_tool 能否找到注册的 skill——排查 AgentHint/KVCache 与 skill 系统的相互影响。
 */
@SpringBootTest(properties = "agent-hint.enabled=true")
@ActiveProfiles("test")
class SkillRegistrationAgentHintDiagnosticTest {

    private static final String SKILL = "public-servant-unit-check";

    @Autowired
    private AgentBuilderFactory agentBuilderFactory;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> callSkillTool(ReActAgent agent, Map<String, Object> args) {
        return (Map<String, Object>) ReflectionTestUtils.invokeMethod(agent, "invokeSkillMetaTool", args);
    }

    @Test
    void skillToolShouldFindSkillWhenAgentHintEnabled() {
        ReActAgent agent = agentBuilderFactory.build("diag-hint", "诊断智能体", "skill 注册诊断",
                "仅用于诊断", List.of(SKILL));
        Map<String, Object> result = callSkillTool(agent, Map.of("skill_name", SKILL, "relative_path", "SKILL.md"));
        assertThat(result).doesNotContainKey("error");
    }
}
