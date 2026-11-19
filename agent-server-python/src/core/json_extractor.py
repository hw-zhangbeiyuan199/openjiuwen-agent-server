from __future__ import annotations

import json
import re
from typing import Any

_FENCE_RE = re.compile(r"```(?:json)?\s*(.*?)```", re.DOTALL | re.IGNORECASE)


def extract_json_node(text: Any) -> Any:
    """从 LLM 文本中健壮提取 JSON 对象/数组（四级降级）。

    1. 去除 markdown 代码块 ```json ... ```
    2. json.loads 成功；若为数组取最后一个对象元素
    3. 文本中嵌有 {...} 或 [...] 子串再尝试解析
    4. 均失败则返回原文
    """
    if text is None:
        return None
    if isinstance(text, (dict, list)):
        return _unwrap_array(text)
    if not isinstance(text, str):
        text = str(text)

    candidates: list[str] = []
    cleaned = text.strip()

    m = _FENCE_RE.search(cleaned)
    if m:
        candidates.append(m.group(1).strip())
    candidates.append(cleaned)

    for cand in candidates:
        parsed = _try_parse(cand)
        if parsed is not None:
            return _unwrap_array(parsed)

    obj = _extract_substring(cleaned, r"\{", r"\}")
    if obj is not None:
        parsed = _try_parse(obj)
        if parsed is not None:
            return _unwrap_array(parsed)

    arr = _extract_substring(cleaned, r"\[", r"\]")
    if arr is not None:
        parsed = _try_parse(arr)
        if parsed is not None:
            return _unwrap_array(parsed)

    return text


def _try_parse(s: str) -> Any:
    try:
        return json.loads(s)
    except Exception:
        return None


def _unwrap_array(data: Any) -> Any:
    if isinstance(data, list) and data:
        last = data[-1]
        if isinstance(last, (dict, list)):
            return last
    return data


def _extract_substring(s: str, open_pat: str, close_pat: str) -> str | None:
    start = re.search(open_pat, s)
    if not start:
        return None
    end = s.rfind(close_pat.replace("\\", ""))
    if end == -1 or end < start.start():
        return None
    candidate = s[start.start(): end + 1]
    return candidate
