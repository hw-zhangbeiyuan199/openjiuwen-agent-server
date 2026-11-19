package com.jiuwen.credit.workflow;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.BaseSession;
import com.openjiuwen.core.workflow.WorkflowComponent;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 数据预热节点：校验审批单号、透传（对齐 Python 版 DataPrefetchComponent）。
 *
 * <p>mock 数据由 get_data_by_topics 按需读取，这里仅做校验与透传。</p>
 */
public class DataPrefetchComponent extends WorkflowComponent<Object, Object> {

    @Override
    public Object invoke(Object inputs, BaseSession session, ModelContext context) {
        Map<String, Object> inputMap = asMap(inputs);
        String approvalNo = str(inputMap.get("approvalNo"));
        String task = str(inputMap.get("task"));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("approvalNo", approvalNo);
        result.put("task", task);
        if (approvalNo.isBlank()) {
            result.put("warning", "approvalNo 为空");
        }
        return result;
    }

    static Map<String, Object> asMap(Object inputs) {
        if (inputs instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> result = (Map<String, Object>) map;
            return result;
        }
        return Map.of();
    }

    static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
