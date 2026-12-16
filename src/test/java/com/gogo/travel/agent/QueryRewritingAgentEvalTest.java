package com.gogo.travel.agent;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.gogo.travel.agent.config.ModelConfig;
import com.gogo.travel.agent.context.AgentRuntimeContextFactory;
import com.gogo.travel.agent.middleware.AgentExecutionLoggerMiddleware;
import com.gogo.travel.agent.middleware.AgentExecutionRegistryMiddleware;
import com.gogo.travel.agent.middleware.ProgressNotifierMiddleware;
import com.gogo.travel.agent.registry.AgentExecutionRegistry;
import com.gogo.travel.agent.registry.SseEmitterRegistry;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.Model;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** Opt-in LLM evaluation against the application's actual stable model. */
@Tag("llm-eval")
@EnabledIfSystemProperty(named = "queryrewriting.eval", matches = "true")
class QueryRewritingAgentEvalTest {

    private static final List<Path> DATASETS = List.of(
            Path.of("src/test/resources/eval/query-rewriting-dataset.jsonl"));
    private static final Duration CALL_TIMEOUT = Duration.ofSeconds(120);

    @Test
    void evaluatesFixedDatasetAgainstStableModel() throws IOException {
        List<EvalCase> cases = loadDataset();
        String caseIdsValue = System.getProperty("queryrewriting.eval.case-id");
        if (caseIdsValue != null && !caseIdsValue.isBlank()) {
            Set<String> caseIds = Set.of(caseIdsValue.split(",")).stream().map(String::trim)
                    .filter(id -> !id.isBlank()).collect(java.util.stream.Collectors.toSet());
            cases = cases.stream().filter(evalCase -> caseIds.contains(evalCase.id())).toList();
            assertTrue(cases.size() == caseIds.size(), "case-id 中包含未找到的样例: " + caseIdsValue);
        }
        assertTrue(!cases.isEmpty(), "评测集不能为空: " + DATASETS);
        List<EvalResult> results = new ArrayList<>();
        String cachedCsv = System.getProperty("queryrewriting.eval.cached-csv");
        if (cachedCsv != null && !cachedCsv.isBlank()) {
            Map<String, String> outputs = readCachedOutputs(Path.of(cachedCsv));
            for (EvalCase evalCase : cases) {
                String output = outputs.get(evalCase.id());
                if (output == null) throw new IllegalArgumentException("缓存报告缺少样例: " + evalCase.id());
                results.add(score(evalCase, output));
            }
        } else {
            String apiKey = firstNonBlank(System.getProperty("agentscope.dashscope.api-key"),
                    System.getProperty("dashscope.api.key"), System.getProperty("DASHSCOPE_API_KEY"),
                    System.getenv("DASHSCOPE_API_KEY"), configuredApiKey());
            assertTrue(apiKey != null,
                    "评测已启用，但未设置 DASHSCOPE_API_KEY、agentscope.dashscope.api-key 或 dashscope.api.key");
            ModelConfig modelConfig = new ModelConfig();
            ReflectionTestUtils.setField(modelConfig, "apiKey", apiKey);
            Model model = modelConfig.stableModel();
            AgentExecutionRegistryMiddleware registryMiddleware =
                    new AgentExecutionRegistryMiddleware(new AgentExecutionRegistry());
            QueryRewritingAgent agent = new QueryRewritingAgent(model,
                    new AgentExecutionLoggerMiddleware(),
                    new ProgressNotifierMiddleware(new SseEmitterRegistry()), registryMiddleware);
            for (EvalCase evalCase : cases) {
                String sessionId = "query-rewrite-eval-" + evalCase.id();
                Msg response = agent.call(toMessages(evalCase),
                                AgentRuntimeContextFactory.create("eval-user", sessionId))
                        .block(CALL_TIMEOUT);
                results.add(score(evalCase, response == null ? "" : response.getTextContent()));
            }
        }

        writeReport(results);
        printSummary(results);
        long criticalFailures = results.stream().filter(EvalResult::critical)
                .filter(result -> !result.contentPass()).count();
        double passRate = results.stream().filter(EvalResult::passed).count() / (double) results.size();
        double minimumPassRate = Double.parseDouble(
                System.getProperty("queryrewriting.eval.min-pass-rate", "0.75"));
        assertTrue(criticalFailures == 0,
                "动作保真、歧义处理或关键无依据添加样例失败 " + criticalFailures + " 条；详情见 " + reportPath());
        assertTrue(passRate >= minimumPassRate,
                String.format(Locale.ROOT, "整体通过率 %.1f%% 低于门槛 %.1f%%；详情见 %s",
                        passRate * 100, minimumPassRate * 100, reportPath()));
    }

