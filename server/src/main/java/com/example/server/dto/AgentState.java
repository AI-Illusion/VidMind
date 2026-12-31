package com.example.server.dto;

import java.util.List;

/** 文稿发布快照。调查中的可变内容由 AgentNotebook 单独保存。 */
public record AgentState(
    String goal, AgentPlan plan, AnalysisResult result, String uncertainty, int round) {
  public AgentState {
    if (goal == null || goal.isBlank())
      throw new IllegalArgumentException("agent goal is required");
    if (round < 0) throw new IllegalArgumentException("agent round cannot be negative");
    goal = goal.trim();
    uncertainty = uncertainty == null ? "" : uncertainty.trim();
  }

  public record AgentPlan(String understoodGoal, List<String> tasks) {
    public AgentPlan {
      understoodGoal = understoodGoal == null ? "" : understoodGoal.trim();
      tasks = tasks == null ? List.of() : List.copyOf(tasks);
    }
  }
}
