package com.jiuwen.credit.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 应用资源目录配置。
 *
 * <p>对齐 Python 版目录约定：skills / data / sub-agents.yml 位于文件系统
 * {@code resources/} 目录（非 classpath），保证 LLM 可通过 read_file 读取 SKILL.md 全文。</p>
 */
@Data
@ConfigurationProperties(prefix = "app")
public class AppProperties {

    /** 资源根目录（相对路径基于运行时工作目录，即项目根） */
    private String resourcesDir = "./resources";

    /** 数据文件名（兼容保留：随机池模式下取数在 data 目录内随机命中任一主题格式
     *  文件，不再锁定该文件；实际池成员见 DataMapper#KNOWN_TOPICS 结构识别） */
    private String dataFile = "RCBM_data.json";

    public Path resourcesPath() {
        return Paths.get(resourcesDir).toAbsolutePath().normalize();
    }

    public Path skillsPath() {
        return resourcesPath().resolve("skills");
    }

    public Path dataPath() {
        return resourcesPath().resolve("data");
    }

    public Path subAgentsYmlPath() {
        return resourcesPath().resolve("sub-agents.yml");
    }

    public boolean resourcesReady() {
        return Files.isDirectory(skillsPath()) && Files.isRegularFile(subAgentsYmlPath());
    }
}