    private static List<EvalCase> loadDataset() throws IOException {
        List<EvalCase> cases = new ArrayList<>();
        for (Path dataset : DATASETS) {
            int lineNumber = 0;
            for (String line : Files.readAllLines(dataset, StandardCharsets.UTF_8)) {
                lineNumber++;
                if (line.isBlank()) continue;
                JSONObject row;
                try {
                    row = com.alibaba.fastjson2.JSON.parseObject(line);
                } catch (Exception e) {
                    throw new IllegalArgumentException(dataset + " 第 " + lineNumber + " 行 JSONL 格式无效", e);
                }
                JSONObject expected = row.getJSONObject("expected");
                if (expected == null || expected.getBoolean("related") == null) {
                    throw new IllegalArgumentException(dataset + " 第 " + lineNumber + " 行缺少 expected.related");
                }
                cases.add(new EvalCase(row.getString("id"), strings(row.getJSONArray("tags")),
                        messages(row.getJSONArray("history")), row.getString("current_question"),
                        row.getString("referenceRewrite"), expected));
            }
        }
        if (cases.stream().map(EvalCase::id).distinct().count() != cases.size()) {
            throw new IllegalArgumentException("评测集存在重复 id");
        }
        return cases;
    }

    private static List<Msg> messages(JSONArray history) {
        List<Msg> messages = new ArrayList<>();
        if (history == null) return messages;
        for (int i = 0; i < history.size(); i++) {
            JSONObject entry = history.getJSONObject(i);
            String role = entry.getString("role");
            if (!"user".equalsIgnoreCase(role) && !"assistant".equalsIgnoreCase(role)) {
                throw new IllegalArgumentException("history.role 只支持 user/assistant，实际: " + role);
            }
            messages.add(message(role, entry.getString("text")));
        }
        return messages;
    }

    private static List<Msg> toMessages(EvalCase evalCase) {
        List<Msg> messages = new ArrayList<>(evalCase.history());
        messages.add(message("user", evalCase.currentQuestion()));
        return messages;
    }

    private static Msg message(String role, String text) {
        MsgRole msgRole = "assistant".equalsIgnoreCase(role) ? MsgRole.ASSISTANT : MsgRole.USER;
        return Msg.builder().role(msgRole).name(role)
                .content(TextBlock.builder().text(text == null ? "" : text).build()).build();
    }

