package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.utils.AnalysisTaskKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class AnalysisDispatchService {

  private static final Logger log = LoggerFactory.getLogger(AnalysisDispatchService.class);
  private static final int USER_REQUESTS_PER_MINUTE = 5;
  private static final int GLOBAL_REQUESTS_PER_MINUTE = 30;

  private final AiService aiService;
  private final MediaService mediaService;
  private final StringRedisTemplate redisTemplate;
  private final AnalysisRuns runs;
  private final TaskEventService taskEventService;
  private final AgentCheckpointService checkpoints;

  public AnalysisDispatchService(
      AiService aiService,
      MediaService mediaService,
      StringRedisTemplate redisTemplate,
      AnalysisRuns runs,
      TaskEventService taskEventService,
      AgentCheckpointService checkpoints) {
    this.aiService = aiService;
    this.mediaService = mediaService;
    this.redisTemplate = redisTemplate;
    this.runs = runs;
    this.taskEventService = taskEventService;
    this.checkpoints = checkpoints;
  }

  public SubmissionResult submit(MediaFile file, String goal, AgentFeedback revision) {
    return submit(file, goal, revision, AnalysisMode.GENERAL);
  }

  public SubmissionResult submit(
      MediaFile file, String goal, AgentFeedback revision, AnalysisMode mode) {
    return submit(file, goal, revision, mode, null);
  }

  public String lookup(MediaFile file, String goal, AnalysisMode mode, String request) {
    if (request == null) return null;
    if (!request.matches("[a-zA-Z0-9_-]{1,80}")) throw new IllegalArgumentException("requestId 无效");
    var saved = runs.receipt(file.getUserId(), request);
    if (saved == null) return null;
    String expected =
        AnalysisTaskKeys.active(
            AnalysisTaskKeys.mediaScope(file.getId()), AnalysisTaskKeys.goalDigest(goal, mode));
    if (!expected.equals(saved.taskKey()))
      throw new BusinessException(ErrorCode.CONFLICT, "requestId 已用于另一任务");
    return saved.runId();
  }

  public SubmissionResult submit(
      MediaFile file, String goal, AgentFeedback revision, AnalysisMode mode, String request) {
    var resolved = mode == null ? AnalysisMode.GENERAL : mode;
    Long id = file.getId();
    String key =
        AnalysisTaskKeys.active(
            AnalysisTaskKeys.mediaScope(id), AnalysisTaskKeys.goalDigest(goal, resolved));
    var msg =
        new AnalysisTaskMsg(
            id,
            revision == null ? AnalysisTaskMsg.START_ANALYSIS : AnalysisTaskMsg.REVISE_ANALYSIS,
            revision == null ? contentHash(id) : "media-" + id,
            goal,
            resolved.name());
    try {
      if (isActive(id, goal, resolved)) return SubmissionResult.DUPLICATE;

      runs.create(
          key,
          msg,
          () -> {
            // Run and request keys have both been claimed before charging either bucket.
            if (request != null) runs.remember(file.getUserId(), request, key, msg.getRunId());
            requireAiQuota(file.getUserId());
            if (revision != null) aiService.stageRevision(revision, resolved);
            checkpoints.saveStage(id, goal, resolved, TaskStage.QUEUED);
          },
          null);
    } catch (IllegalArgumentException invalid) {
      throw invalid;
    } catch (BusinessException error) {
      if (error.errorCode() == ErrorCode.RATE_LIMITED) return SubmissionResult.RATE_LIMITED;
      throw error;
    } catch (org.springframework.dao.DuplicateKeyException duplicate) {
      return SubmissionResult.DUPLICATE;
    } catch (RuntimeException e) {
      log.error("analysis_dispatch_failed mediaId={}", id, e);
      try {
        checkpoints.saveStage(id, goal, resolved, TaskStage.DISPATCH_FAILED);
      } catch (RuntimeException failure) {
        log.warn("dispatch_failure_write_failed", failure);
      }
      publishStatus(
          id, goal, resolved, TaskStatus.State.FAILED, "分析任务提交失败，请稍后重试", TaskStage.DISPATCH_FAILED);
      return SubmissionResult.FAILED;
    }
    publishStatus(id, goal, resolved, TaskStatus.State.QUEUED, "任务已进入异步分析队列", TaskStage.QUEUED);
    runs.dispatch(msg);
    return SubmissionResult.ACCEPTED;
  }

  private void publishStatus(
      Long mediaId,
      String goal,
      AnalysisMode mode,
      TaskStatus.State state,
      String message,
      TaskStage stage) {
    try {
      taskEventService.publishAnalysis(mediaId, goal, mode, TaskStatus.of(state, message), stage);
    } catch (RuntimeException eventError) {
      log.warn("analysis_dispatch_event_failed mediaId={} stage={}", mediaId, stage, eventError);
    }
  }

  public boolean isActive(Long mediaId, String goal) {
    return isActive(mediaId, goal, AnalysisMode.GENERAL);
  }

  public boolean isActive(Long mediaId, String goal, AnalysisMode mode) {
    String goalDigest = AnalysisTaskKeys.goalDigest(goal, mode);
    return runs.active(AnalysisTaskKeys.active(AnalysisTaskKeys.mediaScope(mediaId), goalDigest))
        || Boolean.TRUE.equals(
            redisTemplate.hasKey(
                AnalysisTaskKeys.active(AnalysisTaskKeys.mediaScope(mediaId), goalDigest)));
  }

  /** 追问和证据检索同样会触发模型调用，统一复用分析配额，避免绕过成本护栏。 */
  public void requireAiQuota(Long userId) {
    try {
      if (!tryAcquireQuota(userId)) {
        throw new BusinessException(ErrorCode.RATE_LIMITED, "AI 请求过于频繁，请稍后再试");
      }
    } catch (BusinessException e) {
      throw e;
    } catch (RuntimeException e) {
      log.warn("ai_rate_limiter_unavailable userId={}", userId, e);
      throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "AI 服务限流器暂不可用，请稍后再试");
    }
  }

  private boolean tryAcquireQuota(Long userId) {
    return TokenBuckets.take(
        redisTemplate,
        java.util.List.of("bucket:{ai}:user:" + userId, "bucket:{ai}:global"),
        String.valueOf(USER_REQUESTS_PER_MINUTE),
        String.valueOf(GLOBAL_REQUESTS_PER_MINUTE));
  }

  private String contentHash(Long mediaId) {
    return AnalysisTaskKeys.normalizeContentHash(mediaId, mediaService.contentHash(mediaId));
  }

  public enum SubmissionResult {
    ACCEPTED,
    RATE_LIMITED,
    DUPLICATE,
    FAILED
  }
}
