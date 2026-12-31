package com.example.server.dto;

public record TaskEvent(
    TaskStatus.State state,
    String result,
    String message,
    TaskStage stage,
    String runId,
    long sequence,
    String kind) {
  public TaskEvent {
    if (kind == null) kind = "task.status";
  }

  public TaskEvent(
      TaskStatus.State state,
      String result,
      String message,
      TaskStage stage,
      String run,
      long seq) {
    this(state, result, message, stage, run, seq, "task.status");
  }

  public TaskEvent(TaskStatus.State state, String result, String message, TaskStage stage) {
    this(state, result, message, stage, null, 0);
  }

  public TaskEvent versioned(String run, long version) {
    return new TaskEvent(state, result, message, stage, run, version, kind);
  }

  public static TaskEvent of(TaskStatus status, TaskStage stage) {
    return new TaskEvent(status.state(), status.result(), status.message(), stage);
  }

  public boolean terminal() {
    return state == TaskStatus.State.COMPLETED
        || state == TaskStatus.State.FAILED
        || state == TaskStatus.State.PARTIAL
        || state == TaskStatus.State.PAUSED
        || state == TaskStatus.State.CANCELLED;
  }
}
