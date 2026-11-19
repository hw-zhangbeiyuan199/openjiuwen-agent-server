package com.jiuwen.credit.core;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从 LLM 输出文本中健壮提取 JSON 对象/数组（四级降级，对齐 Python 版 json_extractor）。
 *
 * <ol>
 *   <li>去除 markdown 代码块 ```json ... ```</li>
 *   <li>直接解析；若为数组取最后一个对象/数组元素</li>
 *   <li>文本中嵌有 {...} 或 [...] 子串再尝试解析</li>
 *   <li>均失败则返回原文</li>
 * </ol>
 */
public final class JsonExtractor {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Pattern FENCE_RE =
            Pattern.compile("```(?:json)?\\s*(.*?)```", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);

    private JsonExtractor() {
    }

    public static Object extractJsonNode(Object text) {
        if (text == null) {
            return null;
        }
        if (text instanceof Map<?, ?> || text instanceof List<?>) {
            return unwrapArray(text);
        }
        String str = text instanceof String s ? s : String.valueOf(text);
        String cleaned = str.strip();

        // 1) fenced candidate + 2) full-text candidate
        Object parsed = null;
        Matcher matcher = FENCE_RE.matcher(cleaned);
        if (matcher.find()) {
            parsed = tryParse(matcher.group(1).strip());
            if (parsed != null) {
                return unwrapArray(parsed);
            }
        }
        parsed = tryParse(cleaned);
        if (parsed != null) {
            return unwrapArray(parsed);
        }

        // 3) embedded substring
        Object node = extractAndParse(cleaned, '{', '}');
        if (node != null) {
            return node;
        }
        node = extractAndParse(cleaned, '[', ']');
        if (node != null) {
            return node;
        }

        // 4) 原文
        return str;
    }

    public static Object tryParse(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            Object value = MAPPER.readValue(s, Object.class);
            // json.loads("null") -> None 视为失败，与 Python 行为一致
            return value == null ? null : value;
        } catch (Exception e) {
            return null;
        }
    }

    private static Object extractAndParse(String s, char open, char close) {
        int start = s.indexOf(open);
        if (start < 0) {
            return null;
        }
        int end = s.lastIndexOf(close);
        if (end < 0 || end < start) {
            return null;
        }
        Object parsed = tryParse(s.substring(start, end + 1));
        if (parsed == null) {
            return null;
        }
        Object unwrapped = unwrapArray(parsed);
        return unwrapped instanceof Map<?, ?> || unwrapped instanceof List<?> ? unwrapped : null;
    }

    private static Object unwrapArray(Object data) {
        if (data instanceof List<?> list && !list.isEmpty()) {
            Object last = list.get(list.size() - 1);
            if (last instanceof Map<?, ?> || last instanceof List<?>) {
                return last;
            }
        }
        return data;
    }
}
