"""AgentHint（昇腾 KV Cache 算力亲和）验证脚本（独立可执行，不依赖 src 包，仅需 httpx）。

验证对象：POST /api/agents/skill/execute —— 全服务唯一接入 KV cache 亲和的入口
（src/services/skill_agent_service.py；survey/review 接口不创建缓存会话）。

生效条件（双级开关在框架 KVCacheModelCallHook 中求“与”，任一关闭则请求体不出现 agent_hint）：
- client 级：.env KV_CACHE_AFFINITY_ENABLED=true → ModelClientConfig.extensions={"kv_cache":{"mode":"affinity"}}（src/core/llm.py）
- agent 级：build_react_agent(enable_kv_cache_affinity=True) → ReActAgentConfig.kv_cache_affinity_config（src/core/agent_builder.py）

脚本自动校验：
1. 预检 /health（2s）；读取 .env/环境变量预测开关状态（预测仅供参考，权威判定以响应为准）
2. 同一 approvalNo 连发 N 次请求（默认 2；真实 ReAct 多轮 LLM 调用，单次分钟级，请耐心等待）
3. 响应断言：HTTP 200 + output.kv_cache.enabled 与预测一致；开启时 session_id 为合法
   UUID 且 N 次互不相同（uuid 与 approvalNo 解耦，请求级隔离，并发安全）
4. 日志断言（--log-file，默认探测仓库根 server.log）：开启时每次请求 created→released
   成对出现且 released=True；released=False 为 fail-open（网关不可达/无亲和插件/动作超时），
   默认仅告警，--strict-log 时计为失败

网关侧人工确认（脚本无法代验）：
- 抓包（mitmproxy/tcpdump）或网关日志：请求体顶层 {"agent_hint":{"session_id":...,
  "parent_session_id":...}}；同一请求多轮推理 session_id 稳定、跨请求不同、
  parent_session_id 与 session_id 相同（自指根缓存会话）
- 对照组：关闭 KV_CACHE_AFFINITY_ENABLED 并重启服务后再跑本脚本，应得
  enabled=False/session_id=null，且请求体完全不出现 agent_hint 字段

用法（先启动服务：python -m uvicorn src.main:app --port 8082；改 .env 后需重启生效）：
    python scripts/verify_agent_hint.py
    python scripts/verify_agent_hint.py --skills customer-basic-review --requests 2
    python scripts/verify_agent_hint.py --log-file server.log --strict-log

退出码：任一关键检查失败（或 --strict-log 下日志断言失败）→ 1。
"""

from __future__ import annotations

import argparse
import os
import re
import sys
import time
import uuid
from pathlib import Path

try:
    import httpx
except ImportError:
    print("缺少 httpx，请先安装：pip install httpx", file=sys.stderr)
    sys.exit(1)

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_BASE_URL = "http://localhost:8082"
DEFAULT_SKILL = "customer-basic-review"
DEFAULT_APPROVAL_NO = "AP2026042200001"
LOG_TAIL_BYTES = 262_144
TRUTHY = {"1", "true", "yes", "on"}

KVC_CREATED_RE = re.compile(
    r"\[SkillAgent KVC\] cache session created: approval_no=(?P<no>\S+) "
    r"session_id=(?P<sid>\S+) skills=(?P<skills>.*)"
)
KVC_RELEASED_RE = re.compile(
    r"\[SkillAgent KVC\] cache session released: session_id=(?P<sid>\S+) "
    r"released=(?P<released>\S+)"
)
KVC_FAILED_RE = re.compile(
    r"\[SkillAgent KVC\] cache evict failed or skipped: session_id=(?P<sid>\S+)"
)


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="AgentHint（KV Cache 亲和）验证脚本")
    parser.add_argument("--base-url", default=DEFAULT_BASE_URL, help="服务地址")
    parser.add_argument(
        "--skills", nargs="+", default=[DEFAULT_SKILL], help="每请求 skill 清单"
    )
    parser.add_argument(
        "--requests",
        type=int,
        default=2,
        help="请求次数（≥2 才做 session_id 唯一性断言）",
    )
    parser.add_argument(
        "--approval-no",
        default=DEFAULT_APPROVAL_NO,
        help="审批单号（多次请求共用，用于验证 kv session 与其解耦）",
    )
    parser.add_argument(
        "--timeout-seconds",
        type=int,
        default=3600,
        help="单请求超时（秒），须大于服务端执行时长",
    )
    parser.add_argument(
        "--log-file",
        type=Path,
        default=None,
        help="服务端日志文件（默认探测仓库根 server.log）",
    )
    parser.add_argument(
        "--strict-log", action="store_true", help="日志断言失败时计为脚本失败"
    )
    args = parser.parse_args()
    args.requests = max(1, args.requests)
    return args


