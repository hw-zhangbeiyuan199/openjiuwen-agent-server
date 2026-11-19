import warnings

warnings.filterwarnings("ignore")

from fastapi.testclient import TestClient

from src.config import get_settings, SKILLS_DIR
from src.core.components import SubAgentComponent
from src.core.json_extractor import extract_json_node
from src.core.review_config import (
    get_review_skills,
    get_risk_skill_mapping,
    resolve_risk_ids_to_skills,
    review_skill_names,
)
from src.core.sub_agent_factory import get_sub_agent_config, sub_agent_keys
from src.tools.credit_data import DataMapper


def test_config_has_llm_flag():
    s = get_settings()
    assert hasattr(s, "has_llm")
    assert isinstance(s.has_llm, bool)


def test_data_mapper_returns_customer_basic():
    mapper = DataMapper()
    data = mapper.get_mapped_data("AP2026042200001", ["客户基本情况"])
    assert "客户基本情况" in data
    basic = data["客户基本情况"]
    assert isinstance(basic, dict)
    assert basic.get("name") == "张三"


def test_data_mapper_alias_flow():
    mapper = DataMapper()
    data = mapper.get_mapped_data("AP2026042200001", ["流水"])
    flow = data["流水"]
    assert flow.get("stable") is True


def test_data_mapper_unknown_approval_falls_back_default():
    mapper = DataMapper()
    data = mapper.get_mapped_data("NOT_EXIST", ["客户基本情况"])
    basic = data["客户基本情况"]
    assert basic.get("name") == "示例用户"


def test_sub_agent_config_has_four_agents():
    keys = sub_agent_keys()
    assert set(keys) == {"customer", "enterprise", "loan", "guarantee"}
    customer = get_sub_agent_config("customer")
    assert len(customer["skills"]) == 7
    assert len(get_sub_agent_config("enterprise")["skills"]) == 3
    assert len(get_sub_agent_config("loan")["skills"]) == 2
    assert len(get_sub_agent_config("guarantee")["skills"]) == 1


def test_thirteen_skill_dirs_exist():
    skills = [
        p
        for p in SKILLS_DIR.iterdir()
        if p.is_dir() and not p.name.startswith("review-")
    ]
    assert len(skills) == 13


def test_sub_agent_keyword_routing():
    customer = SubAgentComponent(
        agent=None,
        name="客户调查",
        keywords=["客户", "个人", "流水"],
        skill_names=[],
        shared={},
        key="customer",
    )
    assert customer.task_matches("客户信息调查") is True
    assert customer.task_matches("企业调查") is False
    assert customer.task_matches("") is True  # 空 task → 执行全部


def test_json_extractor_markdown_fence():
    text = '```json\n{"conclusion": "APPROVED", "summary": "ok"}\n```'
    parsed = extract_json_node(text)
    assert parsed["conclusion"] == "APPROVED"


def test_json_extractor_array_last_object():
    text = '[{"a": 1}, {"a": 2}, {"a": 3}]'
    parsed = extract_json_node(text)
    assert parsed == {"a": 3}


def test_json_extractor_plain_dict():
    text = '{"x": 1}'
    parsed = extract_json_node(text)
    assert parsed == {"x": 1}


def test_health_endpoint():
    from src.main import app

    client = TestClient(app)
    resp = client.get("/health")
    assert resp.status_code == 200
    body = resp.json()
    assert body["status"] == "ok"
    assert "llm_configured" in body


def test_survey_rejects_without_llm():
    from src.main import app

    client = TestClient(app)
    resp = client.post(
        "/api/agents/survey/execute",
        json={"approvalNo": "AP2026042200001", "task": "客户信息调查"},
    )
    s = get_settings()
    if s.has_llm:
        assert resp.status_code in (200, 500)
    else:
        assert resp.status_code == 400


# ===== 审查审批智能体 =====


def test_review_config_loads():
    mapping = get_risk_skill_mapping()
    assert len(mapping) >= 50
    assert mapping["R0001"] == "review-borrower-basic"


def test_review_risk_mapping_is_n_to_one():
    mapping = get_risk_skill_mapping()
    skills = set(mapping.values())
    assert len(mapping) > len(skills)


def test_review_resolve_risk_ids_dedup():
    result = resolve_risk_ids_to_skills(["R0006", "R0007", "R0008"])
    assert list(result.keys()) == ["review-borrower-credit"]
    assert set(result["review-borrower-credit"]) == {"R0006", "R0007", "R0008"}


def test_review_resolve_unknown_risk_id_ignored():
    assert resolve_risk_ids_to_skills(["R9999"]) == {}


def test_review_twenty_four_skills():
    assert len(get_review_skills()) == 24
    assert len(review_skill_names()) == 24


