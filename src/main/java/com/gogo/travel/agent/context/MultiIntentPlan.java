package com.gogo.travel.agent.context;

import java.util.List;

/** Immutable, precomputed multi-intent plan passed from intent recognition to MasterAgent. */
public record MultiIntentPlan(String name, String description, String expectedOutcome, List<Step> steps) {

    public record Step(String name, String description, String expectedOutcome, String targetAgentId) {}

    public MultiIntentPlan {
        steps = steps == null ? List.of() : List.copyOf(steps);
    }
}