def detect_expected_enabled() -> tuple[bool, str]:
    """预测服务端开关状态：环境变量优先，其次 .env；均未配置按默认 False。"""
    val = os.environ.get("KV_CACHE_AFFINITY_ENABLED")
    if val is not None:
        return val.strip().lower() in TRUTHY, "环境变量 KV_CACHE_AFFINITY_ENABLED"
    env_path = REPO_ROOT / ".env"
    if env_path.is_file():
        for raw in env_path.read_text(encoding="utf-8", errors="ignore").splitlines():
            line = raw.strip()
            if line.startswith("#") or "=" not in line:
                continue
            key, value = (part.strip() for part in line.split("=", 1))
            if key.upper() == "KV_CACHE_AFFINITY_ENABLED":
                return value.lower() in TRUTHY, ".env KV_CACHE_AFFINITY_ENABLED"
    return False, "默认值（未配置）"


def available_skills() -> list[str]:
    d = REPO_ROOT / "resources" / "skills"
    if not d.is_dir():
        return []
    return sorted(
        p.name for p in d.iterdir() if p.is_dir() and not p.name.startswith(".")
    )


def preflight(base_url: str) -> None:
    try:
        resp = httpx.get(f"{base_url}/health", timeout=2.0)
        resp.raise_for_status()
    except Exception as e:
        print(f"[预检失败] /health 不可达（{base_url}）：{e}")
        print("请先启动服务：python -m uvicorn src.main:app --port 8082")
        sys.exit(1)


def call_skill_execute(
    base_url: str, approval_no: str, skills: list[str], timeout_s: int
) -> dict:
    start = time.perf_counter()
    try:
        resp = httpx.post(
            f"{base_url}/api/agents/skill/execute",
            json={"approvalNo": approval_no, "skills": skills},
            timeout=httpx.Timeout(timeout_s, connect=10.0),
        )
    except Exception as e:
        return {"ok": False, "elapsed_ms": 0, "error": f"请求异常: {e}"}
    elapsed_ms = int((time.perf_counter() - start) * 1000)
    if resp.status_code != 400:
        if resp.status_code != 200:
            return {
                "ok": False,
                "elapsed_ms": elapsed_ms,
                "error": f"HTTP {resp.status_code}: {resp.text[:200]}",
            }
    else:
        hint = (
            f"（可用 skill：{available_skills()[:10]}…）" if available_skills() else ""
        )
        return {
            "ok": False,
            "elapsed_ms": elapsed_ms,
            "error": f"HTTP 400（skill 名不合法或 LLM 未配置）{hint}: {resp.text[:200]}",
        }
    try:
        data = resp.json()
    except Exception:
        return {
            "ok": False,
            "elapsed_ms": elapsed_ms,
            "error": f"响应非 JSON: {resp.text[:200]}",
        }
    output = data.get("output") if isinstance(data, dict) else None
    kv = (output or {}).get("kv_cache") or {}
    return {
        "ok": True,
        "elapsed_ms": elapsed_ms,
        "approval_no": data.get("approvalNo"),
        "skills_bound": (output or {}).get("skills_bound"),
        "kv_enabled": kv.get("enabled"),
        "kv_session_id": kv.get("session_id"),
    }


def scan_log(path: Path, sids: list) -> dict | None:
    """扫描日志尾部 KVC 行；按观测到的 session_id 过滤。文件不存在返回 None。"""
    if not path.is_file():
        return None
    with path.open("rb") as f:
        f.seek(0, 2)
        size = f.tell()
        f.seek(max(0, size - LOG_TAIL_BYTES))
        text = f.read().decode("utf-8", errors="ignore")
    report: dict[str, int] = {
        "created": 0,
        "released_true": 0,
        "released_false": 0,
        "failed": 0,
        "kvc_lines_total": 0,
    }
    for m in KVC_CREATED_RE.finditer(text):
        report["kvc_lines_total"] += 1
        if m.group("sid") in sids:
            report["created"] += 1
    for m in KVC_RELEASED_RE.finditer(text):
        report["kvc_lines_total"] += 1
        if m.group("sid") in sids:
            if str(m.group("released")).lower() in TRUTHY:
                report["released_true"] += 1
            else:
                report["released_false"] += 1
    for m in KVC_FAILED_RE.finditer(text):
        report["kvc_lines_total"] += 1
        if m.group("sid") in sids:
            report["failed"] += 1
    return report


