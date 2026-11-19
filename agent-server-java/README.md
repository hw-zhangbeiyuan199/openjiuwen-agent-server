# jiuwen-java-guangfa — 贷前调查分析智能体（Java 版）

基于 [openjiuwen agent-core-java](../openjiuwen/agent-core-java-develop)（0.1.17）复刻 Python 版
`agent-server-jiuwen` 的**贷前调查智能体**：Workflow fork-join 主从架构，4 个子 ReActAgent
并行执行各自 skill，关键词路由 + shared 聚合，支持 AgentHint（KV Cache 亲和）开关。

## 架构

```
POST /api/agents/survey/execute {approvalNo, task?}
        │
        ▼
Start → DataPrefetch(校验/透传) → fork ─┬─ customer  子智能体 (2 skill) ─┐
                                      ├─ enterprise 子智能体 (2 skill) ─┤→ Aggregator(wait_for_all) → End
                                      ├─ loan      子智能体 (2 skill) ─┤        │
                                      └─ guarantee 子智能体 (1 skill) ─┘        ▼
                                    （task 关键词不命中 → skipped，零 token）  shared dict 聚合
```

- 每个子智能体 = `ReActAgent`（渐进式 skill 披露 + `get_data_by_topics` 取数 + `read_file` 读 SKILL.md）
- Agent 为应用级单例，Workflow 每请求新建（shared map 请求级隔离，并发安全）
- `get_data_by_topics` 经 session（sessionId = approvalNo）取审批单号，替代 Python 版 contextvars

## 目录结构

```
├── pom.xml                          Spring Boot 3.3.7 + agent-core-java 0.1.17
├── resources/                       ★ 文件系统资源（read_file 可读，勿打进 jar）
│   ├── sub-agents.yml               4 子智能体定义（keywords/skills/system-prompt）
│   ├── skills/<13 个>/SKILL.md      贷前调查 skill（与 Python 版一致）
│   └── data/RCBM_data.json          主数据文件（app.data-file；无论审批单号一律取此数据）
│       └── data/credit_data.json    legacy 键控 mock 数据（主文件缺失时回退：AP2026042200001 / default）
└── src/main/java/com/jiuwen/credit/
    ├── config/                      配置属性 + RunnerLifecycle(SmartLifecycle)
    ├── core/                        LlmConfigFactory / AgentBuilderFactory / SubAgentConfigLoader / JsonExtractor / AgentResults
    ├── observability/               LangfuseTelemetry / LangfuseLabelRail
    ├── workflow/                    DataPrefetch / SubAgent / Aggregator / SurveyWorkflowBuilder
    ├── tools/                       DataMapper / CreditDataTool(get_data_by_topics)
    ├── service/                     SurveyService / SkillExecutorService（skill 并行）
    ├── web/                         HealthController / SurveyController / SkillExecuteController / 全局异常
    └── dto/                         SurveyRequest|Response / SkillExecuteRequest|Response
```

## 环境要求

- JDK 17+、Maven 3.9+
- 本地 Maven 仓库已安装 `com.openjiuwen:agent-core-java:0.1.17`
  （未安装时到 `agent-core-java-develop` 目录执行 `mvn install -DskipTests`）
- 可访问 OpenAI 兼容 LLM 网关（默认 `http://172.30.16.35:7000/v1`，Deepseek-v4-flash）

## 启动与验证

```bash
mvn test                          # 全部测试（无需 LLM 调用的冒烟全在内）
mvn spring-boot:run               # 或 java -Dfile.encoding=UTF-8 -jar target/jiuwen-java-guangfa-0.1.0.jar

curl http://localhost:8080/health

# 接口一：贷前调查工作流（fork-join，按 task 关键词路由子智能体）
curl -X POST http://localhost:8080/api/agents/survey/execute \
     -H "Content-Type: application/json; charset=utf-8" \
     -d '{"approvalNo":"AP2026042200001","task":"担保信息调查"}'

# 接口二：按 skill 并行执行（每个 skill 绑定一个 ReActAgent，线程池并行全部启动）
curl -X POST http://localhost:8080/api/agents/survey/skills/execute \
     -H "Content-Type: application/json; charset=utf-8" \
     -d '{"approvalNo":"AP2026042200001","task":"全量调查"}'

# 接口三：指定 skill 列表批量并行执行（每请求为每个 skill 新建 ReActAgent，通用 system 模板）
curl -X POST http://localhost:8080/api/agents/survey/skills/batch/execute \
     -H "Content-Type: application/json; charset=utf-8" \
     -d '{"approvalNo":"AP2026042200001","task":"客户信息与担保信息调查","skills":["customer-basic-review","guarantee-review"]}'
```

