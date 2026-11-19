"""skill 批量执行接口压测脚本（独立可执行，不依赖 src 包，仅需 httpx）。

用法（先启动 agent 服务，压测时建议不带 --reload）：
    python scripts/skill_benchmark.py
    python scripts/skill_benchmark.py --iterations 20 --concurrency 5
    python scripts/skill_benchmark.py --base-url http://localhost:8082 --skills-per-request 2

对照 Java 版 SkillBatchLoadRunner 语义移植：
- 滑动窗口并发：asyncio.Semaphore + as_completed，提交完毕前在途恒为并发数（尾部自然收敛）
- 每请求唯一 approvalNo（LOAD-{序号:03d}-{uuid8}）；skills 顺序循环取用
- 校验 HTTP 200 + 响应 approvalNo 一致 + output.skills_bound 与提交集合等价
- 按完成顺序逐条输出；末尾汇总成功/失败、吞吐、平均/最小/最大 + P50/P95/P99
- 预检：/health 可达（2s 超时）+ skills 目录扫描（含 skill.md，不足 2 个退出）
- 退出码：预检失败或存在失败请求 → 1
"""

from __future__ import annotations

import argparse
import asyncio
import sys
import time
import uuid
from dataclasses import dataclass
from pathlib import Path
from statistics import mean

import httpx

DEFAULT_BASE_URL = "http://localhost:8082"
DEFAULT_ENDPOINT = "/api/agents/skill/execute"
REPO_ROOT = Path(__file__).resolve().parent.parent


@dataclass
class CallResult:
    seq: int
    approval_no: str
    skills: list[str]
    success: bool
    http_status: int
    bound: str
    elapsed_ms: int
    error: str | None = None


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="skill 批量执行接口压测脚本")
    parser.add_argument("--base-url", default=DEFAULT_BASE_URL, help="服务地址")
    parser.add_argument("--endpoint", default=DEFAULT_ENDPOINT, help="压测接口路径")
    parser.add_argument("--iterations", type=int, default=100, help="总请求数")
    parser.add_argument("--concurrency", type=int, default=30, help="并发窗口")
    parser.add_argument(
        "--skills-per-request", type=int, default=1, help="每请求 skill 数"
    )
    parser.add_argument(
        "--skills-dir",
        type=Path,
        default=REPO_ROOT / "resources" / "skills",
        help="skill 名称扫描目录",
    )
    parser.add_argument(
        "--timeout-seconds", type=int, default=3600, help="单次请求超时（秒）"
    )
    args = parser.parse_args()
    args.iterations = max(1, args.iterations)
    args.concurrency = max(1, args.concurrency)
    args.skills_per_request = max(1, args.skills_per_request)
    args.timeout_seconds = max(1, args.timeout_seconds)
    return args


def list_skill_names(skills_dir: Path) -> list[str]:
    names: list[str] = []
    if skills_dir.is_dir():
        for d in sorted(skills_dir.iterdir()):
            if not d.is_dir():
                continue
            if any(p.is_file() and p.name.lower() == "skill.md" for p in d.iterdir()):
                names.append(d.name)
    return names


def select_skills(skills: list[str], i: int, count: int) -> list[str]:
    return [skills[(i * count + j) % len(skills)] for j in range(count)]


def abbreviate(text: str, limit: int = 200) -> str:
    return text if len(text) <= limit else text[:limit] + "..."


def percentile(data: list[int], pct: float) -> int:
    ordered = sorted(data)
    if len(ordered) == 1:
        return ordered[0]
    rank = (len(ordered) - 1) * pct / 100.0
    low = int(rank)
    high = min(low + 1, len(ordered) - 1)
    frac = rank - low
    return int(ordered[low] + (ordered[high] - ordered[low]) * frac)


async def check_server_reachable(client: httpx.AsyncClient) -> bool:
    try:
        await client.get("/health", timeout=2.0)
        return True
    except Exception:
        return False