def main() -> int:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8")
        except Exception:
            pass
    args = parse_args()
    print("===== AgentHint（KV Cache 算力亲和）验证 =====")
    expected, source = detect_expected_enabled()
    print(f"开关预测: enabled={expected}（来源：{source}；权威判定以响应为准）")
    print(
        f"目标: {args.base_url}/api/agents/skill/execute  "
        f"approvalNo={args.approval_no}  skills={args.skills}  requests={args.requests}"
    )
    preflight(args.base_url)

    results: list[dict] = []
    for i in range(1, args.requests + 1):
        r = call_skill_execute(
            args.base_url, args.approval_no, args.skills, args.timeout_seconds
        )
        results.append(r)
        if r["ok"]:
            print(
                f"[{i}/{args.requests}] HTTP=200 enabled={r['kv_enabled']} "
                f"session_id={r['kv_session_id']} skills_bound={r['skills_bound']} "
                f"耗时(ms)={r['elapsed_ms']}"
            )
        else:
            print(f"[{i}/{args.requests}] 失败: {r['error']}")

    failures: list[str] = []
    warnings: list[str] = []
    all_ok = all(r["ok"] for r in results)

    if not all_ok:
        first_bad = next(r for r in results if not r["ok"])
        failures.append(
            f"{sum(1 for r in results if not r['ok'])}/{len(results)} 请求失败（首因：{first_bad['error']}）"
        )
    else:
        enabled_values = {r["kv_enabled"] for r in results}
        if len(enabled_values) != 1 or None in enabled_values:
            failures.append(
                f"响应 output.kv_cache.enabled 缺失或不一致: {enabled_values}"
            )
        else:
            actual = next(iter(enabled_values))
            if actual is not expected:
                failures.append(
                    f"响应 kv_cache.enabled={actual} 与预测 {expected} 不一致"
                    "（.env 修改后服务是否重启？环境变量是否覆盖？）"
                )
            if actual is True:
                for i, r in enumerate(results, 1):
                    try:
                        uuid.UUID(str(r["kv_session_id"]))
                    except (ValueError, AttributeError, TypeError):
                        failures.append(
                            f"第 {i} 次请求 session_id 非法: {r['kv_session_id']!r}"
                        )
                sids = [r["kv_session_id"] for r in results]
                if args.requests >= 2 and len(set(map(str, sids))) != len(sids):
                    failures.append(f"session_id 跨请求重复（请求级隔离失效）: {sids}")

    log_path = args.log_file or (REPO_ROOT / "server.log")
    sids = [r.get("kv_session_id") for r in results if r.get("kv_session_id")]
    log_report = scan_log(log_path, sids)
    log_verdict = "SKIP"
    if log_report is None:
        print(
            f"[日志] {log_path} 不存在，跳过日志断言（可用 --log-file 指定服务端日志留档）"
        )
    else:
        print(
            f"[日志] {log_path}: 本次 created={log_report['created']} "
            f"released(True)={log_report['released_true']} "
            f"released(False)={log_report['released_false']} failed={log_report['failed']}"
        )
        if expected and all_ok:
            if log_report["kvc_lines_total"] == 0:
                warnings.append(
                    "日志中无任何 KVC 行——文件可能未捕获本次运行（服务需重定向启动才写文件）"
                )
                log_verdict = "WARN"
            elif log_report["released_true"] < args.requests:
                msg = (
                    f"released=True 共 {log_report['released_true']} 次 < 请求次数 {args.requests}"
                    "（evict 失败/无绑定为 fail-open，可查服务端 warn 日志）"
                )
                warnings.append(msg)
                log_verdict = "WARN"
            else:
                log_verdict = "PASS"
            if log_report["failed"]:
                warnings.append(
                    f"日志出现 {log_report['failed']} 条 cache evict failed/skipped 警告"
                )
        elif not expected:
            if log_report["kvc_lines_total"]:
                warnings.append(
                    f"开关预测为关闭但日志尾部存在 {log_report['kvc_lines_total']} 条 KVC 行"
                    "（可能为历史运行残留，或服务端实际开启）"
                )
                log_verdict = "WARN"
            else:
                log_verdict = "PASS（关闭态无 KVC 日志，符合预期）"

    if warnings and args.strict_log and log_verdict == "WARN":
        failures.extend(warnings)

    print("\n===== AgentHint 验证汇总 =====")
    print(f"开关预测({source}): enabled={expected}")
    if all_ok:
        print(f"响应 kv_cache.enabled: {results[0]['kv_enabled'] if results else '?'}")
        print(f"session_id 样例: {[r.get('kv_session_id') for r in results]}")
    print(f"日志断言: {log_verdict}")
    if warnings:
        for w in warnings:
            print(f"[警告] {w}")
    if failures:
        for f in failures:
            print(f"[失败] {f}")
        print("结论: 存在失败项，退出码 1")
        return 1
    print("结论: 全部通过，退出码 0")
    print(
        "\n后续人工确认（脚本无法代验）：\n"
        '  1. 网关侧抓包/日志：请求体顶层应含 {"agent_hint":{"session_id":...,"parent_session_id":...}}；\n'
        "     同一请求多轮推理 session_id 稳定、跨请求不同、parent_session_id 与 session_id 相同\n"
        "  2. 对照组：关闭 KV_CACHE_AFFINITY_ENABLED 并重启服务后再跑本脚本，\n"
        "     应得 enabled=False 且日志无 KVC 行、请求体不出现 agent_hint 字段"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
