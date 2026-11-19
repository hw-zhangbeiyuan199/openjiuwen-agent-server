package com.jiuwen.credit.core;

import com.jiuwen.credit.config.AgentHintProperties;
import com.jiuwen.credit.config.AgentProperties;
import com.jiuwen.credit.config.AppProperties;
import com.jiuwen.credit.config.LangfuseProperties;
import com.jiuwen.credit.config.LlmProperties;
import com.jiuwen.credit.observability.LangfuseLabelRail;
import com.jiuwen.credit.observability.LangfuseTelemetry;
import com.jiuwen.credit.tools.CreditDataTool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.extensions.tracerotel.OtelRail;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * ReActAgent 通用构建器（对齐 Python 版 agent_builder + sys_operation）。
 *
 * <p>构建顺序（框架实测约束）：注册 SysOperation → agent.configure（含 sys_operation_id）
 * → 挂系统工具卡（read_file/execute_code/execute_cmd，snake_case）→ 注册 skill（渐进式披露）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgentBuilderFactory {

    private static final String[][] SYS_OP_TOOLS = {
            {"fs", "read_file"},
            {"code", "execute_code"},
            {"shell", "execute_cmd"},
    };

    private final LlmProperties llmProperties;
    private final AgentProperties agentProperties;
    private final AgentHintProperties agentHintProperties;
    private final AppProperties appProperties;
    private final LangfuseProperties langfuseProperties;
    private final LangfuseTelemetry langfuseTelemetry;
    private final LlmConfigFactory llmConfigFactory;
    private final CreditDataTool creditDataTool;

    private volatile boolean sysOpRegistered = false;
    private volatile boolean sharedToolRegistered = false;

    /**
     * 构建带渐进式 skill 的 ReActAgent。
     *
     * @param agentId      agent 英文 id（如 survey-customer）
     * @param agentName    展示名（如 客户调查子智能体）
     * @param description  描述
     * @param systemPrompt 系统提示词
     * @param skillNames   需注册的 skill 目录名列表
     */
    public ReActAgent build(String agentId, String agentName, String description,
                            String systemPrompt, List<String> skillNames) {
        String sysOpId = ensureSysOperation();
        registerSharedToolsOnce();

        ReActAgentConfig config = new ReActAgentConfig();
        config.setModelClientConfig(llmConfigFactory.createClientConfig());
        config.setModelConfigObj(llmConfigFactory.createRequestConfig());
        config.setPromptTemplate(List.of(Map.of("role", "system", "content", systemPrompt)));
        config.setMaxIterations(agentProperties.getMaxIterations());
        config.setParallelToolCalls(true);
        config.setSysOperationId(sysOpId);
        // AgentHint agent 级开关（与 ModelClientConfig 的 client 级开关在框架内求“与”）
        if (agentHintProperties.isEnabled()) {
            config.setEnableKvCacheAffinity(true);
        }

        AgentCard card = new AgentCard(agentId, agentName, description);
        ReActAgent agent = new ReActAgent(card);
        agent.configure(config);

        for (String[] opTool : SYS_OP_TOOLS) {
            addSysOpTool(agent, sysOpId, opTool[0], opTool[1]);
        }
        // 信贷取数工具
        agent.getAbilityManager().add(creditDataTool.get().getCard());

        // Langfuse 遥测：OtelRail 产生 OTel span（agent/LLM/tool），
        // label rail 补充 langfuse 展示字段（sessionId=approvalNo 动态取自回调上下文）
        if (langfuseTelemetry.isEnabled()) {
            agent.registerRail(new OtelRail());
            agent.registerRail(new LangfuseLabelRail(langfuseProperties.getTraceName(), agentName,
                    llmConfigFactory.createRequestConfig()));
        }

        // 渐进式注册 skill：仅加载元数据，LLM 通过 read_file / skill_tool 按需读全文
        for (String skillName : skillNames == null ? List.<String>of() : skillNames) {
            Path skillDir = findSkillDir(skillName);
            if (skillDir != null) {
                try {
                    // 注册 SKILL.md 文件本身而非目录：skill 目录含 evals/ 等子目录时，
                    // 目录形态会被框架 registerRoot 按“skills 根”扫描子目录而注册落空
                    // （skill_tool 报 Skill not found），文件形态精确命中单 skill 注册分支
                    Path skillMd = findSkillMdFile(skillDir);
                    String registerPath = skillMd != null ? skillMd.toString() : skillDir.toString();
                    Boolean ok = agent.registerSkill(registerPath).toCompletableFuture().join();
                    if (!Boolean.TRUE.equals(ok)) {
                        log.warn("skill 注册返回失败: {} (agent={})", skillName, agentId);
                    }
                    verifySkillRegistered(agent, skillName, registerPath, agentId);
                } catch (Exception e) {
                    log.error("skill 注册异常: {} (agent={})", skillName, agentId, e);
                }
            } else {
                log.warn("未找到 skill 目录: {}（skills 目录={})", skillName, appProperties.skillsPath());
            }
        }
        return agent;
    }

    /**
     * 注册本地 SysOperation（read_file / execute_code / execute_cmd 工具来源），幂等。
     * 必须在 Runner.start() 之后调用。
     */
    private String ensureSysOperation() {
        String sysOpId = agentProperties.getSysOperationId();
        if (!sysOpRegistered) {
            synchronized (this) {
                if (sysOpRegistered) {
                    return sysOpId;
                }
                String projectRoot = Path.of("").toAbsolutePath().normalize().toString();
                SysOperationCard card = SysOperationCard.builder()
                        .id(sysOpId)
                        .name(sysOpId)
                        .description("信贷智能体本地系统操作（read_file/execute_code/execute_cmd）")
                        .mode(OperationMode.LOCAL)
                        .workConfig(LocalWorkConfig.builder()
                                .workDir(projectRoot)
                                .sandboxRoot(List.of(projectRoot, appProperties.resourcesPath().toString()))
                                .restrictToSandbox(false)
                                .build())
                        .build();
                Runner.resourceMgr().addSysOperation(card, null);
                sysOpRegistered = true;
                log.info("SysOperation 已注册: {} (sandboxRoot={})", sysOpId, projectRoot);
            }
        }
        return sysOpId;
    }

    /** 全局注册 get_data_by_topics 工具（幂等，所有子智能体共享）。 */
    private void registerSharedToolsOnce() {
        if (!sharedToolRegistered) {
            synchronized (this) {
                if (sharedToolRegistered) {
                    return;
                }
                Runner.resourceMgr().addTool(creditDataTool.get());
                sharedToolRegistered = true;
                log.info("共享工具 get_data_by_topics 已注册到 ResourceMgr");
            }
        }
    }

    /**
     * 挂载系统操作工具卡。注意：工具名必须用 snake_case（read_file），
     * camelCase（readFile）查询会得到 null（框架单元测试确认的行为）。
     */
    private void addSysOpTool(ReActAgent agent, String sysOpId, String operationName, String toolName) {
        Object card = Runner.resourceMgr().getSysOpToolCards(sysOpId, operationName, toolName);
        Object resolved = null;
        if (card instanceof List<?> list) {
            resolved = list.isEmpty() ? null : list.get(0);
        } else {
            resolved = card;
        }
        if (resolved instanceof ToolCard toolCard) {
            agent.getAbilityManager().add(toolCard);
        } else {
            log.warn("未获取到系统操作工具卡: {} / {}（agent 将缺少该工具）", operationName, toolName);
        }
    }

    /**
     * 按 skill 名称查找其目录（目录内需含 SKILL.md/Skill.md/skill.md）。
     */
    public Path findSkillDir(String skillName) {
        Path skillsDir = appProperties.skillsPath();
        if (!Files.isDirectory(skillsDir)) {
            return null;
        }
        Path direct = skillsDir.resolve(skillName);
        if (Files.isDirectory(direct) && hasSkillMd(direct)) {
            return direct;
        }
        // 兜底：递归查找同名目录（对齐 Python rglob 逻辑）
        try (Stream<Path> stream = Files.walk(skillsDir, 3)) {
            return stream.filter(Files::isRegularFile)
                    .filter(p -> isSkillMdName(p.getFileName().toString()))
                    .map(Path::getParent)
                    .filter(p -> p != null && skillName.equals(p.getFileName().toString()))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            log.warn("递归查找 skill 目录失败: {}", skillsDir, e);
            return null;
        }
    }

    /** 列出所有可用 skill 名称（skills 目录下含 SKILL.md 的一级目录，供接口校验与提示）。 */
    public List<String> listAvailableSkillNames() {
        Path skillsDir = appProperties.skillsPath();
        if (!Files.isDirectory(skillsDir)) {
            return List.of();
        }
        try (Stream<Path> dirs = Files.list(skillsDir)) {
            return dirs.filter(Files::isDirectory)
                    .filter(AgentBuilderFactory::hasSkillMd)
                    .map(p -> p.getFileName().toString())
                    .sorted()
                    .toList();
        } catch (IOException e) {
            log.warn("列出 skill 目录失败: {}", skillsDir, e);
            return List.of();
        }
    }

    private static boolean hasSkillMd(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(Files::isRegularFile)
                    .anyMatch(p -> isSkillMdName(p.getFileName().toString()));
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isSkillMdName(String fileName) {
        return "SKILL.md".equalsIgnoreCase(fileName);
    }

    /** 返回 skill 目录中的 SKILL.md 文件（兼容大小写变体），无则返回 null。 */
    private static Path findSkillMdFile(Path skillDir) {
        try (Stream<Path> files = Files.list(skillDir)) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> isSkillMdName(p.getFileName().toString()))
                    .findFirst()
                    .orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * 注册复核：框架 SkillUtil.registerSkills 无条件返回 true（丢弃 SkillManager 的实际
     * 注册结果），注册可能静默落空——skill_tool 的名称查找走 SkillManager.get(name) 直查
     * 注册表。此处同样直查，未命中即打 error（含注册表实际键名），保证该问题在服务端
     * 日志可见、可定位。
     */
    private static void verifySkillRegistered(ReActAgent agent, String skillName,
                                              String registeredPath, String agentId) {
        try {
            Object registered = agent.getSkillUtil().getSkillManager().get(skillName);
            if (registered == null) {
                log.error("skill 注册复核失败（skill_tool 将查不到该 skill）: name={} 注册路径={} "
                                + "注册表键={}（agent={}）",
                        skillName, registeredPath,
                        agent.getSkillUtil().getSkillManager().getNames(), agentId);
            }
        } catch (Exception e) {
            log.warn("skill 注册复核异常: {}", skillName, e);
        }
    }

    public LlmProperties getLlmProperties() {
        return llmProperties;
    }
}
