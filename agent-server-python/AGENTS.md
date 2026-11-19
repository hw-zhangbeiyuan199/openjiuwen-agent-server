# AGENTS.md

Agent guidance for the 贷前调查 (pre-loan investigation) agent server. Verified against the installed stack: Python 3.11.9, openjiuwen **0.1.17**, FastAPI 0.141.1.

## Commands

```bash
python -m uvicorn src.main:app --reload --port 8082        # run server (lifespan starts Runner)
python -m pytest tests/test_smoke.py -v                    # tests, no LLM key required
python -m pytest tests/test_smoke.py::test_sub_agent_keyword_routing -v   # single test
```

No lint/typecheck/formatter config exists (no Makefile, ruff, or mypy). `pyproject.toml` is minimal and its `requires-python = ">=3.9"` is **stale** — openjiuwen actually needs Python 3.11+. `pip.ini` points pip at the Aliyun mirror.

## Package quirk: the import root is literally `src`

The app package is named `src` (not `app`), so imports are `from src.core.llm import ...`. `pytest.ini` sets `pythonpath = src`. **Running a script directly** (not via `-m`/pytest) fails with `ModuleNotFoundError: No module named 'src'` unless you set `PYTHONPATH` to the repo root.

## Architecture: Workflow fork-join (mode 3)

Entry: `src/main.py` (FastAPI lifespan: `init_observability` → `Runner.start()` → yield → `Runner.stop()` → `shutdown_observability()`). Three endpoints: `GET /health`, `POST /api/agents/survey/execute` (`{approvalNo, task?}`), `POST /api/agents/review/execute` (`{approvalNo, riskIds}`).

Flow (`src/core/workflow_builder.py`): `Start → DataPrefetch → fork(4 SubAgentComponent) → Aggregator(wait_for_all) → End`.
- 4 sub-agents (customer/enterprise/loan/guarantee) + 13 skills, defined in `resources/sub-agents.yml` (name/keywords/skills/system-prompt).
- **task routing = in-node keyword skip**, not `BranchRouter` (it is mutually exclusive). `task=""` runs all sub-agents; matched keywords decide which run.
- **Fork-join aggregation uses a shared dict, NOT `inputs_schema "${comp.field}"`** — multi-upstream references are unreliable; the `AggregatorComponent` reads a `shared` dict the `SubAgentComponent`s wrote to.
- `approvalNo` is passed via `contextvars` (`src/tools/credit_data.py`) and **set per-task inside `SubAgentComponent.invoke`** — contextvars do NOT transfer across Workflow/Pregel nodes, so setting it in `DataPrefetch` is insufficient.

Config-driven: change sub-agent skills/keywords/prompts in `resources/sub-agents.yml`; skills live in `resources/skills/<name>/skill.md`; mock credit data in `resources/data/credit_data.json`.

## Architecture: Review concurrent skills (mode 2)

`src/services/review_service.py`: `riskIds → resolve_risk_ids_to_skills` (N:1 dedup via `resources/review-skills.yml`) → `asyncio.gather` (one ReActAgent per skill) → `_aggregate` (overall conclusion APPROVED/NEED_REVIEW/REJECTED).
- 24 review skills + 50 riskId→skill mappings, defined in `resources/review-skills.yml`.
- **Not a Workflow** — no fork-join, no `WORKFLOW_EXECUTE_TIMEOUT`. Each skill is an independent `agent.invoke()`; only the per-call LLM timeout (`llm.py: timeout=86400`) applies.
- `approvalNo` set via contextvars per-skill inside `ReviewService._execute_skill` (same pattern as survey).
- Config-driven: change riskId↔skill mapping or skill metadata in `resources/review-skills.yml`.

## openjiuwen 0.1.17 API — the reference docs are for 0.1.16

The repo-local skills under `.opencode/skills/credit-agent-creator-py/references/` describe **0.1.16.post6**. Several APIs they reference do **not** exist in the installed 0.1.17. Verify against the installed package (`D:\Program Files\Python311\Lib\site-packages\openjiuwen`) or source at `D:\cgb-agent\agent-core-v0.1.17`.

Confirmed differences (these will break code written straight from the 0.1.16 docs):
- **No `team_trace` context manager.** Use `init_observability`/`shutdown_observability`/`is_initialized` from `openjiuwen.extensions.observability.setup` with `ObservabilityConfig` (from `.config`).
- **No `ensure_sys_operation()` helper.** Use the project's local wrapper `src/core/sys_operation.py:ensure_sys_operation()` (idempotent), which calls `Runner.resource_mgr.add_sys_operation(SysOperationCard(id, mode=OperationMode.LOCAL, work_config=LocalWorkConfig(...)))`, then fetch tool cards with `Runner.resource_mgr.get_sys_op_tool_cards(id, operation_name="fs", tool_name="read_file")`.
- **`add_ability(card, resource)` takes two args.** For card-only registration use `agent.ability_manager.add(card)`.
- **`AgentCard` has no `version` field** (only `WorkflowCard` does). `AgentCard(id=..., name=..., description=...)`.
- **`ReActAgentConfig.model_config_obj`** (not `model_config`); `Model.__init__` param is `model_config`.
- **`ModelRequestConfig` field is `model_name` with alias `model`** — construct as `ModelRequestConfig(model="qwen-plus")`.
- **`register_skill` is async** and requires `config.sys_operation_id` set, else it is a silent no-op. Skill files are found by `_find_skill_md` looking for `skill.md` (case-insensitive) in the registered dir.
- **`Runner` is a singleton class with classmethods** — `Runner.start()`, `Runner.resource_mgr.add_agent(card, lambda: agent)`, `Runner.run_workflow(wf, inputs, session=approval_no)` (returns `WorkflowOutput` with `.result`).

Skill progressive disclosure: `register_skill` only loads metadata; the agent reads the full skill body via the `read_file` sys-operation tool at runtime. You must register the `read_file` tool card alongside skills or the LLM cannot read them (logs `AGENT_TOOL_NOT_FOUND`).

## LLM config

Single OpenAI-compatible config via `.env`: `LLM_API_KEY` / `LLM_BASE_URL` / `LLM_MODEL_NAME` / `LLM_TEMPERATURE`. The project's model is declared in `model_config.json` (`glm-52`, `http://172.24.107.133:7000/v1`); `.env` pre-fills that endpoint with an empty `LLM_API_KEY` to fill in. Switching models means editing `.env` only.

## Workflow timeout gotcha

openjiuwen defaults the **whole** fork-join execution to 60 s (`session/config/base.py: WORKFLOW_EXECUTE_TIMEOUT`). A ReAct sub-agent doing multi-round LLM+tool calls (up to 25 iterations) easily exceeds this. The env var `WORKFLOW_EXECUTE_TIMEOUT` (seconds) overrides it, but openjiuwen reads it from `os.environ` — **not** from pydantic Settings, so `.env` alone is insufficient. `src/config.py:get_settings()` bridges this: it reads the pydantic field `workflow_execute_timeout` (alias `WORKFLOW_EXECUTE_TIMEOUT`, default 300) and sets `os.environ.setdefault(...)` so openjiuwen's `_load_env_configs()` picks it up. Only the survey (mode 3) Workflow is affected; the review (mode 2) uses `asyncio.gather` with no workflow timeout.

## JSON output

`ReActAgent` does not support an `output_parser` config. Output is guided by the system prompt and parsed in the service layer with `extract_json_node` (`src/core/json_extractor.py`, 4-level fallback: markdown fence → array-last-object → embedded substring → raw).