def test_review_skill_dirs_exist():
    for name in review_skill_names():
        assert (SKILLS_DIR / name / "skill.md").is_file()


def test_review_endpoint_rejects_empty_risk_ids():
    from src.main import app

    client = TestClient(app)
    resp = client.post(
        "/api/agents/review/execute",
        json={"approvalNo": "AP2026042200001", "riskIds": []},
    )
    assert resp.status_code == 400


def test_review_endpoint_rejects_without_llm():
    from src.main import app

    client = TestClient(app)
    resp = client.post(
        "/api/agents/review/execute",
        json={"approvalNo": "AP2026042200001", "riskIds": ["R0001", "R0006"]},
    )
    s = get_settings()
    if s.has_llm:
        assert resp.status_code in (200, 500)
    else:
        assert resp.status_code == 400


# ===== 通用 skill 执行智能体 =====


def test_skill_agent_config_loads():
    from src.core.skill_agent_config import (
        get_skill_agent_name,
        get_skill_agent_system_prompt,
    )

    assert get_skill_agent_name()
    assert "read_file" in get_skill_agent_system_prompt()
    assert "get_data_by_topics" in get_skill_agent_system_prompt()


def test_find_skill_dir_supports_survey_and_review():
    from src.core.agent_builder import find_skill_dir

    assert find_skill_dir("customer-basic-review") is not None
    assert find_skill_dir("review-borrower-basic") is not None
    assert find_skill_dir("not-a-skill") is None


def test_skill_service_resolve_skill_names():
    from src.services.skill_agent_service import _resolve_skill_names

    valid, ignored = _resolve_skill_names(
        [
            "customer-basic-review",
            "review-borrower-basic",
            "not-a-skill",
            "customer-basic-review",
        ]
    )
    assert valid == ["customer-basic-review", "review-borrower-basic"]
    assert ignored == ["not-a-skill"]
    assert _resolve_skill_names(["not-a-skill"]) == ([], ["not-a-skill"])
    assert _resolve_skill_names([""]) == ([], [])


def test_skill_endpoint_rejects_empty_skills():
    from src.main import app

    client = TestClient(app)
    resp = client.post(
        "/api/agents/skill/execute",
        json={"approvalNo": "AP2026042200001", "skills": []},
    )
    assert resp.status_code == 400


def test_skill_endpoint_rejects_all_unknown_skills():
    from src.main import app

    client = TestClient(app)
    resp = client.post(
        "/api/agents/skill/execute",
        json={"approvalNo": "AP2026042200001", "skills": ["nope-1", "nope-2"]},
    )
    assert resp.status_code == 400
    assert "可用的 skill" in resp.json()["detail"]


def test_skill_endpoint_without_llm():
    from src.main import app

    client = TestClient(app)
    resp = client.post(
        "/api/agents/skill/execute",
        json={
            "approvalNo": "AP2026042200001",
            "skills": ["customer-basic-review", "not-a-skill"],
        },
    )
    s = get_settings()
    if s.has_llm:
        assert resp.status_code in (200, 500)
    else:
        assert resp.status_code == 400


# ===== KV Cache 算力亲和 =====


def test_llm_client_config_declares_affinity_capability():
    from src.config import Settings
    from src.core.llm import create_llm_client_config

    enabled = create_llm_client_config(
        Settings(LLM_API_KEY="k", KV_CACHE_AFFINITY_ENABLED=True)
    )
    assert enabled.extensions.kv_cache.mode == "affinity"

    disabled = create_llm_client_config(
        Settings(LLM_API_KEY="k", KV_CACHE_AFFINITY_ENABLED=False)
    )
    assert disabled.extensions.kv_cache.mode == "none"


def test_kv_cache_runtime_singleton_lifecycle():
    import asyncio

    from src.config import Settings
    from src.core import kv_cache as kvc

    disabled = Settings(LLM_API_KEY="k", KV_CACHE_AFFINITY_ENABLED=False)
    assert kvc.get_kv_cache_runtime(disabled) is None

    enabled = Settings(LLM_API_KEY="k", KV_CACHE_AFFINITY_ENABLED=True)
    runtime = kvc.get_kv_cache_runtime(enabled)
    assert runtime is not None
    assert kvc.get_kv_cache_runtime(enabled) is runtime
    asyncio.run(kvc.close_kv_cache_runtime())
    recreated = kvc.get_kv_cache_runtime(enabled)
    assert recreated is not None and recreated is not runtime
    asyncio.run(kvc.close_kv_cache_runtime())


def test_kv_cache_runtime_disabled_without_llm_key():
    from src.config import Settings
    from src.core.kv_cache import get_kv_cache_runtime

    assert (
        get_kv_cache_runtime(Settings(LLM_API_KEY="", KV_CACHE_AFFINITY_ENABLED=True))
        is None
    )
