package com.jiuwen.credit.load;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.LongSummaryStatistics;
import java.util.UUID;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * {@code /api/agents/survey/skills/batch/execute} 接口压测脚本（独立 main，不随测试套件执行）。
 *
 * <p>使用方式：先启动服务，再运行本类 main：
 * <pre>
 * # IDE：直接 Run 'SkillBatchLoadRunner'
 * # CLI：mvn compile exec:java -Dexec.mainClass=com.jiuwen.credit.load.SkillBatchLoadRunner
 * </pre>
 * 可选系统属性：{@code load.base-url}（默认 http://localhost:8080）、
 * {@code load.iterations}（总请求数，默认 20）、{@code load.concurrency}（并发窗口，默认 5）、
 * {@code load.task-min-chars}/{@code load.task-max-chars}（task 随机数字串长度区间，
 * 默认 500-1000，max 低于 min 时钳制为 min）、
 * {@code load.skills-dir}（默认 resources/skills）、
 * {@code load.timeout-seconds}（单次请求超时，默认 3600——应大于服务端
 * {@code agent.skill-batch.execute-timeout} + 服务层缓冲，否则客户端先于服务端放弃，
 * 看不到服务端超时错误详情）。</p>
 *
 * <p>显式滑动窗口执行：初始提交 {@code min(并发数, 总请求数)} 个在途请求，主线程每取到
 * 一个完成结果立即补位提交下一个未提交请求——全部提交完成之前，在途并发恒为
 * {@code load.concurrency}（仅尾部自然收敛）；完成即按完成顺序输出（含 [序号/总数] 标识）；
 * 每轮 approvalNo 唯一；当前固定每请求压测 1 个 skill（硬编码，skills 顺序循环取用）；
 * 末尾汇总成功失败、总耗时、吞吐量与平均/最小/最大耗时。注意服务端
 * {@code agent.skill-batch.pool-size}（当前 50）需覆盖并发数 × 每请求 skill 数
 * （当前 5×1；超出池容量时多出任务进入服务端队列排队，排队过长可能顶到服务端
 * execute-timeout，可降低 load.concurrency 或调大池）。</p>
 */
public final class SkillBatchLoadRunner {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        String baseUrl = System.getProperty("load.base-url", "http://localhost:8080");
        int iterations = Math.max(1, Integer.getInteger("load.iterations", 100));
        int concurrency = Math.max(1, Integer.getInteger("load.concurrency", 30));
        // 固定每请求压测 1 个 skill（如需恢复可配：Math.max(1, Integer.getInteger("load.skills-per-request", 1))）
        int skillsPerRequest = 1;
        // task 随机数字串长度区间（max 配置低于 min 时自动钳制为 min）
        int taskMinChars = Math.max(1, Integer.getInteger("load.task-min-chars", 500));
        int taskMaxChars = Math.max(taskMinChars, Integer.getInteger("load.task-max-chars", 1000));
        Path skillsDir = Path.of(System.getProperty("load.skills-dir", "resources/skills"));

