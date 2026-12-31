package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.example.server.dto.*;
import com.example.server.entity.MediaFile;
import com.example.server.mapper.MediaFileMapper;
import com.example.server.media.VideoContextService;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;

class AiServicePersistenceTest {
  @Test
  void contextLockWaitRespectsDeadlineAndPropagatesExpiryToConsumer() throws Exception {
    var mapper = mock(MediaFileMapper.class);
    var file = new MediaFile();
    file.setId(7L);
    when(mapper.selectById(7L)).thenReturn(file);
    var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
    when(redis.opsForValue().get(anyString())).thenReturn(null);
    var redisson = mock(RedissonClient.class);
    var lock = mock(RLock.class);
    when(redisson.getLock(anyString())).thenReturn(lock);
    when(lock.tryLock(250, TimeUnit.MILLISECONDS)).thenReturn(true);
    when(lock.isHeldByCurrentThread()).thenReturn(true);
    var contexts = mock(VideoContextService.class);
    var service =
        new AiService(
            mapper,
            contexts,
            mock(LongVideoContextService.class),
            mock(AgentLoopService.class),
            mock(AgentCheckpointService.class),
            mock(AgentTelemetry.class),
            mock(MediaService.class),
            mock(TaskEventService.class),
            redisson,
            redis);
    try (var budget = mockStatic(AgentExecutionBudget.class, CALLS_REAL_METHODS)) {
      budget
          .when(AgentExecutionBudget::remainingMillis)
          .thenReturn(250L)
          .thenThrow(new AgentExecutionBudget.DeadlineExceededException("expired"));
      assertThrows(
          AgentExecutionBudget.DeadlineExceededException.class,
          () -> service.asyncAnalyze(7L, "goal"));
    }
    verify(lock).tryLock(250, TimeUnit.MILLISECONDS);
    verify(lock).unlock();
    verifyNoInteractions(contexts);
  }

  @Test
  void deletedMediaCannotCreateFailureCheckpointsButStillReleasesItsTrace() {
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    AgentTelemetry telemetry = mock(AgentTelemetry.class);
    when(telemetry.start(7L, "goal")).thenReturn("trace");
    AiService service =
        new AiService(
            mock(MediaFileMapper.class),
            mock(VideoContextService.class),
            mock(LongVideoContextService.class),
            mock(AgentLoopService.class),
            checkpoints,
            telemetry,
            mock(MediaService.class),
            mock(TaskEventService.class),
            mock(RedissonClient.class),
            mock(StringRedisTemplate.class));
    assertThrows(IllegalStateException.class, () -> service.asyncAnalyze(7L, "goal"));
    verifyNoInteractions(checkpoints);
    verify(telemetry).flush("trace");
    verify(telemetry).clear();
  }

  @Test
  void failedInitialDatabaseReadStillFlushesAndClearsTheBoundTrace() {
    MediaFileMapper mapper = mock(MediaFileMapper.class);
    when(mapper.selectById(7L)).thenThrow(new IllegalStateException("DB unavailable"));
    AgentTelemetry telemetry = mock(AgentTelemetry.class);
    when(telemetry.start(7L, "goal")).thenReturn("trace");
    AiService service =
        new AiService(
            mapper,
            mock(VideoContextService.class),
            mock(LongVideoContextService.class),
            mock(AgentLoopService.class),
            mock(AgentCheckpointService.class),
            telemetry,
            mock(MediaService.class),
            mock(TaskEventService.class),
            mock(RedissonClient.class),
            mock(StringRedisTemplate.class));
    assertThrows(IllegalStateException.class, () -> service.asyncAnalyze(7L, "goal"));
    verify(telemetry).flush("trace");
    verify(telemetry).clear();
  }

