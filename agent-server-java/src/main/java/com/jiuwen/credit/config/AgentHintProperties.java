package com.jiuwen.credit.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * AgentHint（KV Cache 亲和调度 agent_hint 协议）开关。
 *
 * <p>参考 qa-agent-demo：生效需双级开关同时打开——</p>
 * <ul>
 *   <li>agent 级：{@code ReActAgentConfig.enableKvCacheAffinity = true}</li>
 *   <li>client 级：provider=AscendAffinity 且 {@code extensions.kv_cache.mode=affinity}</li>
 * </ul>
 * <p>两级开关在框架 KVCacheModelCallHook 中求“与”，任一关闭则请求体完全不出现 agent_hint 字段。</p>
 */
@Data
@ConfigurationProperties(prefix = "agent-hint")
public class AgentHintProperties {

    /** 默认关闭：请求体不携带 agent_hint */
    private boolean enabled = false;
}
