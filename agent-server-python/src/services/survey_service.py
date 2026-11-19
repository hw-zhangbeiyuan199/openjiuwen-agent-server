from __future__ import annotations

from typing import Any, Optional

from openjiuwen.core.runner import Runner

from src.config import Settings, get_settings
from src.core.workflow_builder import build_survey_workflow
from src.schemas.dto import SurveyResult


class SurveyService:
    """贷前调查应用服务：构建并运行 fork-join 工作流，返回汇聚结果。"""

    def __init__(self) -> None:
        self._workflow = None
        self._settings: Optional[Settings] = None

    async def _get_workflow(self, settings: Settings):
        if self._workflow is None or self._settings is not settings:
            self._workflow = await build_survey_workflow(settings)
            self._settings = settings
        return self._workflow

    async def execute(self, approval_no: str, task: Optional[str] = None) -> SurveyResult:
        s = get_settings()
        if not s.has_llm:
            raise ValueError(
                "LLM_API_KEY 未配置，请在 .env 中填写 LLM_API_KEY/LLM_BASE_URL/LLM_MODEL_NAME"
            )
        wf = await self._get_workflow(s)
        inputs = {"approvalNo": approval_no, "task": task or ""}
        raw = await Runner.run_workflow(wf, inputs, session=approval_no)
        data: Any = getattr(raw, "result", raw)
        if isinstance(data, dict) and isinstance(data.get("output"), dict):
            data = data["output"]
        if not isinstance(data, dict):
            data = {"output": data}
        data.setdefault("approvalNo", approval_no)
        return SurveyResult(approval_no=approval_no, output=data)
