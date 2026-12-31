package com.example.server.dto;

public record TaskStatus(State state, String result, String message) {

  public enum State {
    NOT_STARTED,
    QUEUED,
    PROCESSING,
    COMPLETED,
    PARTIAL,
    PAUSED,
    CANCELLED,
    FAILED
  }

  public static TaskStatus of(State state, String message) {
    return new TaskStatus(state, null, message);
  }

  public static TaskStatus completed(String result) {
    return new TaskStatus(State.COMPLETED, result, "任务完成");
  }

  public static TaskStatus completed(AgentState agentState) {
    String warning = agentState.uncertainty();
    String markdown = agentState.result().toMarkdown(warning);
    if (!warning.isEmpty()) markdown = markdown.replace("\n\n> 待确认：" + warning, "");
    return completed(markdown);
  }
}
