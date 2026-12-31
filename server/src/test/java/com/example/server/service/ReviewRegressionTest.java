package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.utils.*;
import java.util.List;
import org.junit.jupiter.api.Test;

class ReviewRegressionTest {
  @Test
  void citationsPreserveNumbersDirectionSourcesAndFrameBoundaries() {
    var ver = new EvidenceVerificationService();
    var seg =
        new VideoContext.VideoSegment(
            0, 60000, "销售下降 1.5%，亏损 -50 元", List.of("幻灯片第一章", "要点"), List.of());
    var ctx = new VideoContext("test", "goal", List.of(seg));
    var e = new AnalysisResult.Evidence(500, "ASR", "销售下降 1.5%", "销售增长 25%");
    assertTrue(ver.supported(ctx, e));

    assertFalse(ver.supported(ctx, new AnalysisResult.Evidence(500, "ASR", "下降15%亏损50元", "x")));
    assertFalse(ver.supported(ctx, new AnalysisResult.Evidence(500, "ASR", "50元", "x")));
    assertFalse(ver.supported(ctx, new AnalysisResult.Evidence(500, "ASR+OCR", "销售下降", "x")));
    assertTrue(ver.supported(ctx, new AnalysisResult.Evidence(500, "ASR+OCR", "销售下降 / 第一章", "x")));
    assertFalse(ver.supported(ctx, new AnalysisResult.Evidence(500, "OCR", "第一章要点", "x")));
    assertFalse(ver.timestampCovered(ctx, new AnalysisResult.Evidence(60000, "ASR", "销售", "x")));
  }

  @Test
  void reservedPrefixesDoNotAliasOtherModes() {
    assertNotEquals(AnalysisTaskKeys.goalDigest("LEARNING␟课程"), AnalysisTaskKeys.goalDigest("课程"));
  }

  @Test
  void denseFirstSegmentUsesBoundedOverviewWithoutTruncatingEvidence() {
    var text = "引言" + "a".repeat(34000) + "勘误";
    var ctx =
        new VideoContext(
            "x", "g", List.of(new VideoContext.VideoSegment(0, 1000, text, null, null)));
    var overview = AgentPrompt.overview(ctx, List.of(), 3000);
    assertTrue(overview.length() < 3200);
    assertTrue(overview.contains("引言") && overview.contains("勘误"));
    assertEquals(text, ctx.transcriptText());
  }

  @Test
  void unrelatedSearchIsEmpty() {
    var ds = mock(DeepSeekUtils.class);
    var emb = mock(EmbeddingUtils.class);
    when(ds.planRetrieval(anyString()))
        .thenReturn(new VideoRetrievalIntent("quantum", List.of("quantum"), List.of()));
    var retrieval =
        new VideoEvidenceRetrievalService(
            mock(com.example.server.service.VectorRepair.class),
            ds,
            emb,
            null,
            mock(AgentTelemetry.class));
    var seg = new VideoContext.VideoSegment(0, 60000, "销售下降", List.of("第一章"), List.of());
    assertTrue(
        retrieval
            .search(
                null,
                "quantum",
                List.of(new VideoChunk(0, 300000, "intro", null, List.of(seg), null)))
            .isEmpty());
  }

  @Test
  void failedDispatchIsObservableByPolling() {
    var ck = mock(AgentCheckpointService.class);
    when(ck.loadStage(anyLong(), anyString())).thenReturn(TaskStage.DISPATCH_FAILED);
    assertEquals(
        TaskStatus.State.FAILED,
        new AnalysisStatusService(ck, mock(AnalysisDispatchService.class))
            .current(1L, "g")
            .state());
  }

  @Test
  void sharedClientFixtureUsesActualEventContract() throws Exception {
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    var events =
        json.readValue(
            java.nio.file.Files.readString(
                java.nio.file.Path.of("../test-fixtures/task-events.json")),
            TaskEvent[].class);
    assertEquals(TaskStatus.State.QUEUED, events[0].state());
    assertEquals(TaskStage.PLAN_COMPLETED, events[1].stage());
    assertEquals(
        TaskEvent.of(new TaskStatus(TaskStatus.State.COMPLETED, "时间 [100:00]", null), null),
        events[2]);
    assertTrue(events[2].terminal());
  }

  @Test
  void goldenReviewChecksExpectedSectionsTimeAndCounterexample() throws Exception {
    try (var input = getClass().getResourceAsStream("/evaluation/golden-video-tasks.json")) {
      var tasks =
          new com.fasterxml.jackson.databind.ObjectMapper()
              .readValue(input, OfflineAgentEvaluationRunner.GoldenTask[].class);
      var task = tasks[tasks.length - 1];
      var sections =
          task.requiredSections().stream()
              .map(k -> new AnalysisResult.Section(k, k, List.of("有内容")))
              .toList();
      var evidence =
          List.of(new AnalysisResult.Evidence(61000, "ASR", "本期销售额下降1.5%", "本期销售额下降1.5%"));
      assertTrue(
          task.matches(new AnalysisResult("核验", List.of("本期销售额下降1.5%"), evidence, null, sections)));
      assertFalse(
          task.matches(new AnalysisResult("核验", List.of("本期销售额增长25%"), evidence, null, sections)));
      assertFalse(
          task.matches(
              new AnalysisResult("核验", List.of("本期销售额下降1.5%"), evidence, null, List.of())));
    }
  }

  @Test
  void indexedScoresTakePriorityAndMissingVectorsFallBackToLocalSimilarity() {
    var query = List.of(1.0, 0.0);
    assertEquals(0.0, HybridRanking.denseScore(0.0, query, query));
    assertEquals(1.0, HybridRanking.denseScore(null, query, query));
    assertEquals(0.0, HybridRanking.denseScore(null, query, List.of()));
  }

  @Test
  void sharedRankingPreservesOcrPriorityAndDirectQueryExcerpts() {
    var text = "图".repeat(210) + "虚拟线程";
    var segment = new VideoContext.VideoSegment(10, 20, "语音", List.of(text, text), List.of());
    var query = new VideoRetrievalIntent("虚拟线程", List.of("虚拟线程"), List.of("虚拟线程"));
    var scored = HybridRanking.scoreSegment(query, 0.0, segment);
    assertEquals(0.20, scored.score(), 1e-9);
    assertEquals(List.of(text), scored.hit("").ocrTexts());
    assertEquals("ASR+OCR", scored.hit("").source());
    assertTrue(scored.hit("虚拟线程").snippet().contains("虚拟线程"));
    assertEquals(0.8, HybridRanking.blend(0.2, 1.0), 1e-9);
  }
}
