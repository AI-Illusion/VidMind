package com.example.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.server.dto.ActiveTaskView;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MediaTaskOverviewServiceTest {

  @Test
  void resolvesAnalysisStatePriorityDeterministically() {
    LocalDateTime t1 = LocalDateTime.of(2026, 12, 28, 1, 0);
    LocalDateTime t2 = LocalDateTime.of(2026, 12, 28, 1, 10);
    var queuedAi =
        new ActiveTaskView("r1", 1L, "a.mp4", "ai", "QUEUED", "g", "排队等待执行", 6, null, t2);
    var runningAi =
        new ActiveTaskView("r2", 1L, "a.mp4", "ai", "RUNNING", "g", "调查证据与撰写文稿", 74, null, t2);
    var runningTx =
        new ActiveTaskView(
            "tx-1", 1L, "a.mp4", "transcription", "RUNNING", "", "正在提取语音文字", null, null, t2);
    var doc = new MediaTaskOverviewService.DocStats(1, t1);
    var newerDoc = new MediaTaskOverviewService.DocStats(2, t2);
    var pausedOlder = new MediaTaskOverviewService.CheckpointSummary(t1, null);
    var pausedNewer = new MediaTaskOverviewService.CheckpointSummary(t2, null);
    var failedOlder = new MediaTaskOverviewService.CheckpointSummary(null, t1);
    var failedNewer = new MediaTaskOverviewService.CheckpointSummary(null, t2);

    assertEquals(
        "QUEUED",
        MediaTaskOverviewService.resolveAnalysisState(queuedAi, runningTx, doc, pausedNewer, t2));
    assertEquals(
        "ANALYZING",
        MediaTaskOverviewService.resolveAnalysisState(runningAi, runningTx, doc, pausedNewer, t2));
    assertEquals(
        "TRANSCRIBING",
        MediaTaskOverviewService.resolveAnalysisState(null, runningTx, doc, pausedNewer, t2));
    assertEquals(
        "PAUSED", MediaTaskOverviewService.resolveAnalysisState(null, null, doc, pausedNewer, t1));
    assertEquals(
        "FAILED",
        MediaTaskOverviewService.resolveAnalysisState(null, null, doc, failedNewer, null));
    assertEquals(
        "FAILED", MediaTaskOverviewService.resolveAnalysisState(null, null, doc, null, t2));
    // Once a newer document is published after an older pause/failure, the video shows DONE.
    assertEquals(
        "DONE",
        MediaTaskOverviewService.resolveAnalysisState(null, null, newerDoc, pausedOlder, t1));
    assertEquals(
        "DONE",
        MediaTaskOverviewService.resolveAnalysisState(null, null, newerDoc, failedOlder, t1));
    assertEquals(
        "IDLE",
        MediaTaskOverviewService.resolveAnalysisState(
            null, null, MediaTaskOverviewService.DocStats.EMPTY, null, null));
  }

  @Test
  void displaysActualActivityInsteadOfEstimatingTimeRemaining() {
    assertEquals("", MediaTaskOverviewService.activity(null));
    assertEquals(
        " · 语音 5/10 · 画面 10/20",
        MediaTaskOverviewService.activity(
            new AgentTelemetry.MediaProgress(
                "识别",
                1L,
                Map.of("asrDone", 5L, "asrTotal", 10L, "ocrDone", 10L, "ocrTotal", 20L))));
    assertEquals(
        " · 已写 4 章 · 第 150 步",
        MediaTaskOverviewService.activity(
            new AgentTelemetry.MediaProgress(
                "撰写", 1L, Map.of("agentSteps", 150L, "chapters", 4L, "chunkTotal", 10L))));
  }
}
