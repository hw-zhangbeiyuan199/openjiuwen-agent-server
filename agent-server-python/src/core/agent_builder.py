from __future__ import annotations

from pathlib import Path
from typing import Optional

from openjiuwen.core.foundation.tool import tool  # noqa: F401  (保持 @tool 可被发现)
from openjiuwen.core.kv_cache.kv_cache_config import KVCacheAffinityConfig
from openjiuwen.core.runner import Runner
from openjiuwen.core.single_agent import AgentCard, ReActAgent, ReActAgentConfig

from src.config import SKILLS_DIR, Settings
from src.core.llm import create_llm_client_config, create_llm_request_config
from src.core.sys_operation import (
    ensure_sys_operation,
    get_execute_code_tool_card,
    get_execute_cmd_tool_card,
    get_read_file_tool_card,
)
from src.tools.credit_data import get_data_by_topics

_shared_tool_registered = False


def _register_shared_tools_once() -> None:
    global _shared_tool_registered
    if _shared_tool_registered:
        return
    Runner.resource_mgr.add_tool(get_data_by_topics, skip_if_exists=True)
    _shared_tool_registered = True


def find_skill_dir(skill_name: str) -> Optional[Path]:
    """按 skill 名称查找其目录（含 skill.md/SKILL.md）。"""
    direct = SKILLS_DIR / skill_name
    if direct.is_dir() and _has_skill_md(direct):
        return direct
    for md in SKILLS_DIR.rglob("*.md"):
        if md.stem.lower() == "skill" and md.parent.name == skill_name:
            return md.parent
    return None


def _has_skill_md(d: Path) -> bool:
    return any(p.stem.lower() == "skill" for p in d.iterdir() if p.is_file())


async def build_react_agent(
    *,
    agent_id: str,
    agent_name: str,
    description: str,
    system_prompt: str,
    skill_names: Optional[list[str]] = None,
    settings: Optional[Settings] = None,
    parallel_tool_calls: bool = True,
    enable_kv_cache_affinity: bool = False,
) -> ReActAgent:
    """构建带渐进式 skill 的 ReActAgent。

    - 配置统一 LLM（create_llm_*）
    - 注册 sys_operation（read_file/execute_code/execute_cmd 工具来源）
    - 注册 get_data_by_topics 工具
    - 渐进式注册 skill：只加载 metadata，LLM 用 read_file 按需读全文
    """
    from src.config import get_settings

    s = settings or get_settings()
    sys_op_id = ensure_sys_operation(s)
    _register_shared_tools_once()

    config = ReActAgentConfig()
    config.model_client_config = create_llm_client_config(s)
    config.model_config_obj = create_llm_request_config(s)
    config.prompt_template = [{"role": "system", "content": system_prompt}]
    config.max_iterations = s.agent_max_iterations
    config.parallel_tool_calls = parallel_tool_calls
    config.sys_operation_id = sys_op_id
    if enable_kv_cache_affinity:
        config.kv_cache_affinity_config = KVCacheAffinityConfig(
            enable_kv_cache_affinity=True
        )

    card = AgentCard(id=agent_id, name=agent_name, description=description)
    agent = ReActAgent(card)
    agent.configure(config)

    for getter in (
        get_read_file_tool_card,
        get_execute_code_tool_card,
        get_execute_cmd_tool_card,
    ):
        tc = getter(sys_op_id)
        if tc is not None:
            agent.ability_manager.add(tc)

    agent.ability_manager.add(get_data_by_topics.card)

    for sn in skill_names or []:
        skill_dir = find_skill_dir(sn)
        if skill_dir:
            await agent.register_skill(str(skill_dir))

    return agent
