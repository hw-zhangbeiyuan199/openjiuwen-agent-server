package com.jiuwen.credit.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** DataMapper 单元测试：随机池取数（每次调用独立随机命中一份申请记录）、点分路径、池空时 legacy 键控回退。 */
class DataMapperTest {

    private final DataMapper mapper = new DataMapper(Path.of("resources/data"));

    @Test
    void anyApprovalNoShouldGetValidTopicDataFromRandomPool() {
        // 随机池模式：池内任一记录（RCBM_data*.json 全部 12 份）均含标准主题，
        // 无论审批单号是什么，随机命中都能解析出信用信息
        for (String approvalNo : List.of("AP1776160315517", "AP2026042200001", "NOT_EXIST")) {
            Map<String, Object> data = mapper.getMappedData(approvalNo, List.of("信用信息"));
            assertThat(data).doesNotContainKey("error");
            @SuppressWarnings("unchecked")
            Map<String, Object> credit = (Map<String, Object>) data.get("信用信息");
            assertThat(credit).containsKeys("个人信用信息", "企业信用信息");
        }
    }

    @Test
    void randomPickShouldDistributeAcrossFiles(@TempDir Path tempDir) throws Exception {
        // 两份带可区分标记的主题格式文件构成随机池：连续多次取数应两份均被命中
        Files.writeString(tempDir.resolve("data_1.json"),
                "{\"信用信息\":{\"标记\":\"file-1\"},\"基础信息\":{\"发生类型\":\"new\"}}");
        Files.writeString(tempDir.resolve("data_2.json"),
                "{\"信用信息\":{\"标记\":\"file-2\"},\"基础信息\":{\"发生类型\":\"new\"}}");
        DataMapper pool = new DataMapper(tempDir, "NO_SUCH_PRIMARY.json");

        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 60; i++) {
            Map<String, Object> data = pool.getMappedData("ANY", List.of("信用信息"));
            assertThat(data).doesNotContainKey("error");
            assertThat(data.get("信用信息")).isInstanceOf(Map.class);
            seen.add(String.valueOf(((Map<?, ?>) data.get("信用信息")).get("标记")));
        }
        assertThat(seen).containsExactlyInAnyOrder("file-1", "file-2");
    }

    @Test
    void shouldResolveDottedPathInRandomRecord() {
        Map<String, Object> data = mapper.getMappedData("ANY",
                List.of("信用信息.个人信用信息.个人信用加工变量"));
        assertThat(data).doesNotContainKey("error");
        @SuppressWarnings("unchecked")
        Map<String, Object> vars = (Map<String, Object>) data.get("信用信息.个人信用信息.个人信用加工变量");
        assertThat(vars).containsKeys("贷款近1个月查询次数", "贷款近3个月查询次数");
    }

    @Test
    void shouldEchoRequestedTopicKeys() {
        List<String> topics = List.of("信用信息", "影像资料提取信息");
        Map<String, Object> data = mapper.getMappedData("ANY", topics);
        assertThat(data.keySet()).containsExactlyInAnyOrderElementsOf(topics);
    }

    @Test
    void shouldHintAvailableTopicsWhenTopicMissing() {
        // 旧主题名在 RCBM 数据下解析为 null 时，附加 _available_topics 提示，LLM 可一步自纠
        Map<String, Object> data = mapper.getMappedData("ANY",
                List.of("客户基本情况", "客户征信", "流水", "贷款申请信息"));
        assertThat(data).doesNotContainKey("error");
        assertThat(data.get("客户基本情况")).isNull();
        assertThat(data.get("客户征信")).isNull();
        Object hint = data.get("_available_topics");
        assertThat(hint).isInstanceOf(List.class);
        assertThat((List<?>) hint).extracting(Object::toString)
                .contains("信用信息", "影像资料提取信息", "工商信息", "担保信息");
    }

    @Test
    void shouldReturnErrorWhenNoDataAtAll() {
        DataMapper empty = new DataMapper(Path.of("target/no-such-data-dir"));
        Map<String, Object> data = empty.getMappedData("ANY", List.of("信用信息"));
        assertThat(data).containsKey("error");
    }

    @Test
    void shouldFallbackToLegacyStoreWhenPrimaryMissing(@TempDir Path tempDir) throws Exception {
        // 主数据文件缺失时回退旧键控格式：审批单号精确命中 → default 记录
        Files.writeString(tempDir.resolve("legacy.json"),
                "{\"AP1\":{\"customer\":{\"basic\":{\"name\":\"张三\"}}},"
                        + "\"default\":{\"customer\":{\"basic\":{\"name\":\"默认\"}}}}");
        DataMapper legacy = new DataMapper(tempDir, "NO_SUCH_PRIMARY.json");

        Map<String, Object> hit = legacy.getMappedData("AP1", List.of("客户基本情况"));
        assertThat(hit).doesNotContainKey("error");
        assertThat(hit.get("客户基本情况")).isInstanceOf(Map.class);

        Map<String, Object> fallback = legacy.getMappedData("NOT_EXIST", List.of("客户基本情况"));
        assertThat(fallback).doesNotContainKey("error");
        assertThat(fallback.get("客户基本情况")).isInstanceOf(Map.class);
    }
}
