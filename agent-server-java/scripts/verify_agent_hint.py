"""AgentHint（KV Cache 亲和调度 agent_hint 协议）验证脚本（独立可执行，纯标准库）。

Java 版仅一个全局配置 agent-hint.enabled（src/main/resources/application.yml，或 JVM 参数
-Dagent-hint.enabled=true），经 AgentBuilderFactory/LlmConfigFactory 统一构建链同时控制两级
开关，作用于全部智能体与三个执行接口（workflow / skills / batch）：
- client 级：provider=AscendAffinity 且 extensions.kv_cache.mode=affinity（LlmConfigFactory）
- agent 级：ReActAgentConfig.enableKvCacheAffinity=true（AgentBuilderFactory）
两级开关在框架 KVCacheModelCallHook 中求“与”，任一关闭则请求体不出现 agent_hint 字段。

验证链路（对照 core/AgentSessions.java）：
1. HTTP 验证：POST /api/agents/survey/skills/batch/execute 正常返回（HTTP 200 + 各 skill
   status=completed），证明 AgentHint 开启不影响业务主流程
2. 日志验证（核心）：每个 skill 会话结束打印 INFO 日志（logger=com.jiuwen.credit.core.AgentSessions）：
   KV cache 释放结果: sessionId=<approvalNo>, cacheId=<uuid>, released=true, 耗时=xxms
   - released=true  → agent_hint 链路 + 网关侧 evict 均生效（本会话发生过模型推理且缓存已驱逐）
   - released=false → 本会话无 KV 绑定（未推理）/已释放过（幂等）/evict 失败或超时（框架另记 warn）
   - AgentHint 关闭（runtime=null）时该日志完全不出现（请求体也不携带 agent_hint）
3. 网关侧人工确认（脚本无法代验）：抓包/网关日志看请求体顶层
   {"agent_hint":{"session_id":...,"parent_session_id":...}}（同一会话多轮推理稳定、
   跨会话不同；sessionId 本身保持审批单号供 get_data_by_topics 取数路由）
4. 单测兜底（无需网关/LLM）：
   mvn test "-Dtest=AgentSessionsTest"                          # env 注入/runtime/释放幂等
   mvn test "-Dtest=SkillRegistrationAgentHintDiagnosticTest"   # AgentHint 开启下 skill 注册诊断

控制台日志留档（默认日志打控制台，本脚本扫文件需先重定向启动）：
   cmd:   mvn spring-boot:run > logs\\run\\agent-hint-verify.log 2>&1
          java -Dfile.encoding=UTF-8 -jar target\\jiwen-java-guangfa-0.1.0.jar > logs\\run\\agent-hint-verify.log 2>&1
   PS:    mvn spring-boot:run *> logs\\run\\agent-hint-verify.log

用法（先启动服务）：
    python scripts/verify_agent_hint.py
    python scripts/verify_agent_hint.py --skills guarantee-review
    python scripts/verify_agent_hint.py --log-file logs/run/agent-hint-verify.log --strict-log

退出码：HTTP/业务断言失败，或（--strict-log 时）未发现 released=true → 1。
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time
import uuid
from pathlib import Path
from urllib import error as urlerror
from urllib import request as urlrequest

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_BASE_URL = "http://localhost:8080"
DEFAULT_SKILL = "guarantee-review"
DEFAULT_TASK = "担保信息调查"
LOG_TAIL_BYTES = 262_144
TRUTHY = {"1", "true", "yes", "on"}

# 全 ASCII 模式（规避 Windows 控制台 GBK 重定向导致中文乱码无法匹配）
RELEASE_RE = re.compile(
    r"sessionId=(?P<sid>[^,]+), cacheId=(?P<cid>[^,]+), released=(?P<released>\w+)"
)
TOP_KEY_RE = re.compile(r"^([A-Za-z][\w-]*):\s*(#.*)?$")
ENABLED_RE = re.compile(r"^\s+enabled:\s*(\S+)")


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="AgentHint（KV Cache 亲和）验证脚本（Java 版）"
    )
    parser.add_argument("--base-url", default=DEFAULT_BASE_URL, help="服务地址")
    parser.add_argument(
        "--skills",
        nargs="+",
        default=[DEFAULT_SKILL],
        help="skill 清单（batch 接口任选 13 个）",
    )
    parser.add_argument(
        "--approval-no",
        default=None,
        help="审批单号（默认 KVC-VERIFY-<uuid8>，亦即日志中 sessionId，便于精确 grep）",
    )
    parser.add_argument(
        "--task", default=DEFAULT_TASK, help="调查任务描述（嵌入 query，不影响路由）"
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
        help="服务端日志留档文件（默认自动探测 logs/run 下最新 .log）",
    )
    parser.add_argument(
        "--strict-log", action="store_true", help="日志断言失败时计为脚本失败"
    )
    args = parser.parse_args()
    args.approval_no = args.approval_no or f"KVC-VERIFY-{uuid.uuid4().hex[:8]}"
    return args


def detect_expected_enabled() -> tuple[bool, str]:
    """预测服务端开关：环境变量优先，其次 application.yml 的 agent-hint.enabled。"""
    for var in ("AGENTHINT_ENABLED", "AGENT_HINT_ENABLED"):
        val = os.environ.get(var)
        if val is not None:
            return val.strip().lower() in TRUTHY, f"环境变量 {var}"
    yml = REPO_ROOT / "src" / "main" / "resources" / "application.yml"
    if yml.is_file():
        section: str | None = None
        for raw in yml.read_text(encoding="utf-8", errors="ignore").splitlines():
            line = raw.rstrip()
            top = TOP_KEY_RE.match(line)
            if top:
                section = top.group(1)
                continue
            if section == "agent-hint":
                m = ENABLED_RE.match(line)
                if m:
                    return m.group(
                        1
                    ).lower() in TRUTHY, "application.yml agent-hint.enabled"
    return False, "默认值（未配置）"


def available_skills() -> list[str]:
    d = REPO_ROOT / "resources" / "skills"
    if not d.is_dir():
        return []
    return sorted(
        p.name for p in d.iterdir() if p.is_dir() and not p.name.startswith(".")
    )


def autodetect_log_file() -> Path | None:
    log_dir = REPO_ROOT / "logs"
    if not log_dir.is_dir():
        return None
    candidates = [p for p in log_dir.rglob("*.log") if p.is_file()]
    if not candidates:
        return None
    return max(candidates, key=lambda p: p.stat().st_mtime)


def http_json(
    method: str, url: str, payload: dict | None, timeout: float
) -> tuple[int, str]:
    data = None
    headers = {}
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        headers["Content-Type"] = "application/json; charset=utf-8"
    req = urlrequest.Request(url, data=data, headers=headers, method=method)
    try:
        with urlrequest.urlopen(req, timeout=timeout) as resp:
            return resp.status, resp.read().decode("utf-8", errors="ignore")
    except urlerror.HTTPError as e:
        try:
            body = e.read().decode("utf-8", errors="ignore")
        except Exception:
            body = ""
        return e.code, body


def preflight(base_url: str) -> None:
    try:
        status, _ = http_json("GET", f"{base_url}/health", None, 2.0)
        if status != 200:
            raise RuntimeError(f"HTTP {status}")
    except Exception as e:
        print(f"[预检失败] /health 不可达（{base_url}）：{e}")
        print("请先启动服务：mvn spring-boot:run（Windows 带 -Dfile.encoding=UTF-8）")
        sys.exit(1)


def call_batch_execute(
    base_url: str, approval_no: str, task: str, skills: list[str], timeout_s: int
) -> dict:
    url = f"{base_url}/api/agents/survey/skills/batch/execute"
    payload = {"approvalNo": approval_no, "task": task, "skills": skills}
    start = time.perf_counter()
    try:
        status, body = http_json("POST", url, payload, timeout_s)
    except Exception as e:
        return {"ok": False, "elapsed_ms": 0, "error": f"请求异常: {e}"}
    elapsed_ms = int((time.perf_counter() - start) * 1000)
    if status != 200:
        hint = (
            f"（可用 skill：{available_skills()[:10]}…）" if available_skills() else ""
        )
        return {
            "ok": False,
            "elapsed_ms": elapsed_ms,
            "error": f"HTTP {status}{hint}: {body[:200]}",
        }
    try:
        data = json.loads(body)
    except json.JSONDecodeError:
        return {
            "ok": False,
            "elapsed_ms": elapsed_ms,
            "error": f"响应非 JSON: {body[:200]}",
        }
    output = data.get("output") if isinstance(data, dict) else {}
    rows = (output or {}).get("skills") or []
    completed = [
        r.get("skill_name")
        for r in rows
        if isinstance(r, dict) and r.get("status") == "completed"
    ]
    bad_rows = [
        r
        for r in rows
        if isinstance(r, dict) and r.get("status") in ("not_found", "error")
    ]
    return {
        "ok": True,
        "elapsed_ms": elapsed_ms,
        "approval_no": data.get("approvalNo"),
        "completed": completed,
        "bad_rows": bad_rows,
        "summary": (output or {}).get("summary"),
    }


def scan_log(path: Path, sid: str, attempts: int = 5) -> list[dict] | None:
    """扫描日志尾部释放记录（按 sessionId 过滤）。返回 None=文件不存在；空列表=未匹配。

    释放日志在 HTTP 响应返回前已写入，正常应立即可见；带 1s 重试兜底 flush 延迟。
    """
    for attempt in range(attempts):
        if not path.is_file():
            if attempt == attempts - 1:
                return None
            time.sleep(1.0)
            continue
        with path.open("rb") as f:
            f.seek(0, 2)
            size = f.tell()
            f.seek(max(0, size - LOG_TAIL_BYTES))
            text = f.read().decode("utf-8", errors="ignore")
        matched = [
            m.groupdict() for m in RELEASE_RE.finditer(text) if m.group("sid") == sid
        ]
        if matched:
            return matched
        time.sleep(1.0)
    return []


def main() -> int:
    for stream in (sys.stdout, sys.stderr):
        try:
            stream.reconfigure(encoding="utf-8")
        except Exception:
            pass
    args = parse_args()
    print("===== AgentHint（KV Cache 亲和）验证 — Java 版 =====")
    expected, source = detect_expected_enabled()
    print(f"开关预测: enabled={expected}（来源：{source}；权威判定以日志为准）")
    print(
        f"目标: {args.base_url}/api/agents/survey/skills/batch/execute  "
        f"approvalNo={args.approval_no}  skills={args.skills}"
    )
    preflight(args.base_url)

    r = call_batch_execute(
        args.base_url, args.approval_no, args.task, args.skills, args.timeout_seconds
    )
    failures: list[str] = []
    warnings: list[str] = []

    if not r["ok"]:
        print(f"[请求] 失败: {r['error']}")
        failures.append(f"batch 接口请求失败: {r['error']}")
    else:
        print(
            f"[请求] HTTP=200 耗时(ms)={r['elapsed_ms']} completed={len(r['completed'])} "
            f"summary={r['summary']}"
        )
        if not r["completed"]:
            failures.append(f"无 completed skill（响应 skills={r.get('bad_rows')}）")
        for bad in r["bad_rows"]:
            failures.append(f"skill 执行异常: {bad}")

    log_path = args.log_file or autodetect_log_file()
    log_verdict = "SKIP"
    matched: list[dict] | None = None
    if log_path is None:
        print(
            "[日志] 未找到日志文件（默认扫控制台无法自动读取），跳过日志断言。\n"
            "      留档方式：mvn spring-boot:run > logs/run/agent-hint-verify.log 2>&1 后"
            "用 --log-file 指定；\n"
            f"      或直接在控制台 grep: sessionId={args.approval_no} 且 released=true"
        )
    else:
        matched = scan_log(log_path, args.approval_no)
        if matched is None:
            print(f"[日志] {log_path} 不存在，跳过日志断言")
        else:
            released_true = sum(1 for m in matched if m["released"].lower() in TRUTHY)
            print(
                f"[日志] {log_path}: 匹配 sessionId={args.approval_no} 的释放记录 "
                f"{len(matched)} 条（released=True ×{released_true}）"
            )
            for m in matched:
                print(f"      cacheId={m['cid']} released={m['released']}")
            if expected:
                if released_true:
                    log_verdict = "PASS"
                elif matched:
                    msg = "存在释放记录但 released 均非 true（无 KV 绑定/幂等/evict 失败，查服务端 warn 日志）"
                    warnings.append(msg)
                    log_verdict = "WARN"
                else:
                    warnings.append(
                        f"未发现 sessionId={args.approval_no} 的释放日志——AgentHint 可能未开启，"
                        "或日志未捕获本次运行"
                    )
                    log_verdict = "WARN"
            else:
                if matched:
                    warnings.append("开关预测为关闭但发现释放日志（服务端实际开启？）")
                    log_verdict = "WARN"
                else:
                    log_verdict = "PASS（关闭态无释放日志，符合预期）"

    if warnings and args.strict_log and log_verdict == "WARN":
        failures.extend(warnings)

    print("\n===== AgentHint 验证汇总 =====")
    print(f"开关预测({source}): enabled={expected}")
    print(f"业务断言: {'PASS' if r['ok'] and r.get('completed') else 'FAIL'}")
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
        "     同一会话多轮推理 session_id 稳定、跨会话不同；sessionId 保持审批单号（取数路由不受影响）\n"
        "  2. 单测兜底（无需网关/LLM）：\n"
        '     mvn test "-Dtest=AgentSessionsTest"\n'
        '     mvn test "-Dtest=SkillRegistrationAgentHintDiagnosticTest"\n'
        "  3. 对照组：application.yml 改 agent-hint.enabled=false 重启后重跑，\n"
        '     应无任何 "KV cache 释放结果" 日志，且请求体不出现 agent_hint 字段'
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
