package com.jiuwen.credit.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Stream;

/**
 * 按数据主题从本地 mock 信贷数据中取数，支持点分路径与中文主题别名（对齐 Python 版 DataMapper）。
 *
 * <p><b>随机池模式</b>：data 目录下所有顶层含标准主题名的 .json 文件构成随机池
 * （每份文件即一条完整申请记录：主题 → 数据子树）。每次取数调用从池中
 * <strong>独立随机</strong>命中一份——同一审批单号的多次取数可能来自不同申请人的
 * 数据（压测用途，接受跨申请人混合）；审批单号不参与选记录。池在首次访问时一次性
 * 加载缓存（不可变），运行中新增数据文件需重启生效。</p>
 *
 * <p>池为空时回退目录扫描的键控格式（审批单号精确命中 → default 记录），保持旧行为
 * 兼容；仍无可用记录时返回 {@code {"error": "..."}}。</p>
 *
 * <p>任一请求主题在记录中未命中（解析为 null）时，附加 {@code _available_topics}
 * 键返回记录的全部可用主题名——LLM 可据此一步自纠，避免盲目重试。</p>
 *
 * <p>替换真实信贷接口时只需改写本类的取数逻辑。</p>
 */
@Slf4j
public class DataMapper {

    /** 主数据文件默认名（兼容保留：随机池模式下仅作为 data 目录的默认约定，不再锁定单一文件） */
    public static final String DEFAULT_PRIMARY_FILE = "RCBM_data.json";

    /** 中文主题别名 → 点分数据路径（与 Python 版 _TOPIC_ALIAS 完全一致） */
    private static final Map<String, String> TOPIC_ALIAS = Map.ofEntries(
            Map.entry("客户信息", "customer"),
            Map.entry("客户基本情况", "customer.basic"),
            Map.entry("客户基本信息", "customer.basic"),
            Map.entry("个人资产负债", "customer.asset"),
            Map.entry("客户征信", "customer.credit"),
            Map.entry("征信", "customer.credit"),
            Map.entry("流水", "customer.flow"),
            Map.entry("交易流水", "customer.flow"),
            Map.entry("涉诉", "customer.litigation"),
            Map.entry("客户涉诉", "customer.litigation"),
            Map.entry("客户身份", "customer.identity"),
            Map.entry("准入", "customer.admission"),
            Map.entry("企业信息", "enterprise"),
            Map.entry("工商", "enterprise.biz"),
            Map.entry("工商信息", "enterprise.biz"),
            Map.entry("地址", "enterprise.address"),
            Map.entry("企业信用", "enterprise.credit"),
            Map.entry("贷款信息", "loan"),
            Map.entry("贷款用途", "loan.purpose"),
            Map.entry("用途材料", "loan.purpose"),
            Map.entry("抵押物", "loan.collateral"),
            Map.entry("担保信息", "guarantee"),
            Map.entry("担保", "guarantee.guarantor"),
            Map.entry("担保人", "guarantee.guarantor"));

    /** 标准主题名：用于识别主题格式数据文件（顶层 Map 含任一即入随机池），排除键控/API 包装等异构格式 */
    private static final Set<String> KNOWN_TOPICS = Set.of(
            "基础信息", "贷款业务信息", "贷款当事人信息", "经营企业信息", "担保信息",
            "工商信息", "司法信息", "信用信息", "行内信息", "行外信息",
            "风险引擎信息", "影像资料提取信息");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path dataDir;

    /** 兼容保留：随机池模式下不再锁定单一主文件（取数在 data 目录内随机命中） */
    @SuppressWarnings("unused")
    private final String primaryFile;

    /** legacy 键控存储缓存（审批单号/default → 记录），仅在随机池为空时兜底使用 */
    private volatile Map<String, Map<String, Object>> cache;

    /** 随机池缓存：每份即一条完整申请记录（主题 → 数据子树），不可变 */
    private volatile List<Map<String, Object>> randomPool;

    public DataMapper(Path dataDir) {
        this(dataDir, DEFAULT_PRIMARY_FILE);
    }

    public DataMapper(Path dataDir, String primaryFile) {
        this.dataDir = dataDir;
        this.primaryFile = primaryFile;
    }

    /**
     * 加载随机池：data 目录下 *.json 中顶层 Map 含任一标准主题名的文件，
     * 各为一条完整申请记录。解析失败或结构不符（键控/API 包装格式）的文件跳过
     * （后者记 debug 级容忍）。首次访问一次性加载为不可变 List，新增文件需重启生效。
     */
    private List<Map<String, Object>> loadRandomPool() {
        List<Map<String, Object>> result = this.randomPool;
        if (result != null) {
            return result;
        }
        synchronized (this) {
            if (this.randomPool != null) {
                return this.randomPool;
            }
            List<Map<String, Object>> loaded = new ArrayList<>();
            if (Files.isDirectory(dataDir)) {
                try (Stream<Path> files = Files.list(dataDir)) {
                    files.filter(p -> p.toString().toLowerCase().endsWith(".json"))
                            .sorted()
                            .forEach(p -> readTopicRecord(p, loaded));
                } catch (IOException e) {
                    throw new UncheckedIOException("读取数据目录失败: " + dataDir, e);
                }
            }
            if (loaded.isEmpty()) {
                log.warn("随机数据池为空（目录={}，池空时回退键控匹配）", dataDir);
            } else {
                log.info("随机数据池加载完成: {} 份申请记录（目录={}）", loaded.size(), dataDir);
            }
            this.randomPool = List.copyOf(loaded);
            return this.randomPool;
        }
    }

