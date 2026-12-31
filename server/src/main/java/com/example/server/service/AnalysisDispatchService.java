package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.dto.AgentFeedback;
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
    return submit(file, goal, revision, null);
  }

  public String currentRun(Long id, String goal) {
    return runs.currentRun(
        AnalysisTaskKeys.active(
            AnalysisTaskKeys.mediaScope(id), AnalysisTaskKeys.goalDigest(goal)));
  }

  public void control(Long id, String goal, String run, String action) {
    if (!java.util.Set.of("PAUSE", "CANCEL").contains(action))
      throw new IllegalArgumentException("无效操作");
    String key =
        AnalysisTaskKeys.active(AnalysisTaskKeys.mediaScope(id), AnalysisTaskKeys.goalDigest(goal));
    if (!runs.control(key, run, action))
      throw new BusinessException(ErrorCode.CONFLICT, "任务已结束或正在停止");
  }

  public void steer(Long id, String goal, String run, String note) {
    String task =
        AnalysisTaskKeys.active(AnalysisTaskKeys.mediaScope(id), AnalysisTaskKeys.goalDigest(goal));
    if (!runs.steer(task, run, note))
      throw new BusinessException(ErrorCode.CONFLICT, "本次任务已结束或正在发布");
  }

  public String lookup(MediaFile file, String goal, String request) {
    if (request == null) return null;
    if (!request.matches("[a-zA-Z0-9_-]{1,80}")) throw new IllegalArgumentException("requestId 无效");
    var saved = runs.receipt(file.getUserId(), request);
    if (saved == null) return null;
    String expected =
        AnalysisTaskKeys.active(
            AnalysisTaskKeys.mediaScope(file.getId()), AnalysisTaskKeys.goalDigest(goal));
    if (!expected.equals(saved.taskKey()))
      throw new BusinessException(ErrorCode.CONFLICT, "requestId 已用于另一任务");
    return saved.runId();
  }

  public SubmissionResult submit(
      MediaFile file, String goal, AgentFeedback revision, String request) {
    if (AnalysisTaskMsg.PREPARE_KEY.equals(goal)) throw new IllegalArgumentException("保留任务标识");
    return dispatch(
        file,
        goal,
        revision,
        request,
        revision == null ? AnalysisTaskMsg.START_ANALYSIS : AnalysisTaskMsg.REVISE_ANALYSIS);
  }

  public SubmissionResult submitPreparation(MediaFile file) {
    return dispatch(file, AnalysisTaskMsg.PREPARE_KEY, null, null, AnalysisTaskMsg.PREPARE);
  }

  private SubmissionResult dispatch(
      MediaFile file, String goal, AgentFeedback revision, String request, String action) {
    Long id = file.getId();
    String key =
        AnalysisTaskKeys.active(AnalysisTaskKeys.mediaScope(id), AnalysisTaskKeys.goalDigest(goal));
    var msg =
        new AnalysisTaskMsg(id, action, revision == null ? contentHash(id) : "media-" + id, goal);
    try {
      if (isActive(id, goal)) return SubmissionResult.DUPLICATE;

      runs.create(
          key,
          msg,
          () -> {
            // Run and request keys have both been claimed before charging either bucket.
            if (request != null) runs.remember(file.getUserId(), request, key, msg.getRunId());
            requireAiQuota(file.getUserId());
            if (revision != null) aiService.stageRevision(revision);
            checkpoints.saveStage(id, goal, TaskStage.QUEUED);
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
        checkpoints.saveStage(id, goal, TaskStage.DISPATCH_FAILED);
      } catch (RuntimeException failure) {
        log.warn("dispatch_failure_write_failed", failure);
      }
      publishStatus(id, goal, TaskStatus.State.FAILED, "分析任务提交失败，请稍后重试", TaskStage.DISPATCH_FAILED);
      return SubmissionResult.FAILED;
    }
    publishStatus(id, goal, TaskStatus.State.QUEUED, "任务已进入异步分析队列", TaskStage.QUEUED);
    runs.dispatch(msg);
    return SubmissionResult.ACCEPTED;
  }

  private void publishStatus(
      Long mediaId, String goal, TaskStatus.State state, String message, TaskStage stage) {
    try {
      taskEventService.publishAnalysis(mediaId, goal, TaskStatus.of(state, message), stage);
    } catch (RuntimeException eventError) {
      log.warn("analysis_dispatch_event_failed mediaId={} stage={}", mediaId, stage, eventError);
    }
  }

  public boolean isActive(Long mediaId, String goal) {
    String goalDigest = AnalysisTaskKeys.goalDigest(goal);
    return runs.active(AnalysisTaskKeys.active(AnalysisTaskKeys.mediaScope(mediaId), goalDigest));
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
