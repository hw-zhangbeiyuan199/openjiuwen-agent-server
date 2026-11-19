# AgentHint（昇腾 KV Cache 算力亲和）操作指导

适用仓库：`openjiuwen-agent-server`（Java 版 + Python 版双实现）。
本文档面向需要**开启、验证、排障** AgentHint / KV Cache 算力亲和的操作与开发人员。

---

## 1. 背景与原理

AgentHint 是 KV Cache 亲和调度的请求协议：开启后，智能体**每轮推理**在请求体顶层注入

```json
{"agent_hint": {"session_id": "<uuid>", "parent_session_id": "<uuid>"}}
```

网关据此将同一会话的多轮推理路由到同一推理设备，命中其 KV Cache（省去重复 prefill）；会话结束由服务端**主动驱逐**该会话的缓存树，防止缓存膨胀。

**生命周期**：会话创建（每会话唯一 UUID）→ 每轮推理注入 agent_hint（同会话稳定）→ 请求结束 release（驱逐整棵缓存树，幂等）。

**两级开关，框架 `KVCacheModelCallHook` 中求"与"**——任一关闭则请求体完全不出现 `agent_hint`：

| 开关级别 | Python 版（`KV_CACHE_AFFINITY_ENABLED` 统一控制） | Java 版（`agent-hint.enabled` 统一控制） |
|---|---|---|
| client 级 | `extensions={"kv_cache":{"mode":"affinity"}}`（src/core/llm.py） | `provider=AscendAffinity` + 同左（LlmConfigFactory） |
| agent 级 | `ReActAgentConfig.kv_cache_affinity_config`（src/core/agent_builder.py） | `ReActAgentConfig.enableKvCacheAffinity`（AgentBuilderFactory） |

**两版接入范围差异**（重要）：

| | Python 版（:8082） | Java 版（:8080） |
|---|---|---|
| 接入接口 | 仅 `POST /api/agents/skill/execute` | 全部三个执行接口（survey / skills / batch） |
| 未接入接口的行为 | survey/review 请求体不携带 agent_hint | — |
| session_id 语义 | 每请求独立 uuid，与 approvalNo 解耦 | 每会话唯一 UUID；sessionId 本身保持 approvalNo（取数路由不受影响） |

---

## 2. 前置条件

1. LLM 网关为 OpenAI 兼容，且部署**昇腾算力亲和插件**（能解析 `agent_hint` 并支持 KV cache 管理面 begin/endInference / evictKvc）
2. 网关不支持时：**fail-open**——请求照常发送、业务不受影响，仅服务端记录告警（`cache evict failed or skipped` / 框架 warn）
3. Python 版验证走 skill 接口时，避免使用 DeepSeek 系列模型（存在多轮工具调用 bug，见 agent-server-python/README.md）；推荐 GLM / Qwen

---

## 3. Python 版操作（agent-server-python）

### 3.1 开启

编辑 `.env`（修改后**需重启服务**生效；同名的真实环境变量优先于 .env）：

```bash
KV_CACHE_AFFINITY_ENABLED=true
LLM_CLIENT_PROVIDER=OpenAI
LLM_API_KEY=...
LLM_BASE_URL=http://<亲和网关>/v1
LLM_MODEL_NAME=...
```

启动：

```bash
python -m uvicorn src.main:app --port 8082          # Windows 中文乱码加 -X utf8
```

### 3.2 验证（推荐脚本）

```bash
python scripts/verify_agent_hint.py
python scripts/verify_agent_hint.py --skills customer-basic-review --requests 2
python scripts/verify_agent_hint.py --log-file server.log --strict-log
```

脚本自动完成：`/health` 预检 → .env 开关预测 → 同一 approvalNo 连发请求 → 断言下表前三项 → 扫描日志断言第四项。退出码 0=全部通过。

| 参数 | 默认 | 说明 |
|---|---|---|
| `--base-url` | `http://localhost:8082` | 服务地址 |
| `--skills` | `customer-basic-review` | 每请求 skill 清单 |
| `--requests` | `2` | 请求次数（≥2 才做 session_id 唯一性断言） |
| `--approval-no` | `AP2026042200001` | 审批单号（多次共用，验证与 kv session 解耦） |
| `--timeout-seconds` | `3600` | 单请求超时（真实 ReAct 多轮调用，单次分钟级） |
| `--log-file` | 自动探测 `server.log` | 服务端日志留档 |
| `--strict-log` | 关 | 日志断言失败时退出码置 1 |

**验证通过判据**（Python 版四项）：

1. 响应 `output.kv_cache = {"enabled": true, "session_id": "<合法uuid>"}`（关闭时 `enabled=false, session_id=null`）
2. 同一 approvalNo 多次请求，`session_id` **互不相同**（请求级隔离、并发安全）
3. HTTP 200 且业务正常（`skills_bound` 与提交清单等价）
4. 服务端日志 `[SkillAgent KVC]` 成对出现且 `released=True`

