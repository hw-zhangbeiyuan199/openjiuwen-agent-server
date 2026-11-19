from __future__ import annotations

from typing import Optional

from openjiuwen.core.foundation.tool import ToolCard
from openjiuwen.core.runner import Runner
from openjiuwen.core.sys_operation import (
    LocalWorkConfig,
    OperationMode,
    SysOperationCard,
)

from src.config import PROJECT_ROOT, Settings, get_settings

_registered_ids: set[str] = set()


def ensure_sys_operation(settings: Settings | None = None) -> str:
    """注册一个本地 SysOperation 并返回其 id（幂等）。

    SysOperation 是 read_file / execute_code / execute_cmd 工具的来源。
    必须在 Runner.start() 之后调用。
    """
    s = settings or get_settings()
    sys_op_id = s.sys_operation_id
    if sys_op_id in _registered_ids:
        return sys_op_id
    card = SysOperationCard(
        id=sys_op_id,
        mode=OperationMode.LOCAL,
        work_config=LocalWorkConfig(
            sandbox_root=[str(PROJECT_ROOT)],
            restrict_to_sandbox=False,
        ),
    )
    Runner.resource_mgr.add_sys_operation(card)
    _registered_ids.add(sys_op_id)
    return sys_op_id


def _get_card(sys_op_id: str, operation_name: str, tool_name: str) -> Optional[ToolCard]:
    card = Runner.resource_mgr.get_sys_op_tool_cards(
        sys_op_id, operation_name=operation_name, tool_name=tool_name
    )
    if isinstance(card, list):
        return card[0] if card else None
    return card


def get_read_file_tool_card(sys_op_id: str) -> Optional[ToolCard]:
    return _get_card(sys_op_id, "fs", "read_file")


def get_execute_code_tool_card(sys_op_id: str) -> Optional[ToolCard]:
    return _get_card(sys_op_id, "code", "execute_code")


def get_execute_cmd_tool_card(sys_op_id: str) -> Optional[ToolCard]:
    return _get_card(sys_op_id, "shell", "execute_cmd")
