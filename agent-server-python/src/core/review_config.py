from __future__ import annotations

from typing import Any, Optional

import yaml

from src.config import REVIEW_SKILLS_YML

_CFG_CACHE: Optional[dict] = None


def _load_config() -> dict:
    global _CFG_CACHE
    if _CFG_CACHE is None:
        with open(REVIEW_SKILLS_YML, "r", encoding="utf-8") as f:
            _CFG_CACHE = yaml.safe_load(f) or {}
    return _CFG_CACHE


def get_review_config() -> dict:
    return _load_config().get("review", {})


def get_risk_skill_mapping() -> dict[str, str]:
    """riskId → skill_name 映射表（N:1：多个 riskId 指向同一 skill）。"""
    return get_review_config().get("risk_skill_mapping", {})


def get_review_skills() -> list[dict[str, Any]]:
    return get_review_config().get("skills", [])


def get_review_system_prompt() -> str:
    return get_review_config().get("system_prompt", "")


def get_skill_meta(skill_name: str) -> dict[str, Any]:
    for s in get_review_skills():
        if s.get("name") == skill_name:
            return s
    return {}


def get_skill_data_topics(skill_name: str) -> list[str]:
    return get_skill_meta(skill_name).get("data_topics", [])


def get_skill_risk_ids(skill_name: str) -> list[str]:
    return get_skill_meta(skill_name).get("risk_ids", [])


def resolve_risk_ids_to_skills(risk_ids: list[str]) -> dict[str, list[str]]:
    """riskIds → {skill_name: [命中的 riskIds]}（去重，N:1）。

    多个 riskId 映射到同一 skill 时合并；同一 skill 只执行一次。
    未知 riskId 被忽略（调用方应保证 riskId 在映射表中）。
    """
    mapping = get_risk_skill_mapping()
    result: dict[str, list[str]] = {}
    for rid in risk_ids or []:
        skill = mapping.get(rid)
        if not skill:
            continue
        if skill not in result:
            result[skill] = []
        if rid not in result[skill]:
            result[skill].append(rid)
    return result


def review_skill_names() -> list[str]:
    return [s["name"] for s in get_review_skills() if s.get("name")]