task 可选值：`客户信息调查 / 企业调查 / 贷款信息调查 / 担保信息调查`；为空则全量调查。

**三个执行接口的区别**：

| | 接口一 `/survey/execute` | 接口二 `/survey/skills/execute` | 接口三 `/survey/skills/batch/execute` |
|---|---|---|---|
| skill 范围 | sub-agents.yml 各子智能体启用清单（4 个子智能体） | 同一清单拍平（当前 7 个 skill） | **请求指定 skill 列表**（13 个任选） |
| 执行粒度 | 子智能体（各含多 skill） | 每个 skill 一个 ReActAgent（固定构建） | **每请求为每个 skill 新建 ReActAgent** |
| system 提示词 | sub-agents.yml 各子智能体独立 prompt | 专用模板（含领域名+skill 名） | **通用模板（所有 skill 完全相同）** |
| 并发方式 | Workflow fork-join（Pregel 超步） | 线程池并行（默认 50） | **线程池并行（默认 10，`agent.skill-batch.pool-size`）** |
| 过滤 | task 关键词路由 | 不过滤（yml 固定清单） | **无效 skill 跳过**（status=not_found，附可用清单） |
| LLM 调用 | invoke（同步） | invoke（同步） | **stream（token 级流式执行，服务端消费增量 chunk、取末尾结果聚合，JSON 响应契约不变；网关不支持流式时框架自动回退非流式；流式异常（如网关瞬时流连接取消）自动降级非流式 invoke 重试一次）** |
| 耗时（实测） | 分钟级（串行多轮） | ~31s（7 skill 并行） | ~40s（2 skill 并行） |


## 配置（application.yml）

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `llm.api-base` / `llm.model-name` / `llm.api-key` | 内网 Deepseek-v4-flash | OpenAI 兼容网关，可用环境变量 `LLM_API_BASE/LLM_MODEL_NAME/LLM_API_KEY` 覆盖 |
| `llm.max-tokens` | 16384 | skill 输出详细维度 JSON，过小会被截断（finish_reason=length）导致输出降级为原始文本 |
| `agent.max-iterations` | 25 | ReActAgent 最大迭代轮数 |
| `agent.workflow-execute-timeout` | 300 | 工作流整体执行超时（秒），超时返回 504 |
| `agent.skill-executor.pool-size` | **50** | **skill 并行执行线程池大小**（接口二） |
| `agent.skill-executor.execute-timeout` | 300 | skill 并行整体超时（秒），超时返回 504 |
| `agent.skill-batch.pool-size` | **10** | **指定 skill 列表批量执行并发线程数**（接口三） |
| `agent.skill-batch.execute-timeout` | 300 | 批量执行整体超时（秒），超时返回 504 |
| `agent-hint.enabled` | **false** | **AgentHint 全局开关**（见下，作用于全部智能体/接口） |
| `langfuse.enabled` | **true** | **Langfuse 可观测性开关**（见下），环境变量 `LANGFUSE_*` 可覆盖 |
| `app.resources-dir` | `./resources` | skill/数据/yml 所在目录（须与 jar 同级部署） |

> ⚠️ **工作流超时机制**：框架 Config 对工作流执行有 **60s 内置上限**（`_execute_timeout`）。
> 本服务已把 `agent.workflow-execute-timeout`（默认 300s）通过 WorkflowSession envs 注入
> `_execute_timeout` 覆盖之（等价于 Python 版 `os.environ.setdefault("WORKFLOW_EXECUTE_TIMEOUT", ...)`，
> 亦可用同名环境变量设置）。若全量调查时间更长，调大该配置即可。

## AgentHint 开关（全局）

对齐 qa-agent-demo 的双级开关机制，`agent-hint.enabled` **一个全局配置**同时控制两级，
作用于**全部智能体与两类执行接口**（工作流子智能体 + skill 并行 agent，均经
AgentBuilderFactory 统一构建）：

