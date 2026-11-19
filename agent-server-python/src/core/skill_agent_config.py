from __future__ import annotations

from typing import Optional

import yaml

from src.config import SKILL_AGENT_YML

_CFG_CACHE: Optional[dict] = None


def _load_config() -> dict:
    global _CFG_CACHE
    if _CFG_CACHE is None:
        with open(SKILL_AGENT_YML, "r", encoding="utf-8") as f:
            _CFG_CACHE = yaml.safe_load(f) or {}
    return _CFG_CACHE


def get_skill_agent_config() -> dict:
    return _load_config().get("skill_agent", {})


def get_skill_agent_name() -> str:
    return get_skill_agent_config().get("name", "通用skill执行智能体")


def get_skill_agent_description() -> str:
    return get_skill_agent_config().get("description", "")


def get_skill_agent_system_prompt() -> str:
    return get_skill_agent_config().get("system_prompt", "")
