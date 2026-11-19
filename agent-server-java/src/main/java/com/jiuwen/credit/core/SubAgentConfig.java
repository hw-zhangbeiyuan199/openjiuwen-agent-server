package com.jiuwen.credit.core;

import lombok.Data;

import java.util.List;

/**
 * 子智能体定义（来自 resources/sub-agents.yml）。
 */
@Data
public class SubAgentConfig {

    /** 英文 key（同时作为工作流节点 id 与 shared 聚合 key） */
    private String key;

    /** 展示名（如“客户调查子智能体”） */
    private String name;

    private String description;

    /** task 关键词路由命中词（任一命中即执行；task 为空视为全量） */
    private List<String> keywords;

    /** 该子智能体需要注册的 skill 名称列表（对应 resources/skills 下目录名） */
    private List<String> skills;

    /** 系统提示词 */
    private String systemPrompt;
}
