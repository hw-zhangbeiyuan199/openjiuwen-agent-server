package com.jiuwen.credit;

import com.jiuwen.credit.core.AgentBuilderFactory;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.skills.Skill;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * skill 注册链路诊断测试：验证 agent.registerSkill 不同路径形态能否真正进入
 * SkillManager 注册表并被 skill_tool（invokeSkillMetaTool）找到。
 *
 * <p>背景：SkillUtil.registerSkills 无条件返回 true（丢弃实际注册结果），
 * 现状以 skill 目录（含 evals/ 子目录）注册后 skill_tool 报 "Skill not found"。
 * 各变体用例定位可用注册形态，为 AgentBuilderFactory 修复提供依据。</p>
 */
@SpringBootTest
@ActiveProfiles("test")
class SkillRegistrationDiagnosticTest {

    private static final String SKILL = "public-servant-unit-check";
    private static final Path SKILL_DIR = Path.of("resources/skills").resolve(SKILL);

    @Autowired
    private AgentBuilderFactory agentBuilderFactory;

    @SuppressWarnings("unchecked")
    private static Map<String, Object> callSkillTool(ReActAgent agent, Map<String, Object> args) {
        return (Map<String, Object>) ReflectionTestUtils.invokeMethod(agent, "invokeSkillMetaTool", args);
    }

    private ReActAgent newAgentWithoutSkills(String id) {
        return agentBuilderFactory.build(id, "诊断智能体", "skill 注册诊断", "仅用于诊断", List.of());
    }

    /** 现状复现：经 AgentBuilderFactory 目录注册后 skill_tool 应能找到（当前报 Skill not found）。 */
    @Test
    void skillToolShouldFindSkillRegisteredViaDirectory() {
        ReActAgent agent = agentBuilderFactory.build("diag-a", "诊断智能体", "skill 注册诊断",
                "仅用于诊断", List.of(SKILL));
        Map<String, Object> result = callSkillTool(agent, Map.of("skill_name", SKILL, "relative_path", "SKILL.md"));
        assertThat(result).doesNotContainKey("error");
    }

    /** 变体 B：直接注册 SKILL.md 文件路径。 */
    @Test
    void variantB_registerSkillMdFilePath() {
        ReActAgent agent = newAgentWithoutSkills("diag-b");
        agent.registerSkill(SKILL_DIR.resolve("SKILL.md").toString()).toCompletableFuture().join();
        Map<String, Object> result = callSkillTool(agent, Map.of("skill_name", SKILL, "relative_path", "SKILL.md"));
        assertThat(result).doesNotContainKey("error");
    }

    /** 变体 C：注册扁平目录（仅 SKILL.md，无子目录）。 */
    @Test
    void variantC_registerFlatDirectory(@TempDir Path temp) throws IOException {
        Path flat = temp.resolve(SKILL);
        Files.createDirectories(flat);
        Files.copy(SKILL_DIR.resolve("SKILL.md"), flat.resolve("SKILL.md"));
        ReActAgent agent = newAgentWithoutSkills("diag-c");
        agent.registerSkill(flat.toString()).toCompletableFuture().join();
        Map<String, Object> result = callSkillTool(agent, Map.of("skill_name", SKILL, "relative_path", "SKILL.md"));
        assertThat(result).doesNotContainKey("error");
    }

    /** 变体 D：注册 skills 根目录（框架扫描全部子目录）。 */
    @Test
    void variantD_registerSkillsRoot() {
        ReActAgent agent = newAgentWithoutSkills("diag-d");
        agent.registerSkill(Path.of("resources/skills").toString()).toCompletableFuture().join();
        Map<String, Object> result = callSkillTool(agent, Map.of("skill_name", SKILL, "relative_path", "SKILL.md"));
        assertThat(result).doesNotContainKey("error");
    }

    /** 注册表直查：经 AgentBuilderFactory 注册后 SkillManager.get（skill_tool 名称查找的实际路径）应命中。 */
    @Test
    void registryShouldContainSkillAfterRegistration() {
        ReActAgent agent = agentBuilderFactory.build("diag-e", "诊断智能体", "skill 注册诊断",
                "仅用于诊断", List.of(SKILL));
        Skill skill = agent.getSkillUtil().getSkillManager().get(SKILL);
        assertThat(skill).as("注册后注册表应包含 %s（skill_tool 名称查找走 SkillManager.get）", SKILL).isNotNull();
        assertThat(agent.getSkillUtil().getSkillManager().getNames()).contains(SKILL);
    }
}
