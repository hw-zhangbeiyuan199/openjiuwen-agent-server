from __future__ import annotations

import contextvars
import json
from typing import Any

from openjiuwen.core.foundation.tool import tool

from src.config import DATA_DIR

_current_approval_no: contextvars.ContextVar[str] = contextvars.ContextVar(
    "current_approval_no", default=""
)

_TOPIC_ALIAS = {
    "客户信息": "customer",
    "客户基本情况": "customer.basic",
    "客户基本信息": "customer.basic",
    "个人资产负债": "customer.asset",
    "客户征信": "customer.credit",
    "征信": "customer.credit",
    "流水": "customer.flow",
    "交易流水": "customer.flow",
    "涉诉": "customer.litigation",
    "客户涉诉": "customer.litigation",
    "客户身份": "customer.identity",
    "准入": "customer.admission",
    "企业信息": "enterprise",
    "工商": "enterprise.biz",
    "工商信息": "enterprise.biz",
    "地址": "enterprise.address",
    "企业信用": "enterprise.credit",
    "贷款信息": "loan",
    "贷款用途": "loan.purpose",
    "用途材料": "loan.purpose",
    "抵押物": "loan.collateral",
    "担保信息": "guarantee",
    "担保": "guarantee.guarantor",
    "担保人": "guarantee.guarantor",
}


def set_current_approval_no(approval_no: str | None):
    return _current_approval_no.set(approval_no or "")


def reset_current_approval_no(token):
    _current_approval_no.reset(token)


class DataMapper:
    """按数据主题从本地 mock 信贷数据中取数，支持点分路径与别名。"""

    def __init__(self, data_dir=DATA_DIR) -> None:
        self._data_dir = data_dir
        self._cache: dict[str, dict] = {}

    def _load_all(self) -> dict[str, dict]:
        if self._cache:
            return self._cache
        for fp in self._data_dir.glob("*.json"):
            try:
                content = json.loads(fp.read_text(encoding="utf-8"))
            except Exception:
                continue
            if isinstance(content, dict):
                for key, record in content.items():
                    if isinstance(record, dict):
                        self._cache[key] = record
        return self._cache

    def get_mapped_data(self, approval_no: str, data_requirements: list[str]) -> Any:
        store = self._load_all()
        record = store.get(approval_no) or store.get("default") or {}
        if not record:
            return {"error": f"未找到审批单号 {approval_no} 对应的信贷数据"}
        result: dict[str, Any] = {}
        for req in data_requirements or []:
            path = _TOPIC_ALIAS.get(req, req)
            value = self._resolve_path(record, path)
            result[req] = value
        return result

    @staticmethod
    def _resolve_path(record: dict, path: str) -> Any:
        cur: Any = record
        for seg in str(path).split("."):
            if isinstance(cur, dict):
                cur = cur.get(seg)
            else:
                return None
        return cur


_data_mapper = DataMapper()


@tool(name="get_data_by_topics", description="按数据主题获取信贷数据，如客户信息、企业信息、贷款用途、流水、征信、资产、担保等")
def get_data_by_topics(data_requirements: list) -> str:
    """根据传入的数据主题列表，从信贷系统拉取对应数据并返回 JSON 文本。

    Args:
        data_requirements: 数据主题列表，如 ["客户基本情况", "客户征信", "流水"]
    """
    approval_no = _current_approval_no.get()
    data = _data_mapper.get_mapped_data(approval_no, data_requirements)
    return json.dumps(data, ensure_ascii=False)
