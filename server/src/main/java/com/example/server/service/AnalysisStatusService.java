package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class AnalysisStatusService {

  private final AgentCheckpointService checkpointService;
  private final AnalysisDispatchService dispatchService;
  private final GuideFrameRenderer frameRenderer;

  public AnalysisStatusService(
      AgentCheckpointService checkpointService, AnalysisDispatchService dispatchService) {
    this(checkpointService, dispatchService, null);
  }

  @Autowired
  public AnalysisStatusService(
      AgentCheckpointService checkpointService,
      AnalysisDispatchService dispatchService,
      GuideFrameRenderer frameRenderer) {
    this.checkpointService = checkpointService;
    this.dispatchService = dispatchService;
    this.frameRenderer = frameRenderer;
  }

  public TaskStatus current(Long mediaId, String goal) {
    // The last successful result is retained until the worker applies a revision.
    // It must not terminate the new revision's SSE stream while that revision is queued.
    boolean active;
    try {
      active = dispatchService.isActive(mediaId, goal);
    } catch (RuntimeException stateError) {
      // Keep completed results readable during cache outages without completing a pending revision.
      if (!checkpointService.isRevisionPending(mediaId, goal)) {
        AgentState saved = checkpointService.loadResult(mediaId, goal);
        if (saved != null && saved.result() != null) return completed(mediaId, saved);
      }
      throw stateError;
    }
    if (active && checkpointService.isRevisionPending(mediaId, goal)) {
      return TaskStatus.of(TaskStatus.State.QUEUED, "修订任务已排队，等待按新计划执行");
    }
    AgentState result = checkpointService.loadResult(mediaId, goal);
    if (active && result != null && checkpointService.needsFrameRepair(mediaId))
      return TaskStatus.of(TaskStatus.State.PROCESSING, "正在补录缺失的关键帧");
    if (result != null && result.result() != null) {
      return completed(mediaId, result);
    }

    TaskStage stage = checkpointService.loadStage(mediaId, goal);
    if (active) {
      TaskStatus.State state =
          stage == null || stage == TaskStage.QUEUED
              ? TaskStatus.State.QUEUED
              : TaskStatus.State.PROCESSING;
      return TaskStatus.of(state, statusMessage(stage));
    }
    var reason = InferenceBlocked.message(stage);
    if (reason != null) return failed(mediaId, goal, reason);
    if (stage == TaskStage.DISPATCH_FAILED)
      return TaskStatus.of(TaskStatus.State.FAILED, "任务提交失败，请重试");
    if (stage == TaskStage.PAUSED) return TaskStatus.of(TaskStatus.State.PAUSED, "已暂停，可继续上次进度");
    if (stage == TaskStage.CANCELLED) return TaskStatus.of(TaskStatus.State.CANCELLED, "已取消");
    if (stage == TaskStage.BUDGET_EXHAUSTED || stage == TaskStage.PARTIAL)
      return TaskStatus.of(TaskStatus.State.PARTIAL, "本次资源已用尽或未能继续推进，可检查草稿后继续");
    if (stage == TaskStage.FAILED || stage == TaskStage.DEAD_LETTERED) {
      return failed(mediaId, goal, "分析失败，请稍后重试");
    }
    return TaskStatus.of(TaskStatus.State.NOT_STARTED, "尚未提交分析任务");
  }

  public TaskStage stage(Long mediaId, String goal) {
    return checkpointService.loadStage(mediaId, goal);
  }

  private String statusMessage(TaskStage stage) {
    if (stage == null || stage == TaskStage.QUEUED) return "任务已排队";
    return switch (stage) {
      case VIDEO_CONTEXT, CONTEXT_COMPLETED -> "正在解析视频语音和关键画面";
      case CHUNKS_COMPLETED -> "正在检索与目标相关的视频证据";
      case PLAN_COMPLETED, AGENT_LOOP -> "正在调查证据并整理章节";
      case RETRYING -> "任务执行异常，正在自动重试";
      default -> "正在分析视频";
    };
  }

  private TaskStatus failed(Long id, String goal, String message) {
    var previous = checkpointService.previous(id, goal);
    return previous == null
        ? TaskStatus.of(TaskStatus.State.FAILED, message)
        : new TaskStatus(
            TaskStatus.State.FAILED, completed(id, previous).result(), message + "，已保留上次报告");
  }

  public String draft(Long mediaId, String goal, AgentNotebook book) {
    String markdown =
        book.render("当前草稿", java.util.List.of(), GuideIllustrations.requested(goal)).guide();
    return renderAnswer(mediaId, markdown);
  }

  public String renderAnswer(Long mediaId, String markdown) {
    return frameRenderer == null ? markdown : frameRenderer.preview(mediaId, markdown);
  }

  public String render(Long mediaId, String markdown) {
    return frameRenderer.resolveFrames(mediaId, markdown);
  }

  private TaskStatus completed(Long mediaId, AgentState state) {
    return frameRenderer == null
        ? TaskStatus.completed(state)
        : frameRenderer.renderCompleted(mediaId, state);
  }

  public com.example.server.dto.TaskEvent snapshot(Long id, String goal) {
    TaskStage before = stage(id, goal);
    TaskStatus status = current(id, goal);
    TaskStage after = stage(id, goal);
    if (after != before) status = current(id, goal);
    if (status.state() == TaskStatus.State.COMPLETED) after = TaskStage.COMPLETED;
    else if (status.state() == TaskStatus.State.QUEUED) after = TaskStage.QUEUED;
    else if (status.state() == TaskStatus.State.PROCESSING && after == TaskStage.COMPLETED)
      after = null;
    return com.example.server.dto.TaskEvent.of(status, after);
  }
}
