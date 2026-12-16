package com.gogo.travel.agent;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryRewritingDatasetTest {

    private static final List<Path> DATASETS = List.of(
            Path.of("src/test/resources/eval/query-rewriting-dataset.jsonl"));

    @Test
    void fixedDatasetHasOneHundredUniqueValidCases() throws IOException {
        Set<String> ids = new HashSet<>();
        Set<String> questions = new HashSet<>();
        Set<String> tags = new HashSet<>();
        int total = 0;
        int longHistory = 0;
        int ambiguous = 0;
        int noHistory = 0;
        int actionCritical = 0;
        for (Path path : DATASETS) {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                JSONObject row = JSON.parseObject(line);
                total++;
                assertFalse(row.containsKey("annotationStatus"),
                        "annotationStatus is not part of the fixed dataset schema: " + row.getString("id"));
                assertTrue(ids.add(row.getString("id")), "duplicate id: " + row.getString("id"));
                assertNotNull(row.getString("current_question"), row.getString("id"));
                assertFalse(row.getString("current_question").isBlank(), row.getString("id"));
                assertTrue(questions.add(row.getString("current_question")),
                        "duplicate current_question: " + row.getString("current_question"));
                assertNotNull(row.getString("referenceRewrite"), row.getString("id"));
                assertFalse(row.getString("referenceRewrite").isBlank(), row.getString("id"));
                JSONObject expected = row.getJSONObject("expected");
                assertNotNull(expected, row.getString("id"));
                assertNotNull(expected.getBoolean("related"), row.getString("id"));
                assertNotNull(row.getJSONArray("tags"), row.getString("id"));
                tags.addAll(arrayStrings(row.getJSONArray("tags")));
                assertNotNull(row.getJSONArray("history"), row.getString("id"));
                for (String field : List.of("requiredTerms", "requiredEntities", "requiredConstraints",
                        "requiredActionTerms", "coreferenceTargets", "forbiddenTerms",
                        "forbiddenActionTerms", "ambiguousCandidates")) {
                    assertNotNull(expected.getJSONArray(field), row.getString("id") + ": expected." + field);
                }

                JSONArray history = row.getJSONArray("history");
                if (history.size() >= 8) longHistory++;
                if (history.isEmpty()) noHistory++;
                if (expected.getBooleanValue("ambiguityMustNotResolve")) ambiguous++;
                if (expected.getBooleanValue("criticalAction")) {
                    actionCritical++;
                    assertFalse(arrayStrings(expected.getJSONArray("requiredActionTerms")).isEmpty()
                                    && arrayStrings(expected.getJSONArray("forbiddenActionTerms")).isEmpty()
                                    && arrayStrings(expected.getJSONArray("forbiddenTerms")).isEmpty(),
                            "critical action case should define an action constraint: " + row.getString("id"));
                }
            }
        }
        assertEquals(100, total);
        assertEquals(total, questions.size(), "current_question 应避免完全重复");
        assertTrue(tags.containsAll(Set.of("签证查询", "申请修改", "申请撤回", "目的地信息查询", "报销材料查询", "行程规划")),
                "dataset should cover distinct travel intents: " + tags);
        assertTrue(longHistory >= 4, "expected long-history examples");
        assertTrue(ambiguous >= 4, "expected unresolved multi-candidate examples");
        assertTrue(noHistory >= 30, "expected no-history examples");
        assertTrue(actionCritical >= 20, "expected sensitive action examples");
    }

    private static List<String> arrayStrings(JSONArray array) {
        if (array == null) return List.of();
        java.util.ArrayList<String> values = new java.util.ArrayList<>();
        for (int i = 0; i < array.size(); i++) values.add(array.getString(i));
        return values;
    }
}
