package com.example.server.dto;

import java.util.List;

/** 受控 AgentLoop 的显式状态：目标、计划、当前产物、Critic 反馈和轮次。 */
public record AgentState(
    String goal, AgentPlan plan, AnalysisResult result, CriticResult critique, int round) {
  public AgentState {
    if (goal == null || goal.isBlank())
      throw new IllegalArgumentException("agent goal is required");
    if (round < 0) throw new IllegalArgumentException("agent round cannot be negative");
    goal = goal.trim();
  }

  public record ChapterPlan(
      String heading,
      String focus,
      long startMs,
      long endMs,
      List<String> retrievalQueries,
      boolean includeFrames) {
    public ChapterPlan {
      heading = heading == null ? "" : heading.trim();
      focus = focus == null ? "" : focus.trim();
      startMs = Math.max(0L, startMs);
      endMs = Math.max(startMs, endMs);
      retrievalQueries =
          retrievalQueries == null
              ? List.of()
              : retrievalQueries.stream()
                  .filter(q -> q != null && !q.isBlank())
                  .map(String::trim)
                  .toList();
    }
  }

  public record AgentPlan(
      String understoodGoal,
      List<String> tasks,
      String docTitle,
      String videoGenre,
      String writingGuideline,
      String scopeStrategy,
      List<ChapterPlan> chapters) {

    public AgentPlan(String understoodGoal, List<String> tasks) {
      this(understoodGoal, tasks, "", "", "", "", List.of());
    }

    public AgentPlan {
      understoodGoal = understoodGoal == null ? "" : understoodGoal.trim();
      docTitle = docTitle == null ? "" : docTitle.trim();
      videoGenre = videoGenre == null ? "" : videoGenre.trim().toUpperCase(java.util.Locale.ROOT);
      writingGuideline = writingGuideline == null ? "" : writingGuideline.trim();
      scopeStrategy =
          scopeStrategy == null ? "" : scopeStrategy.trim().toUpperCase(java.util.Locale.ROOT);
      chapters = chapters == null ? List.of() : List.copyOf(chapters);
      if ((tasks == null || tasks.isEmpty()) && !chapters.isEmpty()) {
        tasks =
            chapters.stream()
                .map(
                    c ->
                        c.focus().isBlank()
                            ? c.heading()
                            : (c.heading().isBlank() ? c.focus() : c.heading() + "：" + c.focus()))
                .toList();
      } else {
        tasks = tasks == null ? List.of() : List.copyOf(tasks);
      }
    }

    public boolean hasChapters() {
      return chapters != null && !chapters.isEmpty();
    }
  }

  public record ClaimCheck(String claim, Long timestampMs, String verdict, String rationale) {}

  public record CriticResult(
      boolean passed,
      List<String> feedback,
      List<String> missingRequirements,
      List<String> unsupportedClaims,
      List<Long> requiredTimestamps,
      List<ClaimCheck> claimChecks) {
    public CriticResult(
        boolean passed,
        List<String> feedback,
        List<String> missingRequirements,
        List<String> unsupportedClaims,
        List<Long> requiredTimestamps) {
      this(passed, feedback, missingRequirements, unsupportedClaims, requiredTimestamps, List.of());
    }

    public CriticResult {
      claimChecks = claimChecks == null ? List.of() : List.copyOf(claimChecks);
      feedback = feedback == null ? List.of() : List.copyOf(feedback);
      missingRequirements =
          missingRequirements == null ? List.of() : List.copyOf(missingRequirements);
      unsupportedClaims = unsupportedClaims == null ? List.of() : List.copyOf(unsupportedClaims);
      requiredTimestamps = requiredTimestamps == null ? List.of() : List.copyOf(requiredTimestamps);
    }
  }
}