### 3.3 日志判读（skill_agent_service.py 产生）

| 日志行 | 含义 |
|---|---|
| `[SkillAgent KVC] cache session created: approval_no=… session_id=… skills=[…]` | 请求级缓存会话已创建（uuid 自指根） |
| `[SkillAgent KVC] cache session released: session_id=… released=True` | 请求结束驱逐成功，链路完整闭环 |
| `[SkillAgent KVC] cache session released: session_id=… released=False` + `cache evict failed or skipped`（warn） | 驱逐失败/跳过（网关不可达/无亲和插件/动作超时），**fail-open，不影响业务** |

日志捕获方式：`python -m uvicorn src.main:app --port 8082 > server.log 2>&1`（或 PowerShell `*> server.log`）。

### 3.4 关闭与对照验证

1. `.env` 改 `KV_CACHE_AFFINITY_ENABLED=false`，重启服务
2. 重跑验证脚本：应得 `enabled=False`、`session_id=null`、日志无任何 KVC 行
3. （可选）网关侧确认请求体不再出现 `agent_hint` 字段

---

## 4. Java 版操作（agent-server-java）

### 4.1 开启

`src/main/resources/application.yml`（或 JVM 参数 `-Dagent-hint.enabled=true`，优先级高于 yml）：

```yaml
agent-hint:
  enabled: true    # 默认 false：请求体不携带 agent_hint
```

启动（Windows 务必带 UTF-8；日志默认打控制台，**验证前建议重定向留档**）：

```bash
# cmd
java -Dfile.encoding=UTF-8 -jar target\jiwen-java-guangfa-0.1.0.jar > logs\run\agent-hint-verify.log 2>&1
# 或
mvn spring-boot:run > logs\run\agent-hint-verify.log 2>&1
```

> 注：Langfuse 遥测凭据不入库，如需遥测请设环境变量 `LANGFUSE_PUBLIC_KEY` / `LANGFUSE_SECRET_KEY` 后启动。

### 4.2 验证（推荐脚本）

```bash
python scripts/verify_agent_hint.py --log-file logs/run/agent-hint-verify.log
python scripts/verify_agent_hint.py --skills guarantee-review
python scripts/verify_agent_hint.py --log-file logs/run/agent-hint-verify.log --strict-log
```

脚本自动完成：`/health` 预检 → application.yml 开关预测 → 调 `POST /api/agents/survey/skills/batch/execute` → 断言业务无回归（200 + status=completed）→ 扫描日志断言释放记录（按 sessionId 精确匹配，默认自动探测 `logs/` 下最新 .log）。退出码 0=全部通过。

| 参数 | 默认 | 说明 |
|---|---|---|
| `--base-url` | `http://localhost:8080` | 服务地址 |
| `--skills` | `guarantee-review` | skill 清单（13 个任选） |
| `--approval-no` | `KVC-VERIFY-<uuid8>` | 即日志中 sessionId，便于精确 grep |
| `--task` | `担保信息调查` | 嵌入 query，不影响路由 |
| `--timeout-seconds` | `3600` | 单请求超时 |
| `--log-file` | 自动探测 | 服务端日志留档文件 |
| `--strict-log` | 关 | 日志断言失败时退出码置 1 |

**验证通过判据**（Java 版三项）：

1. batch 接口 HTTP 200 且各 skill `status=completed`（AgentHint 不影响业务）
2. 日志出现 `KV cache 释放结果: sessionId=<approvalNo>, cacheId=<uuid>, released=true`
3. （人工）网关侧请求体含 `agent_hint`

### 4.3 日志判读（AgentSessions.java 产生，INFO 级）

| 日志行 | 含义 |
|---|---|
| `KV cache 释放结果: sessionId=…, cacheId=…, released=true, 耗时=…ms` | agent_hint 链路 + 网关侧 evict 均生效（本会话发生过推理且缓存已驱逐） |
| `… released=false …` | 本会话无 KV 绑定（未推理）/已释放过（幂等）/evict 失败或超时（框架另记 warn） |
| （完全没有该日志） | AgentHint 关闭（runtime=null，释放空转）——天然对照组信号 |

管理参数（AgentSessions.java 内置，无需配置）：KV cache 管理动作/驱逐/关闭超时各 5s；release 兜底等待 30s；runtime 关闭兜底 10s。三个执行入口（workflow/skills/batch）统一在会话结束释放。

### 4.4 单测兜底（无需网关与 LLM）

```bash
mvn test "-Dtest=AgentSessionsTest"                          # env 注入/runtime 注入/释放幂等/防串扰
mvn test "-Dtest=SkillRegistrationAgentHintDiagnosticTest"   # AgentHint 开启下 skill 注册诊断
```

