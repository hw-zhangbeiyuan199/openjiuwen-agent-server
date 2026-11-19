# openjiuwen-agent-server — 信贷智能体服务（Python + Java 双实现）

本仓库基于 [openjiuwen](https://python.langchain.com)（0.1.17）构建信贷领域智能体服务，包含两个独立可部署的子项目，覆盖**贷前调查**与**审查审批**两类信贷业务场景：

| 子项目 | 定位 | 语言/框架 |
|---|---|---|
| [`agent-server-python/`](agent-server-python/README.md) | 功能完整的参考实现（3 个智能体，37 个 skill） | Python 3.11+ · openjiuwen 0.1.17 · FastAPI |
| [`agent-server-java/`](agent-server-java/README.md) | Java 复刻版（聚焦贷前调查，3 种执行模式） | JDK 17+ · agent-core-java 0.1.17 · Spring Boot 3.3.7 |

## 智能体总览

### 1. 贷前调查智能体（两个实现均有）

Workflow fork-join 主从架构：按 `task` 关键词路由到 4 个子 ReActAgent（customer / enterprise / loan / guarantee）并行执行各自 skill，结果经 shared dict 聚合。`task` 不命中的子智能体直接跳过（零 token 消耗）。

- 13 个调查 skill，由 `resources/sub-agents.yml` 配置驱动
- `task` 可选：`客户信息调查 / 企业调查 / 贷款信息调查 / 担保信息调查`，为空则全量
- Python 版经 contextvars 传递 `approvalNo`；Java 版改为 session 携带（规避跨 Pregel 线程不传递，并发请求天然隔离）

### 2. 审查审批智能体（仅 Python 版）

模式2 并发 Skill：`riskIds`（风险评估引擎输出的"审慎"风险点 ID）经 `review-skills.yml` 的 N:1 映射解析为 skill 清单，去重后 `asyncio.gather` 并发执行（每 skill 一个 ReActAgent），聚合生成 APPROVED / NEED_REVIEW / REJECTED 总体结论。

- 24 个审查 skill 分 7 类，50 个 riskId 映射

### 3. 通用 skill 执行智能体

按传入的 `skills` 清单执行：

- **Python 版**：创建一个 ReActAgent 绑定多 skill 执行，37 个 skill 任选
- **Java 版**：3 种执行模式——
  - `/survey/skills/execute`：yml 固定清单拍平（7 skill，线程池并行，每个 skill 一个固定构建的 ReActAgent）
  - `/survey/skills/batch/execute`：请求指定 skill 列表（13 个任选），每请求为每个 skill 新建 ReActAgent，**token 级流式执行**（网关不支持流式时自动回退非流式）
  - 见 Java README 中三接口对比表

## 接口一览

| 方法 | 路径 | Python 版 | Java 版 | 说明 |
|---|---|:---:|:---:|---|
| GET | `/health` | ✅（:8082） | ✅（:8080） | 健康检查 |
| POST | `/api/agents/survey/execute` | ✅ | ✅ | 贷前调查工作流（fork-join） |
| POST | `/api/agents/survey/skills/execute` | — | ✅ | 按 skill 并行执行（固定清单） |
| POST | `/api/agents/survey/skills/batch/execute` | — | ✅ | 指定 skill 列表批量并行（流式） |
| POST | `/api/agents/review/execute` | ✅ | — | 审查审批（按 riskIds） |
| POST | `/api/agents/skill/execute` | ✅ | — | 通用 skill 执行（单 ReActAgent 绑定多 skill） |
| GET | `/docs` | ✅（Swagger） | — | 交互式文档 |

请求契约一致：均以 `{"approvalNo": "AP2026042200001", ...}` 为核心入参。

## 两实现对比

| | agent-server-python | agent-server-java |
|---|---|---|
| 智能体范围 | 贷前调查 + 审查审批 + 通用 skill | 仅贷前调查（审查审批未实现） |
| skill 数量 | 37（13 调查 + 24 审查） | 13（与 Python 调查类一致） |
| Web 框架 | FastAPI 0.141.1 + uvicorn | Spring Boot 3.3.7 |
| 并发模型 | asyncio.gather / Workflow Pregel | 框架 Pregel 超步 / 线程池（50/10 可配） |
| 请求级数据传递 | contextvars（per-task set/reset） | session 携带（sessionId = approvalNo） |
| KV Cache 昇腾亲和 | ✅ 双开关，每请求 uuid 会话 + 自动释放 | ✅ AgentHint 全局开关 + KVCacheRuntime 租约管理 |
| Langfuse 可观测性 | ✅ 可选 | ✅ 默认开启（OTel OTLP 上报） |
| 测试 | 29 个冒烟测试（无需 LLM Key） | `mvn test`（冒烟无需 LLM） |
| 压测 | `scripts/skill_benchmark.py`（滑动窗口并发，P50/P95/P99） | — |

## 快速开始

### Python 版（端口 8082）

```bash
cd agent-server-python
pip install -r requirements.txt
# 编辑 .env 配置 LLM_API_KEY / LLM_BASE_URL / LLM_MODEL_NAME
python -m uvicorn src.main:app --reload --port 8082
```

### Java 版（端口 8080）

```bash
cd agent-server-java
# 需本地 Maven 仓库已安装 com.openjiuwen:agent-core-java:0.1.17
mvn spring-boot:run
```

### 验证（任一版本）

```bash
curl http://localhost:8082/health   # 或 http://localhost:8080/health

curl -X POST http://localhost:8082/api/agents/survey/execute \
  -H "Content-Type: application/json" \
  -d '{"approvalNo":"AP2026042200001","task":"担保信息调查"}'
```

## 共性设计

- **LLM 统一 OpenAI 兼容模式**：切模型只改配置（Python 改 `.env`，Java 改 `application.yml` 或环境变量），不改代码。已验证 GLM-5.2（本地 vLLM）、Qwen（dashscope）、DeepSeek（注意：DeepSeek 系列存在多轮工具调用 bug，不建议用于多轮 ReAct 子智能体）
- **渐进式 skill 披露**：`register_skill` 只加载 metadata，LLM 经 `read_file` 工具按需读取 `SKILL.md` 全文
- **配置驱动**：增删 skill / 子智能体 / riskId 映射均编辑 `resources/*.yml`，skill 本体为 `resources/skills/<name>/skill.md`
- **mock 数据源**：`resources/data/credit_data.json`，替换真实数据源只需实现新取数逻辑（Python 改 `DataMapper`，Java 改 `tools/DataMapper`）
- **昇腾 KV Cache 算力亲和**：请求级 uuid 缓存会话（与 approvalNo 解耦，并发安全），结束自动释放，网关不支持时 fail-open 仅告警
- **工作流超时**：框架默认 60s 上限，两版本均经 `WORKFLOW_EXECUTE_TIMEOUT`（默认 300s）覆盖

## 详细文档

- [AGENT_HINT_GUIDE.md](AGENT_HINT_GUIDE.md) — AgentHint（昇腾 KV Cache 算力亲和）开启、验证与排障操作指导
- [agent-server-python/README.md](agent-server-python/README.md) — 完整接口说明、架构细节、压测指南、配置驱动、开发陷阱（另见其 `AGENTS.md`）
- [agent-server-java/README.md](agent-server-java/README.md) — 三执行接口对比、AgentHint 开关、Langfuse 接入、与 Python 版差异说明