| 状态 | agent 级 `enableKvCacheAffinity` | client 级 provider / extensions | 请求体 |
|---|---|---|---|
| `false`（默认） | false | OpenAI / 无 | **不出现 `agent_hint` 字段** |
| `true` | true | AscendAffinity / `extensions.kv_cache.mode=affinity` | 每轮推理顶层注入 `{"agent_hint":{"session_id":...,"parent_session_id":...}}` |

两级开关在框架 `KVCacheModelCallHook` 中求“与”；`agent_hint` 的 `session_id`/`parent_session_id`
经 `AgentSessions` 统一创建会话时注入**每次智能体会话唯一的 UUID**（同一次会话内多轮推理
稳定，跨会话/跨执行不同，网关据此做 KV Cache 设备亲和调度；`parent_session_id` 与
`session_id` 相同）。会话的 `sessionId` 本身保持审批单号（`get_data_by_topics` 取数路由与
Langfuse 分组不受影响）；若会话未携带有效 session_id，框架将不注入 `agent_hint` 字段
（静默降级为普通请求）。

**KVCacheRuntime 完整接入**（对齐官方示例 `samples/28_credit_review_agent_hint`）：开启时
`AgentSessions.create` 为会话附带 `KVCacheRuntime`（`KVCacheConfig(5s,5s,5s)`，绑定
`agent.getLlm()`）——每轮模型调用的 KV cache 租约（begin/endInference 管理面）真正生效；
会话结束经 `KvSession.close()` 发送释放命令（`releaseKvc` → `Model.evictKvc`，幂等、失败
仅记日志）并关闭 runtime 执行器。三个执行入口（workflow / skills / batch）统一在会话结束
释放。关闭时 runtime 为 null，租约与释放均空转。

## Langfuse 可观测性

OpenTelemetry 原生接入（参考示例 `openjiuwen-fin-sample/samples/22_java_langfuse`），零额外依赖
（OTel 由 agent-core-java 传递引入），链路：

```
ReActAgent → OtelRail → OtelAgentHandler/OtelWorkflowHandler
          → BatchSpanProcessor → OTLP/HTTP → Langfuse /api/public/otel/v1/traces
```

- **span 结构**：每个子智能体一次调用产生 agent 根 span（`chain.<agent_id>`）+ 每轮 LLM 的
  generation span（`llm.<model>`，含 `gen_ai.usage.prompt/completion/total_tokens` token 数）
  + 每次工具调用的 tool span（`tool.get_data_by_topics` 等）；工作流层面另有每个组件
  （prefetch / 4 子智能体 / aggregator / end）的组件 span（OtelWorkflowHandler）
- **Langfuse 展示字段**：`langfuse.session.id` = 审批单号（每请求独立 session 聚合）、
  `langfuse.trace.name` = 贷前调查、`langfuse.observation.input/output`、模型参数等，
  由 `LangfuseLabelRail` 在 span 上动态写入（sessionId 从回调上下文取，支持并发请求）
- **配置**：`langfuse.enabled / base-url / public-key / secret-key / trace-name`，
  环境变量 `LANGFUSE_ENABLED / LANGFUSE_BASE_URL / LANGFUSE_PUBLIC_KEY / LANGFUSE_SECRET_KEY` 覆盖；
  上报失败（401/网络/503）仅记录警告，**不影响业务主流程**；应用停止时自动 forceFlush
- **验证**：应用日志出现 `Langfuse 遥测已启用` 和每子智能体 `OTEL_TRACE_ID=...`（与 Langfuse UI 对账）；
  也可用 REST API 查询：`GET {base-url}/api/public/traces?sessionId=<审批单号>`（Basic 认证）
- **测试隔离**：`@ActiveProfiles("test")` + `src/test/resources/application-test.yml`
  中 `langfuse.enabled: false`，测试流量不上报真实 Langfuse

## 部署注意

1. `resources/` 目录须与 jar 同级（或用 `app.resources-dir` 指定绝对路径）——SKILL.md 需文件系统可读
2. Windows 下启动请带 `-Dfile.encoding=UTF-8`（README 中命令已带）
3. 替换真实信贷数据源：仅改 `tools/DataMapper`（28 个中文主题别名 → 点分路径）

## 与 Python 版的差异说明

- contextvars → session 携带 approvalNo（规避跨 Pregel 线程不传递；并发请求天然隔离）
- `asyncio.gather` 并发 → 框架 Pregel 超步并行（Vertex 独立线程池），汇聚用 `wait_for_all=true` barrier
- 观察对象仅限贷前调查智能体（按需求范围），审查审批智能体未实现