  @Test
  void replayingOwnResultPreservesTheOriginalEvidenceFrameReferences() {
    MediaFileMapper mapper = mock(MediaFileMapper.class);
    MediaFile media = new MediaFile();
    media.setId(7L);
    media.setFilePath("source");
    media.setUserId(1L);
    media.setContentHash("a".repeat(64));
    var other = new MediaFile();
    other.setUserId(2L);
    other.setContentHash(media.getContentHash());
    when(mapper.selectById(8L)).thenReturn(other);
    when(mapper.selectById(7L)).thenReturn(media);
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    VideoContext context =
        new VideoContext(
            "source",
            "",
            List.of(
                new VideoContext.VideoSegment(
                    0, 1000, "transcript", List.of(), List.of("frames/original.jpg"))));
    when(checkpoints.loadContext(7L)).thenReturn(context);
    AiService service =
        new AiService(
            mapper,
            mock(VideoContextService.class),
            mock(LongVideoContextService.class),
            mock(AgentLoopService.class),
            checkpoints,
            mock(AgentTelemetry.class),
            mock(MediaService.class),
            mock(TaskEventService.class),
            mock(RedissonClient.class),
            mock(StringRedisTemplate.class));
    AgentState result =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()),
            null,
            1);

    assertTrue(service.reuseResult(7L, 7L, result));
    verify(checkpoints, never()).saveContext(anyLong(), any(VideoContext.class));
    assertFalse(service.reuseResult(7L, 8L, result));
    when(checkpoints.loadContext(8L)).thenReturn(context);
    assertFalse(service.reuseResult(7L, 8L, result));
    other.setUserId(1L);
    assertTrue(service.reuseResult(7L, 8L, result));
    verify(checkpoints, never()).saveContext(anyLong(), any(VideoContext.class));
    when(checkpoints.loadContext(7L)).thenReturn(null);
    assertTrue(service.reuseResult(7L, 8L, result));
    verify(checkpoints)
        .saveContext(
            eq(7L),
            argThat(
                reused ->
                    reused
                        .segments()
                        .getFirst()
                        .evidenceFrames()
                        .equals(List.of("source#timestampMs=0"))));
  }

  @Test
  void savesSummarySeparatelyAndOnlyFillsMissingTranscript() {
    MediaFileMapper mapper = mock(MediaFileMapper.class);
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    AgentLoopService loop = mock(AgentLoopService.class);
    MediaFile oldSnapshot = new MediaFile();
    oldSnapshot.setId(7L);
    oldSnapshot.setUserId(3L);
    oldSnapshot.setFilename("original.mp4");
    oldSnapshot.setTranscriptText("stale transcript");
    when(mapper.selectById(7L)).thenReturn(oldSnapshot);
    VideoContext context =
        new VideoContext(
            "source",
            "goal",
            List.of(
                new VideoContext.VideoSegment(
                    0, 1000, "context transcript", List.of(), List.of())));
    when(checkpoints.loadContext(7L)).thenReturn(context);
    AgentState result =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("summary", List.of("done"), List.of(), List.of(), List.of()),
            null,
            1);
    when(loop.run(eq(7L), any(VideoContext.class))).thenReturn(result);
    AiService service =
        new AiService(
            mapper,
            mock(VideoContextService.class),
            mock(LongVideoContextService.class),
            loop,
            checkpoints,
            mock(AgentTelemetry.class),
            mock(MediaService.class),
            mock(TaskEventService.class),
            mock(RedissonClient.class),
            mock(StringRedisTemplate.class));

    service.asyncAnalyze(7L, "goal");

    ArgumentCaptor<MediaFile> summary = ArgumentCaptor.forClass(MediaFile.class);
    verify(mapper).updateById(summary.capture());
    assertEquals(result.result().toMarkdown(), summary.getValue().getAiSummary());
    assertNull(summary.getValue().getTranscriptText());
    assertNull(summary.getValue().getFilename());
    ArgumentCaptor<MediaFile> transcript = ArgumentCaptor.forClass(MediaFile.class);
    ArgumentCaptor<Wrapper<MediaFile>> condition = ArgumentCaptor.forClass(Wrapper.class);
    verify(mapper).update(transcript.capture(), condition.capture());
    assertTrue(transcript.getValue().getTranscriptText().contains("context transcript"));
    assertTrue(condition.getValue().getSqlSegment().contains("transcript_text IS NULL"));
    assertTrue(condition.getValue().getSqlSegment().contains("id ="));
  }

  @Test
  void degradedContextWithoutVisualEvidenceIsNeitherCachedNorReused() throws Exception {
    String hash = "f".repeat(64);
    var mapper = mock(MediaFileMapper.class);
    var first = new MediaFile();
    first.setId(10L);
    first.setUserId(1L);
    first.setFilePath("first.mp4");
    first.setContentHash(hash);
    var second = new MediaFile();
    second.setId(11L);
    second.setUserId(2L);
    second.setFilePath("second.mp4");
    second.setContentHash(hash);
    when(mapper.selectById(10L)).thenReturn(first);
    when(mapper.selectById(11L)).thenReturn(second);

    var mediaService = mock(MediaService.class);
    when(mediaService.contentHash(10L)).thenReturn(hash);
    when(mediaService.contentHash(11L)).thenReturn(hash);

    var degraded =
        new VideoContext(
            "first.mp4",
            "goal",
            List.of(new VideoContext.VideoSegment(0, 60_000L, "仅语音文本", List.of(), List.of())));
    var healthy =
        new VideoContext(
            "second.mp4",
            "goal",
            List.of(
                new VideoContext.VideoSegment(
                    0, 60_000L, "完整语音文本", List.of("标题 OCR"), List.of("evidence-frames/ok.jpg"))));

    var videoContexts = mock(VideoContextService.class);
    when(videoContexts.build(eq("first.mp4"), eq("goal"), any(), any())).thenReturn(degraded);
    when(videoContexts.build(eq("second.mp4"), eq("goal"), any(), any())).thenReturn(healthy);

    var checkpoints = mock(AgentCheckpointService.class);
    when(checkpoints.loadContext(10L)).thenReturn(null, degraded);
    when(checkpoints.loadContext(11L)).thenReturn(null);

    var loop = mock(AgentLoopService.class);
    var completed =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("标题", List.of("要点"), List.of(), List.of(), List.of()),
            "",
            1);
    when(loop.run(anyLong(), any(VideoContext.class))).thenReturn(completed);

    var redis = mock(StringRedisTemplate.class);
    var values = mock(org.springframework.data.redis.core.ValueOperations.class);
    when(redis.opsForValue()).thenReturn(values);
    var redisson = mock(RedissonClient.class);
    var lock = mock(RLock.class);
    when(redisson.getLock(anyString())).thenReturn(lock);
    when(lock.tryLock(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(true);
    when(lock.isHeldByCurrentThread()).thenReturn(true);

    var service =
        new AiService(
            mapper,
            videoContexts,
            mock(LongVideoContextService.class),
            loop,
            checkpoints,
            mock(AgentTelemetry.class),
            mediaService,
            mock(TaskEventService.class),
            redisson,
            redis);

    // 1. Degraded context built for media 10 must NOT register as content owner.
    when(values.get(anyString())).thenReturn(null);
    service.asyncAnalyze(10L, "goal");
    verify(values, never()).set(anyString(), eq("10"), any());

    // 2. Even if an old Redis key points to degraded media 10, media 11 rejects reuse,
    // deletes the stale owner key, rebuilds a healthy context, and registers itself as owner.
    when(values.get(anyString())).thenReturn("10");
    service.asyncAnalyze(11L, "goal");
    verify(redis, atLeastOnce())
        .delete(com.example.server.utils.AnalysisTaskKeys.contextOwner(hash));
    verify(videoContexts).build(eq("second.mp4"), eq("goal"), any(), any());
    verify(values)
        .set(eq(com.example.server.utils.AnalysisTaskKeys.contextOwner(hash)), eq("11"), any());
  }

  @Test
  void repairsOwnCheckpointBeforeAnalysisWithNoSecondAsrRun() throws Exception {
    var mapper = mock(MediaFileMapper.class);
    var file = new MediaFile();
    file.setId(10L);
    file.setFilePath("sample");
    when(mapper.selectById(10L)).thenReturn(file);
    var checkpoints = mock(AgentCheckpointService.class);
    var partial =
        new VideoContext(
            "sample",
            "",
            List.of(
                new VideoContext.VideoSegment(
                    0,
                    60000,
                    "语音",
                    List.of("标题"),
                    List.of("0|a", "35000|b"),
                    List.of(),
                    List.of(0L),
                    List.of(35000L))),
            125000);
    var full =
        new VideoContext(
            "sample",
            "",
            List.of(
                new VideoContext.VideoSegment(
                    0,
                    60000,
                    "语音",
                    List.of("标题", "补录"),
                    List.of("0|a", "35000|b"),
                    List.of(),
                    List.of(0L, 35000L),
                    List.of())),
            125000);
    when(checkpoints.loadContext(10L)).thenReturn(partial);
    var contexts = mock(VideoContextService.class);
    when(contexts.repairMissing(eq(partial), any())).thenReturn(full);
    var loop = mock(AgentLoopService.class);
    var result =
        new AgentState(
            "goal",
            null,
            new AnalysisResult("标题", List.of("结果"), List.of(), List.of(), List.of()),
            "",
            1);
    when(loop.run(anyLong(), any())).thenReturn(result);
    var redisson = mock(RedissonClient.class);
    var lock = mock(RLock.class);
    when(redisson.getLock(anyString())).thenReturn(lock);
    when(lock.tryLock(anyLong(), eq(TimeUnit.MILLISECONDS))).thenReturn(true);
    when(lock.isHeldByCurrentThread()).thenReturn(true);
    var search = mock(VideoEvidenceRetrievalService.class);
    var longVideo =
        new LongVideoContextService(
            mock(AgentTelemetry.class),
            checkpoints,
            mock(VideoChunkingService.class),
            search,
            redisson);
    var service =
        new AiService(
            mapper,
            contexts,
            longVideo,
            loop,
            checkpoints,
            mock(AgentTelemetry.class),
            mock(MediaService.class),
            mock(TaskEventService.class),
            redisson,
            mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS));
    when(checkpoints.loadChunks(10L))
        .thenReturn(
            List.of(new VideoChunk(0, 60000, "旧", List.of(), partial.segments(), List.of(1.0))));
    assertFalse(service.reuseResult(10L, 10L, result));
    service.asyncAnalyze(10L, "goal");
    var order = inOrder(checkpoints, search, loop);
    order.verify(checkpoints).saveRepairedContext(10L, full);
    order.verify(search).invalidateIndex(10L);
    order.verify(loop).run(10L, full.withGoal("goal"));
    verify(contexts, never()).build(anyString(), anyString(), any(), any());
    verify(lock, times(2)).unlock();
    when(checkpoints.loadResult(10L, "goal")).thenReturn(result);
    service.asyncAnalyze(10L, "goal");
    verify(contexts, times(2)).repairMissing(eq(partial), any());
    verify(loop, times(1)).run(anyLong(), any());
  }
}
