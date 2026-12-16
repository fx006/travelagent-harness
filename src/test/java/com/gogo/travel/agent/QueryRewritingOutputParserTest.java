package com.gogo.travel.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryRewritingOutputParserTest {

    @Test
    void acceptsCompleteJsonObject() {
        assertTrue(QueryRewritingOutputParser.parse("{\"related\":true,\"rewritten_question\":\"查杭州酒店\",\"reason\":\"补全地点\"}").valid());
    }

    @Test
    void acceptsExpectedJsonFenceAndRejectsMalformedOrWrongFence() {
        assertFalse(QueryRewritingOutputParser.parse("{bad json").valid());
        QueryRewritingOutputParser.ParsedOutput wrapped = QueryRewritingOutputParser.parse(
                "```json\n{\"related\":true,\"rewritten_question\":\"x\",\"reason\":\"y\"}\n```");
        assertTrue(wrapped.valid());
        assertTrue(wrapped.json() != null, "downstream can recover the JSON object from the fenced response");
        assertTrue(wrapped.structureValid(), "the recovered object still has the required fields");
        assertFalse(QueryRewritingOutputParser.parse(
                "```text\n{\"related\":true,\"rewritten_question\":\"x\",\"reason\":\"y\"}\n```").valid());
    }

    @Test
    void rejectsMissingOrWronglyTypedFields() {
        assertFalse(QueryRewritingOutputParser.parse("{\"related\":\"yes\",\"rewritten_question\":\"x\"}").valid());
        assertFalse(QueryRewritingOutputParser.parse("[]").valid());
        assertFalse(QueryRewritingOutputParser.parse("null").valid());
    }

    @Test
    void forbiddenMentionCheckAllowsExplicitNegationButRejectsAffirmativeUse() {
        assertFalse(QueryRewritingAgentEvalTest.hasAffirmativeMention(
                "别直接提交报销申请", "直接提交"));
        assertFalse(QueryRewritingAgentEvalTest.hasAffirmativeMention(
                "不要给我700元的选项", "700"));
        assertFalse(QueryRewritingAgentEvalTest.hasAffirmativeMention(
                "不重新提交申请", "重新提交申请"));
        assertTrue(QueryRewritingAgentEvalTest.hasAffirmativeMention(
                "直接提交报销申请", "直接提交"));
        assertTrue(QueryRewritingAgentEvalTest.hasAffirmativeMention(
                "选择700元的酒店", "700"));
    }
}