### 4.5 关闭与对照验证

`application.yml` 改 `agent-hint.enabled: false` 重启 → 重跑脚本：应无任何 `KV cache 释放结果` 日志（脚本对关闭态做负向断言）。

---

## 5. 网关侧最终确认（两版通用，脚本无法代验）

抓包方式任选：`mitmproxy` 反代网关、网关访问日志（若记录请求体）、`tcpdump` + 还原。

**判据**：

1. 请求体**顶层**含 `{"agent_hint":{"session_id":"<uuid>","parent_session_id":"<uuid>"}}`
2. `parent_session_id` 与 `session_id` 相同（自指根缓存会话）
3. **同一请求**的多轮推理（ReAct 每轮一次）session_id 稳定 → 网关亲和调度命中同一设备
4. **不同请求** session_id 不同 → 缓存不串
5. 对照组（开关关闭）：字段完全不出现

---

## 6. 排查手册

| 现象 | 可能原因 | 处置 |
|---|---|---|
| 请求体无 `agent_hint` 字段 | 开关未开启 / 配置修改后未重启 / 两级开关未同时满足 | 检查 .env（Python）或 yml/JVM 参数（Java）；重启服务 |
| Python 响应 `enabled=false` 但 .env 已开 | 服务未重启；真实环境变量覆盖了 .env | 重启；`echo $env:KV_CACHE_AFFINITY_ENABLED` 检查覆盖 |
| Java 无 `KV cache 释放结果` 日志 | AgentHint 实际关闭；或日志未捕获（默认打控制台） | 确认 `agent-hint.enabled`；重定向启动并用 `--log-file` 指定 |
| `released=false` / `cache evict failed or skipped` | 网关不可达 / 无亲和插件 / 动作超时（5s）/ 本会话未发生推理 | fail-open 不影响业务；检查网关连通性与插件部署 |
| 验证脚本预检失败 | 服务未启动 / 端口不符 | Python :8082、Java :8080；`--base-url` 覆盖 |
| 请求整体超时 | skill 执行时长超过脚本/服务端超时 | 调大 `--timeout-seconds`；Java 侧检查 `agent.skill-batch.execute-timeout` |
| Python survey/review 接口无 KVC 行为 | 设计如此：仅 skill 接口接入 | 换用 `POST /api/agents/skill/execute` 验证 |
| DeepSeek 模型多轮工具调用异常 | 模型已知 bug | 换 GLM / Qwen 验证亲和链路 |

---

## 7. 压测与收益观测

开启亲和后，可通过压测对照观察 KV cache 对吞吐/延迟的影响（压测流量为真实 ReAct 多轮 LLM 调用，**先小规模试跑再放量**）。

### Python 版

```bash
python scripts/skill_benchmark.py                          # 默认 100 请求 / 并发 30 / 每请求 1 skill
python scripts/skill_benchmark.py --iterations 20 --concurrency 5 --skills-per-request 2
```

输出 P50/P95/P99 延迟与吞吐；对照服务端 `[SkillAgent KVC]` 日志观察每请求缓存会话的创建/释放；亲和命中率以网关侧指标/抓包为准。开关对照组（`KV_CACHE_AFFINITY_ENABLED=false`）各跑一轮，比较延迟分布。

### Java 版

```bash
mvn compile exec:java -Dexec.mainClass=com.jiuwen.credit.load.SkillBatchLoadRunner
# 可选系统属性：load.base-url / load.iterations(默认100) / load.concurrency(默认30) /
#              load.task-min-chars / load.task-max-chars / load.skills-dir / load.timeout-seconds
```

注意服务端 `agent.skill-batch.pool-size`（当前 50）需覆盖 `并发数 × 每请求 skill 数`；日志侧以 `KV cache 释放结果` 的 released/耗时观察驱逐开销。

---

## 8. 参考索引

| 资源 | 位置 |
|---|---|
| Python 验证脚本 | `agent-server-python/scripts/verify_agent_hint.py` |
| Java 验证脚本 | `agent-server-java/scripts/verify_agent_hint.py` |
| Python 压测脚本 | `agent-server-python/scripts/skill_benchmark.py` |
| Java 压测入口 | `agent-server-java/src/main/java/com/jiuwen/credit/load/SkillBatchLoadRunner.java` |
| Python 亲和实现 | `src/core/kv_cache.py`、`src/core/llm.py`、`src/core/agent_builder.py`、`src/services/skill_agent_service.py` |
| Java 亲和实现 | `core/AgentSessions.java`、`core/LlmConfigFactory.java`、`core/AgentBuilderFactory.java`、`config/AgentHintProperties.java` |
| 子项目详细文档 | `agent-server-python/README.md`、`agent-server-java/README.md` |
