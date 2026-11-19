package com.jiuwen.credit.workflow;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.workflow.WorkflowComponent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 汇聚节点：等待全部子智能体完成后，从 shared dict 聚合 L2 结果（对齐 Python 版 AggregatorComponent）。
 *
 * <p>注册时须设置 wait_for_all=true（barrier 语义：所有前驱完成才执行一次）。
 * 多上游 inputs_schema 引用不可靠（Python 版实测），故沿用 shared dict 聚合。</p>
 */
public class AggregatorComponent extends WorkflowComponent<Object, Object> {

    private final Map<String, Object> shared;
    private final List<String> keys;

    public AggregatorComponent(Map<String, Object> shared, List<String> keys) {
        this.shared = shared;
        this.keys = keys == null ? List.of() : keys;
    }

    @Override
    public Object invoke(Object inputs, BaseSession session, ModelContext context) {
        List<Map<String, Object>> subAgents = new ArrayList<>();
        for (String k : keys) {
            Object meta = shared.get(k);
            if (meta instanceof Map<?, ?> metaMap) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) metaMap;
                subAgents.add(typed);
            } else {
                subAgents.add(Map.of("sub_agent", k, "status", "missing"));
            }
        }
        long completed = subAgents.stream().filter(m -> "completed".equals(m.get("status"))).count();
        long skipped = subAgents.stream().filter(m -> "skipped".equals(m.get("status"))).count();
        String summary = "共 " + subAgents.size() + " 个子智能体：" + completed + " 完成，" + skipped + " 跳过";

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sub_agents", subAgents);
        result.put("summary", summary);
        return result;
    }
}
