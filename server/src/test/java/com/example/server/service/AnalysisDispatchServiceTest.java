package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class AnalysisDispatchServiceTest {
  @Test
  void evenImmediateConsumerCompletionCannotBeFollowedByAQueuedEvent() {
    Fixture fixture = fixture();
    java.util.List<TaskStage> stages = new java.util.ArrayList<>();
    doAnswer(
            call -> {
              stages.add(call.getArgument(4));
              return null;
            })
        .when(fixture.events)
        .publishAnalysis(anyLong(), anyString(), any(), any(), any());
    doAnswer(
            call -> {
              fixture.events.publishAnalysis(
                  7L,
                  "goal",
                  AnalysisMode.GENERAL,
                  TaskStatus.completed("done"),
                  TaskStage.COMPLETED);
              return null;
            })
        .when(fixture.runs)
        .dispatch(any(AnalysisTaskMsg.class));
    assertEquals(
        AnalysisDispatchService.SubmissionResult.ACCEPTED,
        fixture.service.submit(media(), "goal", null));
    assertEquals(java.util.List.of(TaskStage.QUEUED, TaskStage.COMPLETED), stages);
  }

  @Test
  void failedTransactionIsVisibleAndDoesNotDispatch() {
    var fixture = fixture();
    doThrow(new IllegalStateException("DB failure"))
        .when(fixture.runs)
        .create(anyString(), any(), any(), isNull());
    assertEquals(
        AnalysisDispatchService.SubmissionResult.FAILED,
        fixture.service.submit(media(), "goal", null));
    verify(fixture.checkpoints)
        .saveStage(7L, "goal", AnalysisMode.GENERAL, TaskStage.DISPATCH_FAILED);
    verify(fixture.runs, never()).dispatch(any());
  }

  @Test
  void notificationFailureDoesNotPreventDispatch() {
    Fixture fixture = fixture();
    doThrow(new IllegalStateException("event transport unavailable"))
        .when(fixture.events)
        .publishAnalysis(anyLong(), anyString(), any(), any(), any());
    assertEquals(
        AnalysisDispatchService.SubmissionResult.ACCEPTED,
        fixture.service.submit(media(), "goal", null));
    verify(fixture.runs).dispatch(any(AnalysisTaskMsg.class));
  }

  private Fixture fixture() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    doReturn(1L)
        .when(redis)
        .execute(
            any(org.springframework.data.redis.core.script.RedisScript.class),
            anyList(),
            any(Object[].class));
    var runs = mock(AnalysisRuns.class);
    var events = mock(TaskEventService.class);
    var checkpoints = mock(AgentCheckpointService.class);
    return new Fixture(
        new AnalysisDispatchService(
            mock(AiService.class), mock(MediaService.class), redis, runs, events, checkpoints),
        runs,
        events,
        checkpoints);
  }

  private MediaFile media() {
    MediaFile media = new MediaFile();
    media.setId(7L);
    media.setUserId(1L);
    return media;
  }

  private record Fixture(
      AnalysisDispatchService service,
      AnalysisRuns runs,
      TaskEventService events,
      AgentCheckpointService checkpoints) {}

  @Test
  void identicalContentInDifferentMediaRecordsGetsIndependentTasksButSameMediaCannotOverlap() {
    var f = fixture();
    var dispatch = f.service;
    var active = new java.util.HashSet<String>();
    when(f.runs.active(anyString())).thenAnswer(c -> active.contains(c.getArgument(0)));
    doAnswer(
            c -> {
              active.add(c.getArgument(0));
              return null;
            })
        .when(f.runs)
        .create(anyString(), any(), any(), isNull());
    MediaFile first = new MediaFile();
    first.setId(7L);
    first.setUserId(1L);
    MediaFile second = new MediaFile();
    second.setId(8L);
    second.setUserId(2L);

    assertEquals(
        AnalysisDispatchService.SubmissionResult.ACCEPTED, dispatch.submit(first, "goal", null));
    assertFalse(dispatch.isActive(8L, "goal"));
    assertEquals(
        AnalysisDispatchService.SubmissionResult.ACCEPTED, dispatch.submit(second, "goal", null));
    assertEquals(
        AnalysisDispatchService.SubmissionResult.DUPLICATE, dispatch.submit(first, "goal", null));
    AgentFeedback revision = mock(AgentFeedback.class);
    assertEquals(
        AnalysisDispatchService.SubmissionResult.DUPLICATE,
        dispatch.submit(first, "goal", revision));
    assertTrue(dispatch.isActive(7L, "goal"));
    assertTrue(dispatch.isActive(8L, "goal"));
    verify(f.runs, times(2)).dispatch(any());
  }

  @Test
  void sameRequestReturnsOriginalRunAndRejectsChangedModeWithoutCharging() {
    var f = fixture();
    String key =
        com.example.server.utils.AnalysisTaskKeys.active(
            "media-7", com.example.server.utils.AnalysisTaskKeys.goalDigest("goal"));
    when(f.runs.receipt(1L, "request")).thenReturn(new AnalysisRuns.Receipt(key, "run"));
    assertEquals("run", f.service.lookup(media(), "goal", AnalysisMode.GENERAL, "request"));
    assertThrows(
        com.example.server.exception.BusinessException.class,
        () -> f.service.lookup(media(), "goal", AnalysisMode.LEARNING, "request"));
    verify(f.runs, never()).create(anyString(), any(), any(), any());
  }

  @Test
  void analysisRunsUsesFifteenMinuteLeaseHeartbeatRenewalAndTieredRetryBackoff() throws Exception {
    var db = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var mq = mock(org.apache.rocketmq.spring.core.RocketMQTemplate.class);
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var runs = new AnalysisRuns(db, mapper, mq, "analysis-topic");

    when(db.update(contains("INTERVAL 15 MINUTE"), eq("task-k"), eq("run-1"))).thenReturn(1);
    when(db.queryForObject(anyString(), eq(Integer.class), eq("run-1"))).thenReturn(1);
    assertEquals(1, runs.begin("task-k", "run-1"));

    runs.bind("run-1", 1);
    try {
      // Immediate unforced renew is throttled; forced renew updates lease.
      AnalysisRuns.renewCurrent(false);
      verify(db, never()).update(contains("WHERE run_id=? AND attempts=?"), eq("run-1"), eq(1));
      AnalysisRuns.renewCurrent(true);
      verify(db, times(1)).update(contains("INTERVAL 15 MINUTE"), eq("run-1"), eq(1));
    } finally {
      AnalysisRuns.clearClaim();
    }

    var unclaimedMsg = new AnalysisTaskMsg(7L, AnalysisTaskMsg.START_ANALYSIS, "h1", "g1");
    unclaimedMsg.setRunId("r-unclaimed");
    var claimedMsg = new AnalysisTaskMsg(8L, AnalysisTaskMsg.START_ANALYSIS, "h2", "g2");
    claimedMsg.setRunId("r-claimed");
    when(db.queryForList(contains("attempts")))
        .thenReturn(
            java.util.List.of(
                java.util.Map.of(
                    "run_id",
                    "r-unclaimed",
                    "attempts",
                    0,
                    "payload",
                    mapper.writeValueAsString(unclaimedMsg)),
                java.util.Map.of(
                    "run_id",
                    "r-claimed",
                    "attempts",
                    1,
                    "payload",
                    mapper.writeValueAsString(claimedMsg))));
    when(db.update(
            contains("INTERVAL 1 MINUTE WHERE run_id=? AND next_send<=NOW(3)"), eq("r-unclaimed")))
        .thenReturn(1);
    when(db.update(
            contains("INTERVAL 5 MINUTE WHERE run_id=? AND next_send<=NOW(3)"), eq("r-claimed")))
        .thenReturn(1);

    runs.retry();

    verify(db)
        .update(
            contains("INTERVAL 1 MINUTE WHERE run_id=? AND next_send<=NOW(3)"), eq("r-unclaimed"));
    verify(db)
        .update(
            contains("INTERVAL 5 MINUTE WHERE run_id=? AND next_send<=NOW(3)"), eq("r-claimed"));
    verify(mq, times(2)).convertAndSend(eq("analysis-topic"), any(AnalysisTaskMsg.class));
  }
}
