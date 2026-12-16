package com.gogo.travel.agent;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Strict output validation shared by the live eval and deterministic parser tests. */
final class QueryRewritingOutputParser {

    private QueryRewritingOutputParser() { }

    static ParsedOutput parse(String raw) {
        List<String> errors = new ArrayList<>();
        JSONObject json = null;
        boolean structureValid = false;
        String candidate = raw == null ? "" : raw.trim();
        if (candidate.startsWith("```")) {
            int firstLineEnd = candidate.indexOf('\n');
            int closingFence = candidate.lastIndexOf("```");
            if (firstLineEnd > 0 && closingFence > firstLineEnd
                    && candidate.substring(0, firstLineEnd).trim().equalsIgnoreCase("```json")) {
                candidate = candidate.substring(firstLineEnd + 1, closingFence).trim();
                if (!candidate.startsWith("{") || !candidate.endsWith("}") || candidate.contains("```")) {
                    errors.add("JSON 代码围栏内容格式无效");
                }
            } else {
                int start = candidate.indexOf('{');
                int end = candidate.lastIndexOf('}');
                if (start >= 0 && end > start) candidate = candidate.substring(start, end + 1);
                errors.add("输出代码围栏必须使用 ```json 格式");
            }
        }
        try {
            json = JSON.parseObject(candidate);
            if (json == null) errors.add("输出不是 JSON 对象");
        } catch (Exception e) {
            errors.add("JSON 格式无效");
        }
        if (json != null) {
            if (json.getBoolean("related") == null) errors.add("缺少布尔字段 related");
            if (isBlank(json.getString("rewritten_question"))) errors.add("rewritten_question 为空");
            if (isBlank(json.getString("reason"))) errors.add("reason 为空");
            structureValid = json.get("related") instanceof Boolean
                    && !isBlank(json.getString("rewritten_question"))
                    && !isBlank(json.getString("reason"));
        }
        return new ParsedOutput(json, errors, structureValid);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    record ParsedOutput(JSONObject json, List<String> errors, boolean structureValid) {
        boolean valid() { return errors.isEmpty(); }
    }
}
