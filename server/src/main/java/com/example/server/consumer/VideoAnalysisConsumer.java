package com.example.server.consumer;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisTaskMsg;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.service.AgentCheckpointService;
import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.AgentLoopService;
import com.example.server.service.AiService;
import com.example.server.service.FailedAnalysisTaskService;
import com.example.server.service.MediaService;
import com.example.server.service.TaskEventService;
import com.example.server.utils.AnalysisTaskKeys;
import java.time.Duration;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.core.RocketMQPushConsumerLifecycleListener;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
@RocketMQMessageListener(
    topic = "${rocketmq.topic.video-analysis:video-analysis-topic}",
    consumerGroup = "${rocketmq.consumer.group:video-analysis-group}",
    // maxReconsumeTimes 计的是「重投次数」，2 次重投 = 最多 3 次投递，与下面的
    // MAX_DELIVERY_ATTEMPTS（计投递次数）对齐。不设的话，一旦异常发生在 Redis 计数之前，
    // 应用侧上限失效，会退化成 MQ 默认的 16 次重投空转。
    //
    // Worker concurrency is configured together in prepareStart before the consumer starts.
    maxReconsumeTimes = 2)
public class VideoAnalysisConsumer
    implements RocketMQListener<AnalysisTaskMsg>, RocketMQPushConsumerLifecycleListener {

  private static final Logger log = LoggerFactory.getLogger(VideoAnalysisConsumer.class);

  /** 应用级投递上限，需与注解上的 maxReconsumeTimes 保持一致。 */
  private static final int MAX_DELIVERY_ATTEMPTS = 3;

  private static final long CONTENT_LOCK_MAX_MS = TimeUnit.SECONDS.toMillis(30);

  /** cause 链遍历深度上限，防御异常自引用导致的死循环。 */
  private static final int MAX_CAUSE_DEPTH = 16;

  private final com.example.server.service.AnalysisRuns runs;
  private final AiService aiService;
  private final RedissonClient redissonClient;
  private final StringRedisTemplate redisTemplate;
  private final AgentCheckpointService checkpointService;
  private final RocketMQTemplate rocketMQTemplate;
  private final FailedAnalysisTaskService failedTaskService;
  private final MediaService mediaService;
  private final TaskEventService taskEventService;
  private final com.example.server.service.GuideFrameRenderer frameRenderer;
  private final String deadLetterTopic;
  private final int workerConcurrency;

  public VideoAnalysisConsumer(
      com.example.server.service.AnalysisRuns runs,
      AiService aiService,
      RedissonClient redissonClient,
      StringRedisTemplate redisTemplate,
      AgentCheckpointService checkpointService,
      RocketMQTemplate rocketMQTemplate,
      FailedAnalysisTaskService failedTaskService,
      MediaService mediaService,
      TaskEventService taskEventService,
      String deadLetterTopic,
      int workerConcurrency) {
    this(
        runs,
        aiService,
        redissonClient,
        redisTemplate,
        checkpointService,
        rocketMQTemplate,
        failedTaskService,
        mediaService,
        taskEventService,
        null,
        deadLetterTopic,
        workerConcurrency);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public VideoAnalysisConsumer(
      com.example.server.service.AnalysisRuns runs,
      AiService aiService,
      RedissonClient redissonClient,
      StringRedisTemplate redisTemplate,
      AgentCheckpointService checkpointService,
      RocketMQTemplate rocketMQTemplate,
      FailedAnalysisTaskService failedTaskService,
      MediaService mediaService,
      TaskEventService taskEventService,
      com.example.server.service.GuideFrameRenderer frameRenderer,
      @Value("${rocketmq.topic.video-analysis-dead:video-analysis-dead-topic}")
          String deadLetterTopic,
      @Value("${rocketmq.consumer.concurrency:2}") int workerConcurrency) {
    if (workerConcurrency < 1)
      throw new IllegalArgumentException("Worker concurrency must be positive");
    this.runs = runs;
    this.aiService = aiService;
    this.redissonClient = redissonClient;
    this.redisTemplate = redisTemplate;
    this.checkpointService = checkpointService;
    this.rocketMQTemplate = rocketMQTemplate;
    this.failedTaskService = failedTaskService;
    this.mediaService = mediaService;
    this.taskEventService = taskEventService;
    this.frameRenderer = frameRenderer;
    this.deadLetterTopic = deadLetterTopic;
    this.workerConcurrency = workerConcurrency;
  }

  @Override
  public void prepareStart(DefaultMQPushConsumer consumer) {
    consumer.setConsumeThreadMin(workerConcurrency);
    consumer.setConsumeThreadMax(workerConcurrency);
  }

  @Override
  public void onMessage(AnalysisTaskMsg msg) {
    try (var scope =
        new com.example.server.config.TraceScope(
            msg == null ? null : msg.getTraceparent(), "analysis.consume")) {
      try {
        consume(msg);
      } finally {
        com.example.server.service.AnalysisRuns.clearClaim();
      }
    }
  }

  private void consume(AnalysisTaskMsg msg) {
    String rejection = rejectionReason(msg);
    if (rejection != null) {
      discardPoisonMessage(msg, rejection);
      return;
    }
    Long mediaId = msg.getMediaId();
    String contentHash = AnalysisTaskKeys.normalizeContentHash(mediaId, msg.getContentHash());
    String goalDigest = AnalysisTaskKeys.goalDigest(msg.getUserGoal());
    String taskScope = AnalysisTaskKeys.mediaScope(mediaId);
    String lockKey = AnalysisTaskKeys.lock(taskScope, goalDigest);
    String activeKey = AnalysisTaskKeys.active(taskScope, goalDigest);
    RLock lock = redissonClient.getLock(lockKey);
    RLock contentLock =
        !msg.isRevision() && !taskScope.equals(contentHash)
            ? redissonClient.getLock(AnalysisTaskKeys.lock(contentHash, goalDigest))
            : null;
    boolean acquired = false;
    boolean contentAcquired = false;
    boolean retainRun = false;
    long attempt = 0;
    try {
      acquired = lock.tryLock();
      if (!acquired) {
        log.info("video_analysis_skipped mediaId={} acquired={}", mediaId, acquired);
        return;
      }
      attempt = runs.begin(activeKey, msg.getRunId());
      if (attempt == 0) return;
      runs.bind(msg.getRunId(), (int) attempt);
      long deadline = runs.deadline(msg.getRunId());
      if (deadline > 0) msg.setDeadlineEpochMs(deadline);
      com.example.server.service.AnalysisRuns.checkControl();
      Long owner = mediaService.ownerId(mediaId);
      if (owner == null) return;
      String completedKey =
          AnalysisTaskKeys.completed(
              owner + ":" + checkpointService.version() + ":" + contentHash, goalDigest);
      if (attempt > MAX_DELIVERY_ATTEMPTS) throw new IllegalStateException("执行次数已达上限");
      if (contentLock != null) {
        long beforeWait = remainingTaskMillis(msg);
        contentAcquired =
            contentLock.tryLock(Math.min(CONTENT_LOCK_MAX_MS, beforeWait), TimeUnit.MILLISECONDS);
        if (!contentAcquired && beforeWait <= CONTENT_LOCK_MAX_MS)
          throw new AgentExecutionBudget.DeadlineExceededException("等待共享内容时已耗尽任务预算");
        remainingTaskMillis(msg);
        if (!contentAcquired) throw new IllegalStateException("等待共享内容超时");
      }
      taskEventService.publishAnalysis(
          mediaId,
          msg.getUserGoal(),
          TaskStatus.of(TaskStatus.State.PROCESSING, "视频分析任务开始执行"),
          TaskStage.CONSUMING);
      boolean revision =
          msg.isRevision() || checkpointService.hasStagedRevision(mediaId, msg.getUserGoal());
      if (AnalysisTaskMsg.PREPARE.equals(msg.getAction())) {
        saveStage(mediaId, msg.getUserGoal(), TaskStage.VIDEO_CONTEXT);
        try (var budget = AgentExecutionBudget.open(remainingTaskMillis(msg))) {
          aiService.prepare(mediaId);
          saveStage(mediaId, msg.getUserGoal(), TaskStage.COMPLETED);
        }
        return;
      }
      if (revision) {
        if (!checkpointService.beginStagedRevision(mediaId, msg.getUserGoal())) {
          // The revision marker is removed after success. A broker redelivery after
          // that point must acknowledge the saved result instead of retrying forever.
          AgentState completed = checkpointService.loadResult(mediaId, msg.getUserGoal());
          if (completed != null && completed.result() != null) {
            taskEventService.publishAnalysis(
                mediaId,
                msg.getUserGoal(),
                completedStatus(mediaId, completed),
                TaskStage.COMPLETED);
            return;
          }
          throw new IllegalStateException("修订任务状态不存在，等待消息队列重试");
        }
        // 个人修订仅在共享成稿键恰好指向本 mediaId 时才清除,避免误清或污染其他用户的标准共享成稿。
        if (String.valueOf(mediaId).equals(redisTemplate.opsForValue().get(completedKey))) {
          redisTemplate.delete(completedKey);
        }
      } else if (checkpointService.notebook(mediaId, msg.getUserGoal()) == null
          && com.example.server.service.AnalysisRuns.steering().isEmpty()) {
        String completedMediaId = redisTemplate.opsForValue().get(completedKey);
        if (completedMediaId != null) {
          Long sourceMediaId = parseMediaId(completedMediaId, completedKey);
          AgentState reusable =
              sourceMediaId == null
                  ? null
                  : checkpointService.loadResult(sourceMediaId, msg.getUserGoal());
          if (reusable != null
              && reusable.result() != null
              && aiService.reuseResult(mediaId, sourceMediaId, reusable)) {
            taskEventService.publishAnalysis(
                mediaId,
                msg.getUserGoal(),
                completedStatus(mediaId, reusable),
                TaskStage.COMPLETED_REUSED);
            log.info("video_analysis_reused mediaId={} sourceMediaId={}", mediaId, sourceMediaId);
            return;
          }
          redisTemplate.delete(completedKey);
        }
      }
      saveStage(mediaId, msg.getUserGoal(), TaskStage.CONSUMING);
      try (var budget = AgentExecutionBudget.open(remainingTaskMillis(msg))) {
        aiService.asyncAnalyze(mediaId, msg.getUserGoal());
      }

      if (!mediaService.exists(mediaId)) {
        mediaService.purgeRuntimeArtifacts(mediaId);
        log.info("video_analysis_cleanup_after_media_deleted mediaId={}", mediaId);
        return;
      }

      AgentState completed = checkpointService.loadResult(mediaId, msg.getUserGoal());
      if (completed == null || completed.result() == null)
        throw new IllegalStateException("分析结束但结果未持久化");
      if (revision) {
        checkpointService.completeStagedRevision(mediaId, msg.getUserGoal());
      } else if (com.example.server.service.AnalysisRuns.steering().isEmpty()
          && !checkpointService.personalized(mediaId, msg.getUserGoal())) {
        redisTemplate.opsForValue().set(completedKey, String.valueOf(mediaId), Duration.ofDays(7));
      }
      {
        taskEventService.publishAnalysis(
            mediaId, msg.getUserGoal(), completedStatus(mediaId, completed), TaskStage.COMPLETED);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      retainRun = true;
      throw new IllegalStateException("等待共享分析结果时被中断，交由消息队列重试", e);
    } catch (com.example.server.service.AnalysisRuns.Stop stop) {
      TaskStage stage = stop.cancel ? TaskStage.CANCELLED : TaskStage.PAUSED;
      checkpointService.stop(mediaId, msg.getUserGoal(), stop.cancel);
      taskEventService.publishAnalysis(
          mediaId,
          msg.getUserGoal(),
          TaskStatus.of(
              stop.cancel ? TaskStatus.State.CANCELLED : TaskStatus.State.PAUSED,
              stop.getMessage()),
          stage);
      return;
    } catch (AgentLoopService.BudgetExceededException
        | AgentExecutionBudget.DeadlineExceededException e) {
      retainRun = true;
      if (!failedTaskService.recordAndFinish(
          msg,
          attempt,
          e,
          false,
          () ->
              checkpointService.saveStage(mediaId, msg.getUserGoal(), TaskStage.BUDGET_EXHAUSTED)))
        return;
      taskEventService.publishAnalysis(
          mediaId,
          msg.getUserGoal(),
          TaskStatus.of(TaskStatus.State.PARTIAL, e.getMessage()),
          TaskStage.BUDGET_EXHAUSTED);
      log.warn("video_analysis_budget_exhausted mediaId={} reason={}", mediaId, e.getMessage());
      return;
    } catch (Exception e) {
      // 参数非法、资源不存在、越权这类失败重投多少次都一样，直接收敛到失败台账，
      // 不再浪费两轮完整的 ASR + LLM 流水线。
      var blocked = com.example.server.service.InferenceBlocked.find(e);
      if (blocked != null && acquired && attempt > 0) {
        // End this run atomically with the status. A manual retry can reuse good segments.
        retainRun = true;
        if (!failedTaskService.recordAndFinish(
            msg,
            attempt,
            blocked,
            false,
            () -> checkpointService.saveStage(mediaId, msg.getUserGoal(), blocked.stage()))) return;
        taskEventService.publishAnalysis(
            mediaId,
            msg.getUserGoal(),
            TaskStatus.of(TaskStatus.State.FAILED, blocked.getMessage()),
            blocked.stage());
        log.warn("inference_stopped mediaId={} stage={}", mediaId, blocked.stage());
        return;
      }
      boolean permanent = isPermanentFailure(e);
      if (!permanent && acquired && attempt > 0 && attempt < MAX_DELIVERY_ATTEMPTS) {
        // 重试期间 active 不能掉，不然前端会以为任务结束，又塞进来一份相同工作。
        retainRun = true;
        com.example.server.service.OperationCounter.RETRIES.increment();
        saveStage(mediaId, msg.getUserGoal(), TaskStage.RETRYING);
        taskEventService.publishAnalysis(
            mediaId,
            msg.getUserGoal(),
            TaskStatus.of(TaskStatus.State.PROCESSING, "本次执行失败，等待消息队列重试"),
            TaskStage.RETRYING);
        log.warn("video_analysis_retry_scheduled mediaId={} attempt={}", mediaId, attempt, e);
        throw new IllegalStateException("视频分析消费失败，交由 RocketMQ 重试", e);
      }
      if (acquired && (permanent || attempt >= MAX_DELIVERY_ATTEMPTS)) {
        try {
          // The DB ledger is authoritative even if the optional dead-letter copy fails.
          retainRun = true;
          if (!failedTaskService.recordAndFinish(
              msg,
              attempt,
              e,
              false,
              () ->
                  checkpointService.saveStage(mediaId, msg.getUserGoal(), TaskStage.DEAD_LETTERED)))
            return;
          try {
            rocketMQTemplate.convertAndSend(deadLetterTopic, msg);
          } catch (RuntimeException unavailable) {
            com.example.server.service.OperationCounter.DEAD_COPY_ERRORS.increment();
            log.warn("dead_letter_copy_unavailable mediaId={}", mediaId, unavailable);
          }
          taskEventService.publishAnalysis(
              mediaId,
              msg.getUserGoal(),
              TaskStatus.of(TaskStatus.State.FAILED, "分析失败，已进入人工处理队列"),
              TaskStage.DEAD_LETTERED);
          log.error(
              "video_analysis_dead_lettered mediaId={} attempts={} permanent={}",
              mediaId,
              attempt,
              permanent,
              e);
          return;
        } catch (RuntimeException deadLetterError) {
          retainRun = true;
          deadLetterError.addSuppressed(e);
          log.error(
              "video_analysis_failure_persistence_failed mediaId={}", mediaId, deadLetterError);
          throw deadLetterError;
        }
      }
      log.error("video_analysis_consume_failed mediaId={}", mediaId, e);
      throw new IllegalStateException("视频分析消费失败", e);
    } finally {
      if (acquired) {
        try {
          if (!retainRun && attempt > 0) {
            runs.finish(msg.getRunId());
          }
        } catch (RuntimeException cleanupError) {
          // A transient cache failure must not skip unlock: the watchdog would keep
          // renewing this lock and prevent later consumers from making progress.
          log.warn("video_analysis_active_cleanup_failed mediaId={}", mediaId, cleanupError);
        } finally {
          try {
            if (contentAcquired && contentLock.isHeldByCurrentThread()) contentLock.unlock();
          } finally {
            if (lock.isHeldByCurrentThread()) lock.unlock();
          }
        }
      }
    }
  }

  /** 结构性校验：返回拒绝原因，合法则返回 null。 */
  private String rejectionReason(AnalysisTaskMsg msg) {
    if (msg == null) return "消息体为空";
    if (msg.getRunId() == null || msg.getRunId().isBlank()) return "缺少 runId";
    if (msg.getMediaId() == null) return "缺少 mediaId";
    if (msg.getUserGoal() == null || msg.getUserGoal().isBlank()) return "缺少分析目标";
    if (!msg.hasSupportedAction()) return "不支持的 action=" + msg.getAction();
    return null;
  }

  /**
   * 毒消息收敛。结构性非法的消息重投多少次都不会变好，因此落台账 + 转投失败主题后正常返回 （相当于 ACK）。这一步是必需的：原先校验失败直接抛出，既不进 catch 也不进
   * finally， 会被 Broker 按默认次数反复重投，且台账、任务事件、日志三处都看不到它。
   *
   * <p>确认的前提是「至少留下了一条可追溯记录」：台账与失败主题只要有一个写成功就可以确认， 两个都失败则必须拒绝确认，否则消息会被静默丢弃且无处可查。
   */
  private void discardPoisonMessage(AnalysisTaskMsg msg, String reason) {
    log.error("video_analysis_poison_message reason={} payload={}", reason, describe(msg));
    if (msg == null) return;

    IllegalArgumentException error =
        new IllegalArgumentException("invalid video analysis message: " + reason);
    boolean recorded = false;
    boolean deadLettered = false;
    try {
      failedTaskService.record(msg, 0, error);
      recorded = true;
    } catch (RuntimeException recordError) {
      log.error("poison_message_record_failed payload={}", describe(msg), recordError);
    }
    try {
      rocketMQTemplate.convertAndSend(deadLetterTopic, msg);
      deadLettered = true;
    } catch (RuntimeException dispatchError) {
      log.error("poison_message_dead_letter_failed payload={}", describe(msg), dispatchError);
    }

    if (!recorded && !deadLettered) {
      // 台账与失败主题双双不可用（例如 DB 与 Broker 同时故障）时，确认消息等于把它彻底丢掉：
      // 既没有台账可查、也没有失败主题可捞。此处必须拒绝确认，让 RocketMQ 重投，
      // 等依赖恢复后再收敛。同时不清理幂等键，任务对用户仍保持“处理中”而不是凭空消失。
      throw new IllegalStateException("毒消息无法收敛：失败台账与失败主题均不可用，拒绝确认以避免消息丢失", error);
    }
    if (msg.getRunId() != null) runs.finish(msg.getRunId());
  }

  private String describe(AnalysisTaskMsg msg) {
    if (msg == null) return "null";
    return "mediaId="
        + msg.getMediaId()
        + " action="
        + msg.getAction()
        + " contentHash="
        + msg.getContentHash()
        + " goalLength="
        + (msg.getUserGoal() == null ? 0 : msg.getUserGoal().length());
  }

  private static long remainingTaskMillis(AnalysisTaskMsg msg) {
    if (msg.getDeadlineEpochMs() <= 0) return TimeUnit.MINUTES.toMillis(75);
    long left = msg.getDeadlineEpochMs() - System.currentTimeMillis();
    if (left <= 0) throw new AgentExecutionBudget.DeadlineExceededException("任务已超过总时限");
    return left;
  }

  /**
   * 判断是否为「重投也不会成功」的失败。必须沿 cause 链向下找： AiService / VideoContextService / TranscriptionService
   * 会把根因层层包进 IllegalStateException，只看最外层异常类型什么都判断不出来。
   */
  private boolean isPermanentFailure(Throwable error) {
    Throwable current = error;
    for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
      // 含 NumberFormatException：解析脏数据是确定性失败，重投拿到的还是同一份数据，
      // 不会自愈，因此同样按永久失败收敛。
      if (current instanceof IllegalArgumentException
          || current instanceof SecurityException
          || current instanceof NoSuchElementException) {
        return true;
      }
      if (current.getCause() == current) break;
      current = current.getCause();
    }
    return false;
  }

  private Long parseMediaId(String value, String completedKey) {
    try {
      return Long.valueOf(value);
    } catch (NumberFormatException e) {
      redisTemplate.delete(completedKey);
      log.warn("invalid_completed_media_reference key={} value={}", completedKey, value);
      return null;
    }
  }

  private TaskStatus completedStatus(Long mediaId, AgentState state) {
    return frameRenderer == null
        ? TaskStatus.completed(state)
        : frameRenderer.renderCompleted(mediaId, state);
  }

  private void saveStage(Long mediaId, String goal, TaskStage stage) {
    try {
      checkpointService.saveStage(mediaId, goal, stage);
    } catch (RuntimeException e) {
      log.warn("analysis_stage_checkpoint_failed mediaId={} stage={}", mediaId, stage, e);
    }
  }
}
