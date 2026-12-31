package com.example.server.consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.service.*;
import com.example.server.utils.AnalysisTaskKeys;
import java.util.List;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class VideoAnalysisConsumerTest {
  @Test
  void workerConcurrencyIsBoundedBeforeStartingTheBrokerConsumer() {
    org.apache.rocketmq.client.consumer.DefaultMQPushConsumer brokerConsumer =
        mock(org.apache.rocketmq.client.consumer.DefaultMQPushConsumer.class);
    consumer.prepareStart(brokerConsumer);
    verify(brokerConsumer).setConsumeThreadMin(2);
    verify(brokerConsumer).setConsumeThreadMax(2);
  }

  private final AiService ai = mock(AiService.class);
  private final AnalysisRuns runs = mock(AnalysisRuns.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
  private final MediaService media = mock(MediaService.class);
  private final TaskEventService events = mock(TaskEventService.class);
  private final RocketMQTemplate mq = mock(RocketMQTemplate.class);
  private final RLock lock = mock(RLock.class);
  private final RedissonClient redisson = mock(RedissonClient.class);
  private final ValueOperations<String, String> values = mock(ValueOperations.class);
  private VideoAnalysisConsumer consumer;

  private AnalysisTaskMsg runMessage(String action, String hash) {
    var msg = new AnalysisTaskMsg(7L, action, hash, "goal");
    msg.setRunId("test-run");
    return msg;
  }

  @Test
  void preparationNeverGeneratesADocument() {
    var msg = runMessage(AnalysisTaskMsg.PREPARE, "media-7");
    msg.setUserGoal(AnalysisTaskMsg.PREPARE_KEY);
    consumer.onMessage(msg);
    verify(ai).prepare(7L);
    verify(ai, never()).asyncAnalyze(anyLong(), anyString());
    verify(runs).finish("test-run");
  }

  @Test
  void rejectUntrackedMessage() {
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "media-7", "goal");
    consumer.onMessage(msg);
    verifyNoInteractions(ai);
    verify(failures).record(eq(msg), eq(0L), any());
  }

  @Test
  void circuitEndsPreparationWithoutRequeue() {
    var msg = runMessage(AnalysisTaskMsg.PREPARE, "media-7");
    msg.setUserGoal(AnalysisTaskMsg.PREPARE_KEY);
    var blocked = new com.example.server.service.InferenceBlocked(TaskStage.MODEL_MEMORY);
    doThrow(new IllegalStateException("branch", blocked)).when(ai).prepare(7L);
    when(failures.recordAndFinish(eq(msg), eq(1L), eq(blocked), eq(false), any(Runnable.class)))
        .thenAnswer(
            call -> {
              call.getArgument(4, Runnable.class).run();
              return true;
            });
    assertDoesNotThrow(() -> consumer.onMessage(msg));
    verify(checkpoints).saveStage(7L, AnalysisTaskMsg.PREPARE_KEY, TaskStage.MODEL_MEMORY);
    verify(events)
        .publishAnalysis(
            eq(7L),
            eq(AnalysisTaskMsg.PREPARE_KEY),
            argThat(v -> v.state() == TaskStatus.State.FAILED && v.message().contains("内存")),
            eq(TaskStage.MODEL_MEMORY));
    verifyNoInteractions(mq);
  }

  @BeforeEach
  void setUp() {
    when(media.ownerId(7L)).thenReturn(11L);
    when(checkpoints.version()).thenReturn("v3");
    when(redisson.getLock(anyString())).thenReturn(lock);
    when(lock.tryLock()).thenReturn(true);
    when(lock.isHeldByCurrentThread()).thenReturn(true);
    when(redis.opsForValue()).thenReturn(values);
    when(runs.begin(anyString(), eq("test-run"))).thenReturn(1);
    consumer =
        new VideoAnalysisConsumer(
            runs, ai, redisson, redis, checkpoints, mq, failures, media, events, "dead-letter", 2);
  }

  @Test
  void mediaDeadlineFinishesRunWithoutRequestingRedelivery() {
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "media-7", "goal");
    msg.setRunId("run-7");
    when(runs.begin(anyString(), eq("run-7"))).thenReturn(1);
    when(media.exists(7L)).thenReturn(true);
    doThrow(new AgentExecutionBudget.DeadlineExceededException("expired"))
        .when(ai)
        .asyncAnalyze(7L, "goal");

    when(failures.recordAndFinish(
            eq(msg),
            eq(1L),
            isA(AgentExecutionBudget.DeadlineExceededException.class),
            eq(false),
            any(Runnable.class)))
        .thenAnswer(
            call -> {
              call.getArgument(4, Runnable.class).run();
              return true;
            });
    assertDoesNotThrow(() -> consumer.onMessage(msg));

    verify(checkpoints).saveStage(7L, "goal", TaskStage.BUDGET_EXHAUSTED);
    verify(failures)
        .recordAndFinish(
            eq(msg),
            eq(1L),
            isA(AgentExecutionBudget.DeadlineExceededException.class),
            eq(false),
            any(Runnable.class));
    verify(runs, never()).finish(anyString());
    verify(events)
        .publishAnalysis(
            eq(7L),
            eq("goal"),
            argThat(status -> status.state() == TaskStatus.State.PARTIAL),
            eq(TaskStage.BUDGET_EXHAUSTED));
    verify(lock).unlock();
    verifyNoInteractions(mq);
  }

  @Test
  void distinctMediaWaitsForSharedContentThenReceivesItsOwnResult() throws Exception {
    String hash = "a".repeat(32);
    String digest = AnalysisTaskKeys.goalDigest("goal");
    RLock contentLock = mock(RLock.class);
    when(redisson.getLock(AnalysisTaskKeys.lock(hash, digest))).thenReturn(contentLock);
    when(contentLock.isHeldByCurrentThread()).thenReturn(true);
    when(media.exists(7L)).thenReturn(true);
    AgentState result =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("shared", List.of("done"), List.of(), List.of(), List.of()),
            null,
            1);
    when(contentLock.tryLock(30000, java.util.concurrent.TimeUnit.MILLISECONDS)).thenReturn(true);
    when(values.get(AnalysisTaskKeys.completed("11:v3:" + hash, digest))).thenReturn("6");
    when(checkpoints.loadResult(7L, "goal")).thenReturn(result);
    consumer.onMessage(runMessage(AnalysisTaskMsg.START_ANALYSIS, hash));
    var ordered = inOrder(contentLock, ai);
    ordered.verify(contentLock).tryLock(30000, java.util.concurrent.TimeUnit.MILLISECONDS);
    ordered.verify(ai).asyncAnalyze(7L, "goal");
    verify(ai, never()).reuseResult(anyLong(), anyLong(), any());
    verify(runs).finish("test-run");
    verify(contentLock).unlock();
    verify(lock).unlock();
  }

  @Test
  void interruptionWhileWaitingRetainsTaskForRetryAndReleasesOnlyOwnedLocks() throws Exception {
    String hash = "a".repeat(32);
    RLock contentLock = mock(RLock.class);
    when(redisson.getLock(AnalysisTaskKeys.lock(hash, AnalysisTaskKeys.goalDigest("goal"))))
        .thenReturn(contentLock);
    when(media.exists(7L)).thenReturn(true);
    doThrow(new InterruptedException())
        .when(contentLock)
        .tryLock(30000, java.util.concurrent.TimeUnit.MILLISECONDS);
    try {
      assertThrows(
          IllegalStateException.class,
          () -> consumer.onMessage(runMessage(AnalysisTaskMsg.START_ANALYSIS, hash)));
      assertTrue(Thread.currentThread().isInterrupted());
      verify(redis, never()).delete(anyCollection());
      verify(lock).unlock();
      verify(contentLock, never()).unlock();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void releasesWatchdogLockEvenWhenRunCleanupFails() {
    doThrow(new IllegalStateException("DB unavailable")).when(runs).finish("test-run");
    assertDoesNotThrow(
        () -> consumer.onMessage(runMessage(AnalysisTaskMsg.START_ANALYSIS, "hash")));
    verify(lock).unlock();
  }

  @Test
  void completedRevisionRedeliveryPublishesSavedResultWithoutRerunning() {
    when(media.exists(7L)).thenReturn(true);
    AgentState result =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("result", List.of("done"), List.of(), List.of(), List.of()),
            null,
            1);
    when(checkpoints.loadResult(7L, "goal")).thenReturn(result);
    assertDoesNotThrow(
        () -> consumer.onMessage(runMessage(AnalysisTaskMsg.REVISE_ANALYSIS, "hash")));
    verify(events)
        .publishAnalysis(
            eq(7L),
            eq("goal"),
            argThat(status -> status.state() == TaskStatus.State.COMPLETED),
            eq(TaskStage.COMPLETED));
    verify(ai, never()).asyncAnalyze(anyLong(), anyString());
    verifyNoInteractions(mq);
    verify(lock).unlock();
  }

  @Test
  void revisionWithoutMarkerOrResultStillRetriesInsteadOfReportingSuccess() {
    when(media.exists(7L)).thenReturn(true);
    assertThrows(
        IllegalStateException.class,
        () -> consumer.onMessage(runMessage(AnalysisTaskMsg.REVISE_ANALYSIS, "hash")));
    verify(events, never())
        .publishAnalysis(
            anyLong(),
            anyString(),
            argThat(status -> status.state() == TaskStatus.State.COMPLETED),
            any());
    verify(lock).unlock();
  }

  private final FailedAnalysisTaskService failures = mock(FailedAnalysisTaskService.class);

  @Test
  void retainsRunWhenFailureLedgerIsUnavailable() {
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "media-7", "goal");
    msg.setRunId("run");
    when(media.exists(7L)).thenReturn(true);
    when(runs.begin(anyString(), eq("run"))).thenReturn(3);
    when(failures.recordAndFinish(eq(msg), eq(3L), any(), eq(false), any()))
        .thenThrow(new IllegalStateException("ledger"));
    assertThrows(IllegalStateException.class, () -> consumer.onMessage(msg));
    verify(runs, never()).finish(anyString());
    verifyNoInteractions(mq);
    verify(lock).unlock();
  }

  @Test
  void staleRunDoesNotTouchMediaOrSpendBudget() {
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "media-7", "goal");
    msg.setRunId("prior");
    consumer.onMessage(msg);
    verifyNoInteractions(media, ai, events);
    verify(runs, never()).finish(anyString());
    verify(lock).unlock();
  }

  @Test
  void expiredAnalysisSkipsContentLockAndNeverRequeues() throws Exception {
    var hash = "b".repeat(32);
    var content = mock(RLock.class);
    when(redisson.getLock(AnalysisTaskKeys.lock(hash, AnalysisTaskKeys.goalDigest("goal"))))
        .thenReturn(content);
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, hash, "goal");
    msg.setRunId("expired");
    msg.setDeadlineEpochMs(1);
    when(media.exists(7L)).thenReturn(true);
    when(runs.begin(anyString(), eq("expired"))).thenReturn(1);
    assertDoesNotThrow(() -> consumer.onMessage(msg));
    verifyNoInteractions(content, ai, mq);
    verify(failures)
        .recordAndFinish(
            eq(msg),
            eq(1L),
            isA(AgentExecutionBudget.DeadlineExceededException.class),
            eq(false),
            any());
    verify(lock).unlock();
  }

  @Test
  void sharedLockWaitIsBoundedByRemainingRunTime() throws Exception {
    var hash = "c".repeat(32);
    var content = mock(RLock.class);
    when(redisson.getLock(AnalysisTaskKeys.lock(hash, AnalysisTaskKeys.goalDigest("goal"))))
        .thenReturn(content);
    var msg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, hash, "goal");
    msg.setRunId("bounded");
    when(media.exists(7L)).thenReturn(true);
    when(runs.begin(anyString(), eq("bounded"))).thenReturn(1);
    msg.setDeadlineEpochMs(System.currentTimeMillis() + 5000);
    assertDoesNotThrow(() -> consumer.onMessage(msg));
    verify(content)
        .tryLock(
            longThat(millis -> millis > 0 && millis <= 5000),
            eq(java.util.concurrent.TimeUnit.MILLISECONDS));
    verify(failures)
        .recordAndFinish(
            eq(msg),
            eq(1L),
            isA(AgentExecutionBudget.DeadlineExceededException.class),
            eq(false),
            any());
    verifyNoInteractions(ai, mq);
    verify(lock).unlock();
  }

  @Test
  void distinctMediaReusesCompletedResultForSameContentAndGoal() throws Exception {
    String hash = "d".repeat(32);
    String digest = AnalysisTaskKeys.goalDigest("goal");
    RLock contentLock = mock(RLock.class);
    when(redisson.getLock(AnalysisTaskKeys.lock(hash, digest))).thenReturn(contentLock);
    when(contentLock.isHeldByCurrentThread()).thenReturn(true);
    when(contentLock.tryLock(30000, java.util.concurrent.TimeUnit.MILLISECONDS)).thenReturn(true);
    when(media.exists(7L)).thenReturn(true);
    AgentState reusable =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("shared", List.of("done"), List.of(), List.of(), List.of()),
            null,
            1);
    when(values.get(AnalysisTaskKeys.completed("11:v3:" + hash, digest))).thenReturn("6");
    when(checkpoints.loadResult(6L, "goal")).thenReturn(reusable);
    when(ai.reuseResult(7L, 6L, reusable)).thenReturn(true);

    consumer.onMessage(runMessage(AnalysisTaskMsg.START_ANALYSIS, hash));

    verify(ai, never()).asyncAnalyze(anyLong(), anyString());
    verify(ai).reuseResult(7L, 6L, reusable);
    verify(events)
        .publishAnalysis(
            eq(7L),
            eq("goal"),
            argThat(status -> status.state() == TaskStatus.State.COMPLETED),
            eq(TaskStage.COMPLETED_REUSED));
    verify(contentLock).unlock();
    verify(lock).unlock();
  }

  @Test
  void personalRevisionDoesNotOverwriteSharedContentCompletedKey() {
    String hash = "e".repeat(32);
    String digest = AnalysisTaskKeys.goalDigest("goal");
    String sharedKey = AnalysisTaskKeys.completed("11:v3:" + hash, digest);
    when(media.exists(7L)).thenReturn(true);
    when(checkpoints.beginStagedRevision(7L, "goal")).thenReturn(true);
    when(values.get(sharedKey)).thenReturn("6");
    AgentState revised =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("revised", List.of("done"), List.of(), List.of(), List.of()),
            null,
            1);
    when(checkpoints.loadResult(7L, "goal")).thenReturn(revised);

    consumer.onMessage(runMessage(AnalysisTaskMsg.REVISE_ANALYSIS, hash));

    verify(ai).asyncAnalyze(7L, "goal");
    verify(checkpoints).completeStagedRevision(7L, "goal");
    verify(redis, never()).delete(sharedKey);
    verify(values, never()).set(eq(sharedKey), anyString(), any());
    verify(lock).unlock();
  }
}
