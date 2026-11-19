from __future__ import annotations

from typing import Any, Optional

from pydantic import BaseModel, Field


class SurveyRequest(BaseModel):
    approval_no: str = Field(alias="approvalNo", description="待分析的审批单号")
    task: Optional[str] = Field(
        default=None,
        description="调查范围：客户信息调查/企业调查/贷款信息调查/担保信息调查；为空则全量调查",
    )
    model_config = {"populate_by_name": True}


class SurveyResult(BaseModel):
    approval_no: str = Field(alias="approvalNo")
    output: Any = Field(default=None, description="调查结果 JSON 对象")
    model_config = {"populate_by_name": True}


class ReviewRequest(BaseModel):
    approval_no: str = Field(alias="approvalNo", description="待分析的审批单号")
    risk_ids: list[str] = Field(
        alias="riskIds",
        description="风险ID列表，风险评估引擎输出的需二次分析的'审慎'风险点",
    )
    model_config = {"populate_by_name": True}


class ReviewResult(BaseModel):
    approval_no: str = Field(alias="approvalNo")
    output: Any = Field(default=None, description="审查结果 JSON 对象")
    model_config = {"populate_by_name": True}


class SkillAgentRequest(BaseModel):
    approval_no: str = Field(alias="approvalNo", description="待分析的审批单号")
    skills: list[str] = Field(
        alias="skills",
        description="需绑定的 skill 名称列表（resources/skills 下的目录名），未知名称将被忽略",
    )
    model_config = {"populate_by_name": True}


class SkillAgentResult(BaseModel):
    approval_no: str = Field(alias="approvalNo")
    output: Any = Field(default=None, description="skill 执行结果 JSON 对象")
    model_config = {"populate_by_name": True}
