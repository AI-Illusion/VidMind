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
    String cleaned = markdown.replace("\n\n> 待确认：" + agentState.uncertainty(), "");
    String details =
        "\n<details>\n<summary>展开查看：待确认说明</summary>\n\n"
            + agentState.uncertainty()
            + "\n\n</details>\n";
    return new TaskStatus(
        State.COMPLETED,
        cleaned.endsWith("\n") ? cleaned + details : cleaned + "\n" + details,
        "任务完成");
  }
}