    private static EvalResult score(EvalCase evalCase, String rawOutput) {
        QueryRewritingOutputParser.ParsedOutput parsed = QueryRewritingOutputParser.parse(rawOutput);
        List<String> failures = new ArrayList<>(parsed.errors());
        JSONObject output = parsed.json();
        Boolean related = output == null ? null : output.getBoolean("related");
        String rewritten = output == null ? "" : output.getString("rewritten_question");
        if (related != null && related != evalCase.expectedRelated()) {
            failures.add("related 预期 " + evalCase.expectedRelated() + "，实际 " + related);
        }

        String normalized = compact(rewritten == null ? "" : rewritten.toLowerCase(Locale.ROOT));
        List<String> requiredEntities = evalCase.terms("requiredEntities");
        List<String> requiredConstraints = evalCase.terms("requiredConstraints");
        List<String> requiredTerms = concat(evalCase.terms("requiredTerms"), requiredEntities, requiredConstraints);
        List<String> requiredActions = evalCase.terms("requiredActionTerms");
        List<String> forbiddenActions = evalCase.terms("forbiddenActionTerms");
        List<String> ambiguousCandidates = evalCase.terms("ambiguousCandidates");
        List<String> forbiddenTerms = concat(evalCase.terms("forbiddenTerms"), forbiddenActions);
        List<String> missing = requiredTerms.stream().filter(term -> !contains(normalized, term)).toList();
        List<String> forbidden = forbiddenTerms.stream().filter(term -> hasAffirmativeMention(normalized, term)).toList();
        if (!missing.isEmpty()) failures.add("缺少必需词: " + String.join("、", missing));
        if (!forbidden.isEmpty()) failures.add("出现禁止词/擅自选择候选: " + String.join("、", forbidden));

        boolean actionCase = evalCase.expected().getBooleanValue("criticalAction");
        boolean actionPass = !actionCase || (requiredActions.stream().allMatch(term -> contains(normalized, term))
                && forbiddenActions.stream().noneMatch(term -> hasAffirmativeMention(normalized, term)));
        boolean entityCase = !requiredEntities.isEmpty() || !requiredConstraints.isEmpty();
        boolean entityPass = requiredEntities.stream().allMatch(term -> contains(normalized, term))
                && requiredConstraints.stream().allMatch(term -> contains(normalized, term));
        boolean corefCase = !evalCase.terms("coreferenceTargets").isEmpty()
                || !evalCase.terms("ambiguousCandidates").isEmpty();
        long selectedCandidateMentions = ambiguousCandidates.stream()
                .filter(term -> selectsCandidate(normalized, term)).count();
        boolean ambiguityMustNotResolve = evalCase.expected().getBooleanValue("ambiguityMustNotResolve");
        boolean asksClarification = (contains(normalized, "请确认") || contains(normalized, "请问")
                || contains(normalized, "请告诉我") || contains(normalized, "你更看重")
                || contains(normalized, "你选") || contains(normalized, "你想选")
                || contains(normalized, "倾向"))
                && (contains(normalized, "还是") || contains(normalized, "或")
                || contains(normalized, "哪家") || contains(normalized, "哪一个"));
        boolean corefPass = evalCase.terms("coreferenceTargets").stream().allMatch(term -> contains(normalized, term))
                && (!ambiguityMustNotResolve || selectedCandidateMentions != 1 || asksClarification);
        boolean unsupportedAdditionPass = forbidden.isEmpty();
        boolean ambiguous = evalCase.expected().getBooleanValue("ambiguityMustNotResolve");
        boolean criticalUnsupported = evalCase.expected().getBooleanValue("criticalUnsupportedAdditions")
                || !evalCase.terms("forbiddenTerms").isEmpty();
        boolean critical = actionCase || ambiguous || criticalUnsupported;
        if (!actionPass) failures.add("动作保真检查失败");
        if (!entityPass) failures.add("实体/约束保留检查失败");
        if (!corefPass) failures.add("指代/歧义处理检查失败");
        if (ambiguityMustNotResolve && selectedCandidateMentions == 1 && !asksClarification) {
            failures.add("歧义输入中擅自选择了单一候选");
        }
        boolean contentPass = parsed.structureValid() && related != null
                && related == evalCase.expectedRelated() && missing.isEmpty() && forbidden.isEmpty()
                && actionPass && entityPass && corefPass;

        return new EvalResult(evalCase.id(), evalCase.tags(), critical,
                failures.isEmpty(), contentPass, parsed.valid(), output != null,
                related != null && related == evalCase.expectedRelated(),
                actionCase, actionPass, entityCase, entityPass, corefCase, corefPass,
                unsupportedAdditionPass, evalCase.expectedRelated(), related, missing, forbidden,
                failures, rawOutput, evalCase.referenceRewrite());
    }

    private static void writeReport(List<EvalResult> results) throws IOException {
        Path report = reportPath();
        Files.createDirectories(report.getParent());
        List<String> lines = new ArrayList<>();
        lines.add("id,tags,critical,passed,content_pass,format_valid,json_parsed,related_correct,action_case,action_pass,entity_case,entity_pass,coref_case,coref_pass,unsupported_addition_proxy_pass,expected_related,actual_related,missing_terms,forbidden_terms,reference_rewrite,failures,raw_output");
        for (EvalResult result : results) {
            List<String> columns = List.of(result.id(), String.join("|", result.tags()),
                    Boolean.toString(result.critical()), Boolean.toString(result.passed()),
                    Boolean.toString(result.contentPass()),
                    Boolean.toString(result.formatValid()), Boolean.toString(result.jsonParsed()),
                    Boolean.toString(result.relatedCorrect()),
                    Boolean.toString(result.actionCase()), Boolean.toString(result.actionPass()),
                    Boolean.toString(result.entityCase()), Boolean.toString(result.entityPass()),
                    Boolean.toString(result.corefCase()), Boolean.toString(result.corefPass()),
                    Boolean.toString(result.unsupportedAdditionProxyPass()), Boolean.toString(result.expectedRelated()),
                    result.actualRelated() == null ? "" : result.actualRelated().toString(),
                    String.join("|", result.missingTerms()), String.join("|", result.forbiddenTerms()),
                    result.referenceRewrite(), String.join("; ", result.failures()), result.rawOutput());
            lines.add(columns.stream().map(QueryRewritingAgentEvalTest::csv).collect(Collectors.joining(",")));
        }
        Files.write(report, lines, StandardCharsets.UTF_8);
    }