async def invoke_once(
    seq: int,
    client: httpx.AsyncClient,
    endpoint: str,
    approval_no: str,
    skills: list[str],
) -> CallResult:
    body = {"approvalNo": approval_no, "skills": skills}
    start = time.perf_counter()
    http_status = -1
    bound = "-"
    error: str | None = None
    success = False
    try:
        resp = await client.post(endpoint, json=body)
        elapsed_ms = int((time.perf_counter() - start) * 1000)
        http_status = resp.status_code
        success = http_status == 200
        if success:
            try:
                root = resp.json()
                resp_approval = root.get("approvalNo", "")
                bound_list = (root.get("output") or {}).get("skills_bound")
                if not isinstance(bound_list, list):
                    bound_list = []
                bound = str(bound_list)
                if resp_approval != approval_no:
                    success = False
                    error = f"响应 approvalNo 不一致: {resp_approval}"
                elif set(bound_list) != set(skills):
                    success = False
                    error = f"响应 skills_bound={bound_list}，期望={skills}"
            except Exception as exc:
                success = False
                error = f"响应解析失败: {exc}"
        else:
            error = f"HTTP {http_status}: {abbreviate(resp.text)}"
    except Exception as exc:
        elapsed_ms = int((time.perf_counter() - start) * 1000)
        error = f"{type(exc).__name__}: {exc}"
    return CallResult(
        seq, approval_no, skills, success, http_status, bound, elapsed_ms, error
    )


async def run_one(
    sem: asyncio.Semaphore,
    client: httpx.AsyncClient,
    endpoint: str,
    seq: int,
    approval_no: str,
    skills: list[str],
) -> CallResult:
    async with sem:
        return await invoke_once(seq, client, endpoint, approval_no, skills)


async def run(args: argparse.Namespace) -> int:
    base_url = args.base_url.rstrip("/")
    timeout = httpx.Timeout(float(args.timeout_seconds), connect=10.0)
    limits = httpx.Limits(
        max_connections=args.concurrency + 10,
        max_keepalive_connections=args.concurrency,
    )
    async with httpx.AsyncClient(
        base_url=base_url, timeout=timeout, limits=limits
    ) as client:
        if not await check_server_reachable(client):
            print(f"服务不可达: {base_url}，请先启动服务后再执行压测")
            return 1
        skills = list_skill_names(args.skills_dir)
        if len(skills) < 2:
            print(
                f"可用 skill 不足 2 个（skills 目录={args.skills_dir.resolve()}）: {skills}"
            )
            return 1
        skills_count = min(args.skills_per_request, len(skills))
        if skills_count < args.skills_per_request:
            print(
                f"提示: 每请求 skill 数 {args.skills_per_request} 超出可用数，封顶为 {skills_count}"
            )
        print(f"压测目标: {base_url}{args.endpoint}")
        print(f"可用 skill ({len(skills)}): {skills}")
        print(
            f"总请求: {args.iterations}，并发数: {args.concurrency}，"
            f"每请求 skill 数: {skills_count}，单次请求超时: {args.timeout_seconds}s"
        )
        print()

        sem = asyncio.Semaphore(args.concurrency)
        tasks = [
            asyncio.create_task(
                run_one(
                    sem,
                    client,
                    args.endpoint,
                    i + 1,
                    f"LOAD-{i + 1:03d}-{uuid.uuid4().hex[:8]}",
                    select_skills(skills, i, skills_count),
                )
            )
            for i in range(args.iterations)
        ]

        total_start = time.perf_counter()
        elapsed_list: list[int] = []
        failures = 0
        for fut in asyncio.as_completed(tasks):
            result = await fut
            elapsed_list.append(result.elapsed_ms)
            if not result.success:
                failures += 1
            err = "" if result.success else f"  <- 失败: {result.error}"
            print(
                f"[{result.seq}/{args.iterations}] approvalNo={result.approval_no} "
                f"skills={result.skills} HTTP={result.http_status} bound={result.bound} "
                f"耗时(ms)={result.elapsed_ms}{err}"
            )
        total_elapsed_ms = int((time.perf_counter() - total_start) * 1000)

        print()
        print("===== 压测汇总 =====")
        print(f"成功: {args.iterations - failures} / 失败: {failures}")
        if elapsed_list:
            print(
                f"总耗时: {total_elapsed_ms}ms  "
                f"吞吐量: {args.iterations / (total_elapsed_ms / 1000.0):.2f} 请求/秒  "
                f"平均: {mean(elapsed_list):.0f}ms  最小: {min(elapsed_list)}ms  "
                f"最大: {max(elapsed_list)}ms"
            )
            if len(elapsed_list) >= 2:
                print(
                    f"延迟分位: P50={percentile(elapsed_list, 50)}ms  "
                    f"P95={percentile(elapsed_list, 95)}ms  "
                    f"P99={percentile(elapsed_list, 99)}ms"
                )
        return 1 if failures else 0


def main() -> None:
    args = parse_args()
    sys.exit(asyncio.run(run(args)))


if __name__ == "__main__":
    main()
