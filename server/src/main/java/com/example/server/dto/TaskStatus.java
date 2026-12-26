package com.example.server.dto;

public record TaskStatus(State state, String result, String message) {

  public enum State {
    NOT_STARTED,
    QUEUED,
    PROCESSING,
    COMPLETED,
    FAILED
  }

  public static TaskStatus of(State state, String message) {
    return new TaskStatus(state, null, message);
  }

  public static TaskStatus completed(String result) {
    return new TaskStatus(State.COMPLETED, result, "任务完成");
  }

  public static TaskStatus completed(AgentState agentState) {
    String markdown = agentState.result().toMarkdown();
    if (agentState.uncertainty().isBlank()) {
      return completed(markdown);
    }
    String warning = "部分内容证据不足，请对照视频原文确认。";
    return new TaskStatus(State.COMPLETED, "> **结果提示：** " + warning + "\n\n" + markdown, warning);
  }
}