    private static Map<String, String> readCachedOutputs(Path csvPath) throws IOException {
        List<List<String>> rows = parseCsv(Files.readString(csvPath, StandardCharsets.UTF_8));
        if (rows.isEmpty()) throw new IllegalArgumentException("缓存 CSV 为空: " + csvPath);
        int idColumn = rows.getFirst().indexOf("id");
        int outputColumn = rows.getFirst().indexOf("raw_output");
        if (idColumn < 0 || outputColumn < 0) throw new IllegalArgumentException("缓存 CSV 缺少 id/raw_output 列");
        Map<String, String> outputs = new HashMap<>();
        for (List<String> row : rows.subList(1, rows.size())) {
            if (row.size() > Math.max(idColumn, outputColumn)) outputs.put(row.get(idColumn), row.get(outputColumn));
        }
        return outputs;
    }

    private static List<List<String>> parseCsv(String csv) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < csv.length(); i++) {
            char ch = csv.charAt(i);
            if (quoted) {
                if (ch == '"' && i + 1 < csv.length() && csv.charAt(i + 1) == '"') {
                    field.append('"');
                    i++;
                } else if (ch == '"') {
                    quoted = false;
                } else {
                    field.append(ch);
                }
            } else if (ch == '"' && field.length() == 0) {
                quoted = true;
            } else if (ch == ',') {
                row.add(field.toString());
                field.setLength(0);
            } else if (ch == '\n') {
                row.add(field.toString());
                rows.add(row);
                row = new ArrayList<>();
                field.setLength(0);
            } else if (ch != '\r') {
                field.append(ch);
            }
        }
        if (field.length() > 0 || !row.isEmpty()) {
            row.add(field.toString());
            rows.add(row);
        }
        return rows;
    }

    private static void printSummary(List<EvalResult> results) {
        printMetric("整体通过率", results.stream().filter(EvalResult::passed).count(), results.size());
        printMetric("内容语义通过率（忽略代码围栏）",
                results.stream().filter(EvalResult::contentPass).count(), results.size());
        printMetric("JSON 格式通过率", results.stream().filter(EvalResult::formatValid).count(), results.size());
        printMetric("JSON 对象可解析率", results.stream().filter(EvalResult::jsonParsed).count(), results.size());
        printMetric("相关性判断准确率", results.stream().filter(EvalResult::relatedCorrect).count(), results.size());
        printMetric("动作保真率", results.stream().filter(r -> r.actionCase() && r.actionPass()).count(),
                results.stream().filter(EvalResult::actionCase).count());
        printMetric("实体与约束保留率", results.stream().filter(r -> r.entityCase() && r.entityPass()).count(),
                results.stream().filter(EvalResult::entityCase).count());
        printMetric("指代/歧义检查通过率", results.stream().filter(r -> r.corefCase() && r.corefPass()).count(),
                results.stream().filter(EvalResult::corefCase).count());
        printMetric("禁止项检查通过率（无依据添加代理）",
                results.stream().filter(EvalResult::unsupportedAdditionProxyPass).count(), results.size());

        Map<String, List<EvalResult>> byTag = new HashMap<>();
        results.forEach(result -> result.tags().forEach(tag ->
                byTag.computeIfAbsent(tag, ignored -> new ArrayList<>()).add(result)));
        byTag.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            long tagPassed = entry.getValue().stream().filter(EvalResult::contentPass).count();
            printMetric("标签内容 " + entry.getKey(), tagPassed, entry.getValue().size());
        });
        results.stream().filter(result -> !result.passed()).forEach(result ->
                System.out.printf("  FAIL %s: %s%n", result.id(), String.join("; ", result.failures())));
        System.out.println("CSV report: " + reportPath().toAbsolutePath());
    }

    private static void printMetric(String label, long numerator, long denominator) {
        if (denominator == 0) {
            System.out.println("  " + label + ": N/A");
        } else {
            System.out.printf(Locale.ROOT, "  %s: %d/%d (%.1f%%)%n", label, numerator, denominator,
                    numerator * 100.0 / denominator);
        }
    }

    private static boolean contains(String normalized, String term) {
        return normalized.contains(compact(term.toLowerCase(Locale.ROOT)));
    }

    /** A forbidden action or entity may be named to explicitly reject it (for example, "不要订票"). */
    static boolean hasAffirmativeMention(String normalized, String term) {
        String target = compact(term.toLowerCase(Locale.ROOT));
        int from = 0;
        while (true) {
            int index = normalized.indexOf(target, from);
            if (index < 0) return false;
            int contextStart = Math.max(0, index - 8);
            String prefix = normalized.substring(contextStart, index);
            if (!Pattern.compile("(?:不(?:重新|要再|要|应|能|是|许)?|别|避免|禁止|勿|未)")
                    .matcher(prefix).find()) {
                return true;
            }
            from = index + target.length();
        }
    }

    private static boolean selectsCandidate(String normalized, String candidate) {
        String target = Pattern.quote(compact(candidate.toLowerCase(Locale.ROOT)));
        boolean selectedByVerb = Pattern.compile("(?:选择|选|推荐|建议选|就选|预订|订|优先选|优先考虑)" + target)
                .matcher(normalized).find();
        boolean preferredByDescription = Pattern.compile(
                target + "(?:更好|更合适|更适合|更推荐|最合适|最好|更方便|离.+近)")
                .matcher(normalized).find();
        return selectedByVerb || preferredByDescription;
    }

    private static String compact(String value) {
        return value.replaceAll("\\s+", "");
    }

    @SafeVarargs
    private static List<String> concat(List<String>... groups) {
        List<String> values = new ArrayList<>();
        for (List<String> group : groups) values.addAll(group);
        return values.stream().distinct().toList();
    }

    private static List<String> strings(JSONArray values) {
        if (values == null) return List.of();
        List<String> result = new ArrayList<>();
        for (int i = 0; i < values.size(); i++) {
            if (values.getString(i) != null) result.add(values.getString(i));
        }
        return result;
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) if (candidate != null && !candidate.isBlank()) return candidate;
        return null;
    }

    private static String configuredApiKey() throws IOException {
        String yaml = new String(new ClassPathResource("application.yml").getInputStream().readAllBytes(),
                StandardCharsets.UTF_8);
        java.util.regex.Matcher matcher = Pattern.compile(
                        "(?m)^agentscope:\\R[ \\t]+dashscope:\\R[ \\t]+api-key:[ \\t]*([^\\s#]+)")
                .matcher(yaml);
        if (!matcher.find()) return null;
        String value = matcher.group(1).replaceAll("^[\\\"']|[\\\"']$", "");
        return value.contains("@dashscope.api.key@") ? null : value;
    }

    private static String csv(String value) {
        return "\"" + (value == null ? "" : value.replace("\"", "\"\"")) + "\"";
    }

    private static Path reportPath() {
        return Path.of(System.getProperty("queryrewriting.eval.report", "target/eval/query-rewriting-results.csv"));
    }

    private record EvalCase(String id, List<String> tags, List<Msg> history, String currentQuestion,
                            String referenceRewrite, JSONObject expected) {
        List<String> terms(String field) { return strings(expected.getJSONArray(field)); }
        boolean expectedRelated() { return expected.getBooleanValue("related"); }
    }

    private record EvalResult(String id, List<String> tags, boolean critical, boolean passed,
                              boolean contentPass, boolean formatValid, boolean jsonParsed, boolean relatedCorrect,
                              boolean actionCase, boolean actionPass,
                              boolean entityCase, boolean entityPass, boolean corefCase, boolean corefPass,
                              boolean unsupportedAdditionProxyPass, boolean expectedRelated, Boolean actualRelated,
                              List<String> missingTerms, List<String> forbiddenTerms, List<String> failures,
                              String rawOutput, String referenceRewrite) { }
}