    /** 解析单个文件：顶层 Map 含任一标准主题名则入池；结构不符静默跳过，解析失败仅告警。 */
    private void readTopicRecord(Path file, List<Map<String, Object>> sink) {
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            Object parsed = MAPPER.readValue(content, Object.class);
            if (parsed instanceof Map<?, ?> topMap
                    && topMap.keySet().stream()
                            .anyMatch(k -> k instanceof String s && KNOWN_TOPICS.contains(s))) {
                @SuppressWarnings("unchecked")
                Map<String, Object> record = (Map<String, Object>) topMap;
                sink.add(record);
            }
        } catch (Exception e) {
            log.warn("跳过无法解析的数据文件: {}", file, e);
        }
    }

    /** 随机池中独立随机命中一份（每次调用独立随机，跨线程安全）；池空返回 null。 */
    private Map<String, Object> pickRandomRecord() {
        List<Map<String, Object>> pool = loadRandomPool();
        if (pool.isEmpty()) {
            return null;
        }
        return pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
    }

    private Map<String, Map<String, Object>> loadAll() {
        Map<String, Map<String, Object>> result = this.cache;
        if (result != null) {
            return result;
        }
        synchronized (this) {
            if (this.cache != null) {
                return this.cache;
            }
            Map<String, Map<String, Object>> loaded = new HashMap<>();
            if (Files.isDirectory(dataDir)) {
                try (Stream<Path> files = Files.list(dataDir)) {
                    files.filter(p -> p.toString().toLowerCase().endsWith(".json")).forEach(p -> {
                        try {
                            String content = Files.readString(p, StandardCharsets.UTF_8);
                            Object parsed = MAPPER.readValue(content, Object.class);
                            if (parsed instanceof Map<?, ?> topMap) {
                                for (Map.Entry<?, ?> entry : topMap.entrySet()) {
                                    if (entry.getKey() instanceof String key
                                            && entry.getValue() instanceof Map<?, ?> value) {
                                        @SuppressWarnings("unchecked")
                                        Map<String, Object> record = (Map<String, Object>) value;
                                        loaded.put(key, record);
                                    }
                                }
                            }
                        } catch (Exception e) {
                            log.warn("跳过无法解析的数据文件: {}", p, e);
                        }
                    });
                } catch (IOException e) {
                    throw new UncheckedIOException("读取数据目录失败: " + dataDir, e);
                }
            }
            this.cache = loaded;
            return loaded;
        }
    }

    /**
     * 按审批单号与数据主题列表取数（随机池模式）。
     *
     * <p>每次调用从随机池独立随机命中一份申请记录（审批单号不参与选记录）；池空时
     * 回退键控匹配（审批单号精确命中 → default 记录）；仍无记录返回
     * {@code {"error": "..."}}。请求主题经中文别名映射与点分路径解析后回显
     * （未命中为 null），任一未命中附加 {@code _available_topics}。</p>
     *
     * @param approvalNo       审批单号（仅 legacy 键控回退时参与选记录）
     * @param dataRequirements 数据主题列表（中文别名或点分路径）
     * @return 主题 → 数据子树 的映射；无可用记录时返回 {"error": "..."}
     */
    public Map<String, Object> getMappedData(String approvalNo, List<String> dataRequirements) {
        Map<String, Object> record = pickRandomRecord();
        if (record == null) {
            record = pickRecord(loadAll(), approvalNo);
        }
        if (record == null) {
            return Map.of("error", "未找到可用数据文件（目录=" + dataDir + "）");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        boolean anyMissed = false;
        List<String> requirements = dataRequirements == null ? List.of() : dataRequirements;
        for (String topic : requirements) {
            String path = TOPIC_ALIAS.getOrDefault(topic, topic);
            Object value = resolvePath(record, path);
            result.put(topic, value);
            if (value == null) {
                anyMissed = true;
            }
        }
        if (anyMissed) {
            result.put("_available_topics", new ArrayList<>(record.keySet()));
        }
        return result;
    }

    private static Map<String, Object> pickRecord(Map<String, Map<String, Object>> store, String approvalNo) {
        if (approvalNo != null && !approvalNo.isBlank()) {
            Map<String, Object> record = store.get(approvalNo);
            if (record != null) {
                return record;
            }
        }
        return store.get("default");
    }

    private static Object resolvePath(Map<String, Object> record, String path) {
        Object current = record;
        for (String seg : String.valueOf(path).split("\\.")) {
            if (current instanceof Map<?, ?> map) {
                current = map.get(seg);
            } else {
                return null;
            }
        }
        return current;
    }
}
