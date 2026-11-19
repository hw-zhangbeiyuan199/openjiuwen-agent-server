package com.jiuwen.credit.core;

import com.jiuwen.credit.config.AppProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 解析 resources/sub-agents.yml（贷前调查 4 个子智能体定义）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SubAgentConfigLoader {

    private final AppProperties appProperties;

    private volatile Map<String, SubAgentConfig> cache;

    public synchronized Map<String, SubAgentConfig> load() {
        if (cache != null) {
            return cache;
        }
        Path ymlPath = appProperties.subAgentsYmlPath();
        if (!Files.isRegularFile(ymlPath)) {
            throw new IllegalStateException("未找到子智能体配置文件: " + ymlPath);
        }
        Map<String, SubAgentConfig> result = new LinkedHashMap<>();
        try (InputStream in = Files.newInputStream(ymlPath)) {
            Object loaded = new Yaml().load(new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
            if (!(loaded instanceof Map<?, ?> rootMap)) {
                throw new IllegalStateException("sub-agents.yml 结构非法: 顶层应为 map");
            }
            Object subAgents = rootMap.get("sub_agents");
            if (!(subAgents instanceof Map<?, ?> agentsMap)) {
                throw new IllegalStateException("sub-agents.yml 缺少 sub_agents 段");
            }
            for (Map.Entry<?, ?> entry : agentsMap.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (!(entry.getValue() instanceof Map<?, ?> cfgMap)) {
                    continue;
                }
                result.put(key, toConfig(key, cfgMap));
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取 sub-agents.yml 失败: " + ymlPath, e);
        }
        if (result.isEmpty()) {
            throw new IllegalStateException("sub-agents.yml 中未定义任何子智能体");
        }
        log.info("已加载 {} 个子智能体定义: {}", result.size(), result.keySet());
        cache = result;
        return result;
    }

    private SubAgentConfig toConfig(String key, Map<?, ?> cfgMap) {
        SubAgentConfig config = new SubAgentConfig();
        config.setKey(key);
        config.setName(stringValue(cfgMap.get("name"), key));
        config.setDescription(stringValue(cfgMap.get("description"), ""));
        config.setKeywords(stringList(cfgMap.get("keywords")));
        config.setSkills(stringList(cfgMap.get("skills")));
        config.setSystemPrompt(stringValue(cfgMap.get("system-prompt"), ""));
        if (config.getSystemPrompt().isBlank()) {
            log.warn("子智能体 {} 未配置 system-prompt", key);
        }
        return config;
    }

    private static String stringValue(Object value, String defaultVal) {
        if (value instanceof String s && !s.isBlank()) {
            return s;
        }
        return defaultVal;
    }

    private static List<String> stringList(Object value) {
        List<String> result = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    result.add(String.valueOf(item));
                }
            }
        }
        return result;
    }
}
