# 贷前调查与审查审批智能体服务

基于 [openjiuwen](https://python.langchain.com) 0.1.17 + FastAPI 的信贷智能体服务，包含三个独立智能体：

- **贷前调查智能体**（模式3 Workflow fork-join）：按 `task` 关键词路由到 4 个子智能体并发执行，汇聚 13 个 skill 的调查结果。
- **审查审批智能体**（模式2 并发 Skill）：按 `riskIds` 经 N:1 映射解析为 skill 清单，去重后并发执行，返回各风险点审查结论。
- **通用 skill 执行智能体**（单 ReActAgent 绑定多 skill）：按传入的 `skills` 清单创建一个 ReActAgent 绑定执行，可选开启昇腾 KV Cache 算力亲和（agent_hint），请求结束自动释放 KV cache。

## 技术栈

| 组件 | 版本 |
|------|------|
| Python | 3.11+（实测 3.11.9） |
| openjiuwen | 0.1.17 |
| FastAPI | 0.141.1 |
| uvicorn | 0.52.4 |
| pydantic-settings | - |

LLM 统一 OpenAI 兼容模式，切换模型只改 `.env`。已验证可用模型：GLM-5.2（本地 vLLM）、Qwen（dashscope）、DeepSeek。

> **注意**：DeepSeek 系列存在多轮工具调用 bug，多轮 ReAct 子智能体不建议使用，推荐用于单轮 chat 或轻量场景。

## 快速开始

### 1. 安装依赖

```bash
pip install -r requirements.txt
# 调试支持（可选）
pip install debugpy
```

### 2. 配置 LLM

编辑 `.env`：

```bash
LLM_CLIENT_PROVIDER=OpenAI
LLM_API_KEY=your-api-key          # 本地模型可填占位值，如 sk-local
LLM_BASE_URL=http://your-llm-endpoint/v1
LLM_MODEL_NAME=your-model-name
LLM_TEMPERATURE=0.3
LLM_MAX_TOKENS=2048
AGENT_MAX_ITERATIONS=25

# 昇腾 KV Cache 算力亲和（可选，默认 false）
# 需网关支持 agent_hint（昇腾算力亲和插件）后开启；开启后 skill 接口
# 每请求独立缓存会话（uuid），请求结束自动释放 KV cache
KV_CACHE_AFFINITY_ENABLED=false
```

### 3. 启动服务

```bash
python -m uvicorn src.main:app --reload --port 8082
```

Windows 下若遇中文乱码，加 `-X utf8`：

```bash
python -X utf8 -m uvicorn src.main:app --reload --port 8082
```

启动后访问交互式文档：`http://localhost:8082/docs`

### 4. 验证

```bash
# 健康检查
curl http://localhost:8082/health

# 贷前调查（全量）
curl -X POST http://localhost:8082/api/agents/survey/execute \
  -H "Content-Type: application/json" \
  -d '{"approvalNo":"AP2026042200001","task":""}'

# 审查审批（按风险点）
curl -X POST http://localhost:8082/api/agents/review/execute \
  -H "Content-Type: application/json" \
  -d '{"approvalNo":"AP2026042200001","riskIds":["R0001","R0019"]}'

# 通用 skill 执行（指定 skill 清单）
curl -X POST http://localhost:8082/api/agents/skill/execute \
  -H "Content-Type: application/json" \
  -d '{"approvalNo":"AP2026042200001","skills":["customer-basic-review","guarantee-review"]}'
```

## 压测（Benchmark）

针对 `POST /api/agents/skill/execute` 的独立压测脚本：`scripts/skill_benchmark.py`（零 src 依赖，仅需 httpx，滑动窗口并发）。

### 1. 启动服务

压测前先启动服务（**建议不带 `--reload`**，避免文件监控干扰）：

```bash
python -m uvicorn src.main:app --port 8082
```

链路需三层就绪：agent 服务本身、`.env` 配置的 LLM 网关可达（每个压测请求都是真实的 ReAct 多轮 LLM 调用）、（可选）KV cache 亲和网关。脚本启动时预检 `/health`（2 秒超时），服务未启动直接报错退出，不会发出压测请求。

### 2. 执行压测

```bash
# 默认：100 请求 / 并发窗口 30 / 每请求 1 skill
python scripts/skill_benchmark.py

# 自定义规模与目标
python scripts/skill_benchmark.py --base-url http://localhost:8082 \
  --iterations 20 --concurrency 5 --skills-per-request 2
```

| 参数 | 默认 | 说明 |
|------|------|------|
| `--base-url` | `http://localhost:8082` | 服务地址 |
| `--endpoint` | `/api/agents/skill/execute` | 压测接口路径 |
| `--iterations` | `100` | 总请求数 |
| `--concurrency` | `30` | 并发窗口（滑动窗口，提交完毕前在途恒为该值，尾部自然收敛） |
| `--skills-per-request` | `1` | 每请求 skill 数（超出可用数自动封顶） |
| `--skills-dir` | `resources/skills` | skill 名称扫描目录（含 skill.md 的子目录） |
| `--timeout-seconds` | `3600` | 单请求超时，须大于服务端执行时长 |

### 3. 输出与判读

- 每请求唯一 `approvalNo`（`LOAD-{序号:03d}-{uuid8}`），skills 顺序循环取用
- 按完成顺序逐条输出：`[序号/总数] approvalNo skills HTTP bound 耗时(ms)`，失败行附详情（响应体截断 200 字符）
- 成功判定：HTTP 200 + 响应 `approvalNo` 一致 + `output.skills_bound` 与提交 skill 集合等价
- 末尾汇总：成功/失败数、总耗时、吞吐量（请求/秒）、平均/最小/最大延迟 + P50/P95/P99
- 退出码：预检失败或存在失败请求 → `1`（便于脚本化判断）

```text
[1/6] approvalNo=LOAD-001-8c071ee2 skills=['customer-basic-review'] HTTP=200 bound=['customer-basic-review'] 耗时(ms)=1520
===== 压测汇总 =====
成功: 6 / 失败: 0
总耗时: 4570ms  吞吐量: 1.31 请求/秒  平均: 1520ms  最小: 1510ms  最大: 1530ms
延迟分位: P50=1515ms  P95=1530ms  P99=1530ms
```

压测规模需与 LLM 网关承载能力匹配（每请求含多轮 LLM 调用，先小规模试跑再放量）。开启 `KV_CACHE_AFFINITY_ENABLED` 时，可对照服务端 `[SkillAgent KVC]` 日志观察每请求缓存会话的创建/释放与亲和命中。

## 接口说明

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/health` | 健康检查，返回 LLM 配置状态与模型名 |
| POST | `/api/agents/survey/execute` | 贷前调查。`task` 为空跑全部，匹配关键词跑对应子智能体 |
| POST | `/api/agents/review/execute` | 审查审批。按 `riskIds` 经 N:1 映射并发执行 |
| POST | `/api/agents/skill/execute` | 通用 skill 执行。创建一个 ReActAgent 绑定指定 skills 执行 |
| GET | `/docs` | Swagger 交互式文档 |

### 贷前调查请求

```json
{
  "approvalNo": "AP2026042200001",
  "task": "客户信息调查"
}
```

`task` 可选值：`客户信息调查` / `企业调查` / `贷款信息调查` / `担保信息调查`，为空则全量调查。

### 审查审批请求

```json
{
  "approvalNo": "AP2026042200001",
  "riskIds": ["R0001", "R0006", "R0019"]
}
```

`riskIds` 为风险评估引擎输出的"审慎"风险点 ID，经 `review-skills.yml` 的 N:1 映射解析为 skill 清单（多个 riskId 可映射同一 skill，去重后只执行一次）。

### 通用 skill 执行请求

```json
{
  "approvalNo": "AP2026042200001",
  "skills": ["customer-basic-review", "guarantee-review"]
}
```

`skills` 为 `resources/skills/` 下的目录名（调查/审查类均可，共 37 个）。未知 skill 自动忽略并在响应中回显 `skills_ignored`，全部无效返回 400。响应 `output` 含 LLM 的 JSON 汇总及 `skills_bound`、`kv_cache`（亲和开启时含每请求会话 id）等观测字段。

## 架构

### 贷前调查（模式3 fork-join）

```
Start → DataPrefetch → fork(4 SubAgentComponent) → Aggregator(wait_for_all) → End
```

4 个子智能体（customer/enterprise/loan/guarantee）+ 13 个 skill，定义在 `resources/sub-agents.yml`。子智能体节点内按 `task` 关键词跳过（不命中零 token），结果经 shared dict 聚合。

### 审查审批（模式2 并发 Skill）

```
riskIds → resolve_risk_ids_to_skills（N:1 去重）→ asyncio.gather(每 skill 一个 ReActAgent) → 聚合
```

24 个 skill 分 7 类（贷款当事人/经营实体/抵押物/还款能力/授信方案/风险信息/组合审查），50 个 riskId 经 N:1 映射，定义在 `resources/review-skills.yml`。每个并发 agent 只注册 1 个 skill，query 中带命中的 riskId 让 LLM 聚焦审查。

## 项目结构

```
agent-server-jiuwen/
├── src/
│   ├── main.py                      # FastAPI 入口 + lifespan(Runner.start/stop)
│   ├── config.py                    # 配置(pydantic-settings + .env + 路径常量)
│   ├── core/
│   │   ├── llm.py                   # LLM 工厂(统一一套配置, 亲和声明)
│   │   ├── agent_builder.py         # ReActAgent 构建(渐进式 skill + sys_operation + 亲和透传)
│   │   ├── kv_cache.py              # KVCacheRuntime 进程级单例 + 关闭兜底
│   │   ├── skill_agent_config.py    # 通用 skill 智能体配置加载器(读 skill-agent.yml)
│   │   ├── components.py            # Workflow 组件(DataPrefetch/SubAgent/Aggregator)
│   │   ├── workflow_builder.py      # 贷前调查 fork-join 工作流构建
│   │   ├── sub_agent_factory.py     # 贷前调查子智能体工厂(读 sub-agents.yml)
│   │   ├── review_config.py         # 审查审批配置加载器(读 review-skills.yml + N:1 映射)
│   │   ├── sys_operation.py         # 本地 SysOperation(read_file 工具来源)
│   │   ├── observability.py         # Langfuse 可观测性(可选)
│   │   └── json_extractor.py        # 健壮 JSON 解析(4级降级)
│   ├── routers/
│   │   ├── health.py                # GET /health
│   │   ├── survey.py                # POST /api/agents/survey/execute
│   │   ├── review.py                # POST /api/agents/review/execute
│   │   └── skill_agent.py           # POST /api/agents/skill/execute
│   ├── services/
│   │   ├── survey_service.py        # 贷前调查服务(Workflow 运行)
│   │   ├── review_service.py        # 审查审批服务(asyncio.gather 并发)
│   │   └── skill_agent_service.py   # 通用 skill 服务(uuid 缓存会话 + release_kvc)
│   ├── schemas/
│   │   └── dto.py                   # 请求/响应模型(Pydantic v2, alias 桥接 camelCase)
│   └── tools/
│       └── credit_data.py           # get_data_by_topics 工具 + DataMapper + contextvars
├── resources/
│   ├── sub-agents.yml               # 贷前调查子智能体→skill 映射 + keywords + system-prompt
│   ├── review-skills.yml            # 审查审批 riskId→skill N:1 映射 + skill 元信息
│   ├── skill-agent.yml              # 通用 skill 智能体配置(name/description/system-prompt)
│   ├── skills/                      # 37 个 Skill(13 贷前调查 + 24 审查审批)
│   │   ├── customer-*/              # 贷前调查 skill
│   │   ├── enterprise-*/
│   │   ├── loan-*/
│   │   ├── guarantee-*/
│   │   └── review-*/                # 审查审批 skill
│   └── data/
│       └── credit_data.json         # mock 信贷数据
├── tests/
│   └── test_smoke.py                # 冒烟测试(29 个,无需 LLM Key)
├── scripts/
│   └── skill_benchmark.py           # skill 接口压测脚本(独立,零 src 依赖)
├── .env                             # LLM 配置
├── requirements.txt
├── pytest.ini
└── AGENTS.md                        # 开发规范与陷阱清单
```

## 配置驱动

### 切换 LLM 模型

只改 `.env` 的 `LLM_BASE_URL` / `LLM_API_KEY` / `LLM_MODEL_NAME`，不改代码。

### 增删贷前调查 skill

编辑 `resources/sub-agents.yml` 的 `sub_agents.<key>.skills` 列表，在 `resources/skills/<name>/` 下创建 `skill.md`。

### 增删审查审批 skill / riskId 映射

编辑 `resources/review-skills.yml`：
- `risk_skill_mapping`：增删 riskId → skill 映射（N:1）
- `skills`：增删 skill 元信息（name/category/label/risk_ids/data_topics）
- 在 `resources/skills/<name>/` 下创建 `skill.md`

### 切换数据源

`src/tools/credit_data.py` 的 `DataMapper` 从 `resources/data/credit_data.json` 读 mock 数据。替换为真实接口时，实现新的取数逻辑即可。

## 测试

```bash
# 全部冒烟测试（无需 LLM Key）
python -m pytest tests/test_smoke.py -v

# 单个测试
python -m pytest tests/test_smoke.py::test_review_resolve_risk_ids_dedup -v
```

29 个测试覆盖：配置校验、数据映射、子智能体配置、关键字路由、riskId N:1 映射去重、JSON 提取（4 级降级）、skill 清单解析、KV Cache 亲和（配置声明/runtime 单例/无 LLM 退避）、HTTP 端点。

## 关键设计说明

- **包名是 `src`**：导入为 `from src.core.llm import ...`。`pytest.ini` 设 `pythonpath = . src`（rootdir 入 path，隔离 Python 下亦可导入）。直接运行脚本需设 `PYTHONPATH` 为项目根。
- **contextvars 传 approvalNo**：`approvalNo` 经 contextvars 在工具内传递，`SubAgentComponent.invoke` / `ReviewService._execute_skill` / `SkillAgentService.execute` 内 per-task set，finally reset。
- **KV Cache 算力亲和**：双开关（client `extensions.kv_cache.mode=affinity` + agent `enable_kv_cache_affinity`），每请求 uuid 自指根缓存会话（与 approvalNo 解耦，天然并发安全），请求结束 `release_kvc()` 驱逐整棵缓存树，进程退出 `close_kv_cache_runtime()` 兜底。网关无亲和插件时 fail-open 仅告警。
- **渐进式 skill**：`register_skill` 只加载 metadata，LLM 用 `read_file` 按需读 `skill.md` 全文。必须注册 `read_file` 工具卡，否则 LLM 无法读 skill。
- **JSON 输出**：ReActAgent 不支持 output_parser 配置，输出由 system prompt 引导 + `extract_json_node`（4 级降级：markdown fence → 数组末元素 → 嵌入子串 → 原文）解析。
- **fork-join 聚合用 shared dict**：多上游 `inputs_schema` 引用不可靠，`AggregatorComponent` 读 shared dict。

更多开发规范与陷阱见 `AGENTS.md`。
