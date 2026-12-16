package com.gogo.travel.agent.intent;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.gogo.travel.agent.context.MultiIntentPlan;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** Converts the recognized intents into a fixed task list; it does not perform planning. */
@Component
public class MultiIntentPlanFactory {

    public MultiIntentPlan create(String intentJson, String userGoal) {
        JSONObject root = JSONSupport.parseObject(intentJson);
        if (root == null || !Boolean.TRUE.equals(root.getBoolean("multi_intent"))) {
            return null;
        }

        JSONArray intents = root.getJSONArray("intents");
        if (intents == null || intents.size() < 2) {
            throw new IllegalArgumentException("多意图结果至少需要两个意图项");
        }

        List<MultiIntentPlan.Step> steps = new ArrayList<>();
        for (int i = 0; i < intents.size(); i++) {
            JSONObject item = intents.getJSONObject(i);
            if (item == null) {
                continue;
            }
            String intentCode = item.getString("intent");
            IntentCategory category = IntentCategory.fromCode(intentCode);
            if (category == IntentCategory.UNKNOWN && !"unknown".equals(intentCode)) {
                throw new IllegalArgumentException("多意图结果包含不支持的意图类别: " + intentCode);
            }

            String task = firstNonBlank(item.getString("task"), item.getString("reason"), category.getDescription());
            String targetAgent = targetAgentId(category);
            String description = "按顺序处理第 " + (i + 1) + " 项。意图：" + category.getCode()
                    + "；目标子智能体：" + targetAgent + "；用户任务：" + task
                    + ". 保留原始请求中的日期、地点及其他必要上下文。";
            String expected = firstNonBlank(item.getString("expected_outcome"), item.getString("reason"),
                    "完成该意图对应的用户任务");
            steps.add(new MultiIntentPlan.Step("任务 " + (i + 1) + "：" + category.getDescription(),
                    description, expected, targetAgent));
        }
        if (steps.size() < 2) {
            throw new IllegalArgumentException("多意图结果没有足够的有效任务");
        }

        String goal = firstNonBlank(userGoal, root.getString("overall_reason"), "按顺序完成用户提出的多项任务");
        return new MultiIntentPlan("处理用户的多项请求", goal, "按顺序完成所有已识别任务并汇总结果", steps);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private static String targetAgentId(IntentCategory category) {
        return switch (category.getDefaultTargetAgent()) {
            case "ItineraryManageAgent" -> "itinerary_manage_agent";
            case "ItineraryPlanAgent" -> "itinerary_plan_agent";
            case "BookingAgent" -> "booking_agent";
            case "ReimbursementAgent" -> "MasterAgent 说明报销功能尚未开放";
            case "InfoAgent" -> "info_agent";
            default -> "MasterAgent 直接处理";
        };
    }

    /** Keeps parsing and validation local to the plan factory. */
    private static final class JSONSupport {
        private static JSONObject parseObject(String text) {
            if (text == null || text.isBlank()) {
                throw new IllegalArgumentException("意图识别结果为空");
            }
            int start = text.indexOf('{');
            int end = text.lastIndexOf('}');
            if (start < 0 || end <= start) {
                throw new IllegalArgumentException("意图识别结果不是有效 JSON");
            }
            return JSONObject.parseObject(text.substring(start, end + 1));
        }
    }
}
