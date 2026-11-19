from __future__ import annotations

from pathlib import Path
from typing import Any, Optional

import yaml

from openjiuwen.core.single_agent import ReActAgent

from src.config import SUB_AGENTS_YML, Settings
from src.core.agent_builder import build_react_agent

_CFG_CACHE: Optional[dict] = None


def _load_config() -> dict:
    global _CFG_CACHE
    if _CFG_CACHE is None:
        with open(SUB_AGENTS_YML, "r", encoding="utf-8") as f:
            _CFG_CACHE = yaml.safe_load(f) or {}
    return _CFG_CACHE


def sub_agent_keys() -> list[str]:
    return list(_load_config().get("sub_agents", {}).keys())


def get_sub_agent_config(key: str) -> dict[str, Any]:
    return _load_config().get("sub_agents", {}).get(key, {})


async def build_sub_agent(key: str, settings: Optional[Settings] = None) -> tuple[ReActAgent, dict[str, Any]]:
    cfg = get_sub_agent_config(key)
    if not cfg:
        raise KeyError(f"sub-agents.yml 中未找到子智能体: {key}")
    agent = await build_react_agent(
        agent_id=f"survey-{key}",
        agent_name=cfg.get("name", key),
        description=cfg.get("description", ""),
        system_prompt=cfg.get("system-prompt", ""),
        skill_names=cfg.get("skills", []),
        settings=settings,
        parallel_tool_calls=True,
    )
    return agent, cfg