        if (!serverReachable(baseUrl)) {
            System.err.println("服务不可达: " + baseUrl + "，请先启动服务后再执行压测");
            System.exit(1);
            return;
        }
        List<String> skills = listSkillNames(skillsDir);
        if (skills.size() < 2) {
            System.err.println("可用 skill 不足 2 个（skills 目录=" + skillsDir.toAbsolutePath() + "）: " + skills);
            System.exit(1);
            return;
        }
        int skillsCount = Math.min(skillsPerRequest, skills.size());
        if (skillsCount < skillsPerRequest) {
            System.out.println("提示: 每请求 skill 数 " + skillsPerRequest + " 超出可用数，封顶为 " + skillsCount);
        }
        System.out.println("压测目标: " + baseUrl + "/api/agents/survey/skills/batch/execute");
        System.out.println("可用 skill (" + skills.size() + "): " + skills);
        System.out.println("总请求: " + iterations + "，并发数: " + concurrency
                + "，每请求 skill 数: " + skillsCount
                + "，task 随机长度: " + taskMinChars + "-" + taskMaxChars + " 字符"
                + "，单次请求超时: " + requestTimeout().toSeconds() + "s");
        System.out.println();

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        ExecutorService pool = Executors.newFixedThreadPool(concurrency, loadThreadFactory());
        try {
            // 显式滑动窗口：初始填满 min(并发数, 总请求数) 个在途请求，主线程每取到一个
            // 完成结果立即补位提交下一个未提交请求——全部提交完成前在途并发恒为
            // concurrency（仅尾部自然收敛）
            ExecutorCompletionService<CallResult> completion = new ExecutorCompletionService<>(pool);
            List<Long> elapsedList = new ArrayList<>();
            int failures = 0;
            int submitted = 0;
            int completed = 0;
            for (int i = 0; i < Math.min(concurrency, iterations); i++) {
                submitTask(completion, submitted++, client, baseUrl, skills, skillsCount,
                        taskMinChars, taskMaxChars);
            }
            long totalStart = System.currentTimeMillis();
            while (completed < iterations) {
                CallResult result = completion.take().get();
                completed++;
                if (submitted < iterations) {
                    submitTask(completion, submitted++, client, baseUrl, skills, skillsCount,
                            taskMinChars, taskMaxChars);
                }
                elapsedList.add(result.elapsedMillis());
                if (!result.success()) {
                    failures++;
                }
                System.out.printf("[%d/%d] approvalNo=%s skills=%s HTTP=%d status=%s \t耗时(ms)=%d\t\t%s%n",
                        result.seq(), iterations, result.approvalNo(), result.skills(),
                        result.httpStatus(), result.skillStatuses(), result.elapsedMillis(),
                        result.success() ? "" : "  <- 失败: " + result.error());
            }
            long totalElapsed = System.currentTimeMillis() - totalStart;

            System.out.println();
            System.out.println("===== 压测汇总 =====");
            System.out.println("成功: " + (iterations - failures) + " / 失败: " + failures);
            LongSummaryStatistics stats = elapsedList.stream().mapToLong(Long::longValue).summaryStatistics();
            System.out.printf("总耗时: %dms  吞吐量: %.2f 请求/秒  平均: %.0fms  最小: %dms  最大: %dms%n",
                    totalElapsed, iterations / (totalElapsed / 1000.0),
                    stats.getAverage(), stats.getMin(), stats.getMax());
        } finally {
            pool.shutdown();
        }
    }

    /** 滑动窗口补位提交：生成唯一 approvalNo + 随机 task + 循环选技 + 提交一次 HTTP 压测请求。 */
    private static void submitTask(ExecutorCompletionService<CallResult> completion, int index,
                                   HttpClient client, String baseUrl, List<String> skills, int skillsCount,
                                   int taskMinChars, int taskMaxChars) {
        int seq = index + 1;
        String approvalNo = String.format("LOAD-%03d-%s", seq,
                UUID.randomUUID().toString().substring(0, 8));
        List<String> selected = selectSkills(skills, index, skillsCount);
        String task = randomTask(taskMinChars, taskMaxChars);
        completion.submit(() -> invokeOnce(seq, client, baseUrl, approvalNo, selected, task));
    }

    /** 生成随机数字串 task：长度在 [minChars, maxChars] 均匀取值（含边界）。 */
    private static String randomTask(int minChars, int maxChars) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        int length = random.nextInt(minChars, maxChars + 1);
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append((char) ('0' + random.nextInt(10)));
        }
        return sb.toString();
    }

    private record CallResult(int seq, String approvalNo, List<String> skills, boolean success,
                              int httpStatus, String skillStatuses, long elapsedMillis, String error) {
    }

    private static CallResult invokeOnce(int seq, HttpClient client, String baseUrl,
                                         String approvalNo, List<String> skills, String task) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("approvalNo", approvalNo);
        body.put("task", "全量分析");
        ArrayNode skillsNode = body.putArray("skills");
        skills.forEach(skillsNode::add);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/agents/survey/skills/batch/execute"))
                .timeout(requestTimeout())
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        long start = System.currentTimeMillis();
        try {
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            long elapsed = System.currentTimeMillis() - start;
            int httpStatus = response.statusCode();
            String skillStatuses = "-";
            String error = null;
            boolean success = httpStatus == 200;
            if (success) {
                try {
                    JsonNode root = MAPPER.readTree(response.body());
                    JsonNode skillsNodeOut = root.path("output").path("skills");
                    List<String> statuses = new ArrayList<>();
                    if (skillsNodeOut.isArray()) {
                        for (JsonNode item : skillsNodeOut) {
                            statuses.add(item.path("status").asText("-"));
                        }
                    }
                    skillStatuses = statuses.toString();
                    if (!approvalNo.equals(root.path("approvalNo").asText())) {
                        success = false;
                        error = "响应 approvalNo 不一致: " + root.path("approvalNo").asText();
                    } else if (statuses.size() != skills.size()) {
                        success = false;
                        error = "响应 skills 条目数=" + statuses.size() + "，期望=" + skills.size();
                    }
                } catch (Exception e) {
                    success = false;
                    error = "响应解析失败: " + e.getMessage();
                }
            } else {
                error = "HTTP " + httpStatus + ": " + abbreviate(response.body());
            }
            return new CallResult(seq, approvalNo, skills, success, httpStatus, skillStatuses, elapsed, error);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CallResult(seq, approvalNo, skills, false, -1, "-",
                    System.currentTimeMillis() - start, "执行被中断");
        } catch (Exception e) {
            return new CallResult(seq, approvalNo, skills, false, -1, "-",
                    System.currentTimeMillis() - start,
                    e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 顺序循环取用：第 i 个请求从 (i*n) 起，连续取 n 个（循环复用）。 */
    private static List<String> selectSkills(List<String> skills, int i, int count) {
        List<String> selected = new ArrayList<>(count);
        for (int j = 0; j < count; j++) {
            selected.add(skills.get((i * count + j) % skills.size()));
        }
        return List.copyOf(selected);
    }

    /** 单次请求超时：-Dload.timeout-seconds 可配，默认 3600s。 */
    private static Duration requestTimeout() {
        return Duration.ofSeconds(Math.max(1, Integer.getInteger("load.timeout-seconds", 3600)));
    }

    private static ThreadFactory loadThreadFactory() {
        AtomicInteger seq = new AtomicInteger();
        return r -> {
            Thread thread = new Thread(r, "load-" + seq.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 200 ? text : text.substring(0, 200) + "...";
    }

    private static boolean serverReachable(String baseUrl) {
        try {
            URI uri = URI.create(baseUrl);
            int port = uri.getPort() > 0 ? uri.getPort()
                    : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(uri.getHost(), port), 2000);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static List<String> listSkillNames(Path skillsDir) {
        List<String> names = new ArrayList<>();
        if (Files.isDirectory(skillsDir)) {
            try (Stream<Path> dirs = Files.list(skillsDir)) {
                dirs.filter(Files::isDirectory)
                        .filter(SkillBatchLoadRunner::hasSkillMd)
                        .map(p -> p.getFileName().toString())
                        .sorted()
                        .forEach(names::add);
            } catch (Exception e) {
                System.err.println("扫描 skills 目录失败: " + skillsDir.toAbsolutePath() + " - " + e.getMessage());
            }
        }
        return names;
    }

    private static boolean hasSkillMd(Path dir) {
        return Files.isRegularFile(dir.resolve("SKILL.md"))
                || Files.isRegularFile(dir.resolve("Skill.md"))
                || Files.isRegularFile(dir.resolve("skill.md"));
    }

    private SkillBatchLoadRunner() {
    }
}
