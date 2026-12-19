package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import com.example.server.utils.MinioUtils;
import java.util.List;
import org.junit.jupiter.api.Test;

class GuideFrameRendererTest {

  @Test
  void resolvesFrameTokensToNearestPresignedVideoFrameAndKeepsEvidenceFold() {
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    MinioUtils minio = mock(MinioUtils.class);
    VideoContext context =
        new VideoContext(
            "demo.mp4",
            "学习",
            List.of(
                new VideoContext.VideoSegment(
                    0,
                    60_000,
                    "encoder intro",
                    List.of("Encoder-Decoder"),
                    List.of(VideoContext.encodeFrame(15_000, "evidence-frames/f1.jpg"))),
                new VideoContext.VideoSegment(
                    180_000,
                    240_000,
                    "cross attention",
                    List.of("Cross-Attention"),
                    List.of(VideoContext.encodeFrame(200_000, "evidence-frames/f2.jpg")))));
    when(checkpoints.loadContext(9L)).thenReturn(context);
    when(minio.readableSource("evidence-frames/f2.jpg"))
        .thenReturn("http://localhost:19000/media/evidence-frames/f2.jpg?sig=abc");

    AnalysisResult result =
        new AnalysisResult(
            "Transformer 精讲",
            List.of("Q 来自解码器，K/V 来自编码器"),
            List.of(
                new AnalysisResult.Evidence(
                    200_000, "ASR", "Q 来自解码器，K/V 来自编码器", "Q 来自解码器，K/V 来自编码器")),
            List.of("结合代码手写一次注意力矩阵乘法"),
            List.of(new AnalysisResult.Section("quiz", "自测题", List.of("Q 来自哪一层？答：解码器"))),
            "### 核心架构\n\n[[frame:03:18|Cross-Attention 架构图]]\n\n公式：$$\\text{Attention}(Q,K,V)$$\n");
    AgentState state =
        new AgentState(
            "学习",
            new AgentState.AgentPlan("学习", List.of("拆解原理")),
            result,
            new AgentState.CriticResult(true, List.of(), List.of(), List.of(), List.of()),
            1);

    GuideFrameRenderer renderer = new GuideFrameRenderer(checkpoints, minio);
    var status = renderer.renderCompleted(9L, state);

    assertTrue(
        status
            .result()
            .contains(
                "[![Cross-Attention 架构图 · 03:20](http://localhost:19000/media/evidence-frames/f2.jpg?sig=abc \"video-frame:200\")](#video-t=200)"));
    assertTrue(status.result().contains("<details>"));
    assertTrue(status.result().contains("Claim 级时间戳证据核验清单"));
    assertTrue(status.result().contains("## 自测题"));
  }

  @Test
  void fallsBackToClickableTimestampWhenNoFramesAvailable() {
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    MinioUtils minio = mock(MinioUtils.class);
    when(checkpoints.loadContext(10L)).thenReturn(null);

    GuideFrameRenderer renderer = new GuideFrameRenderer(checkpoints, minio);
    String rendered = renderer.resolveFrames(10L, "正文\n[[frame:01:25|编码器流程]]\n结束");
    assertEquals("正文\n[01:25](#video-t=85) 编码器流程\n结束", rendered);
  }

  @Test
  void adaptiveLearningProfileRequiresOnlyOutlineAndKeypointsAndHidesEmptySections() {
    var registry = new com.example.server.service.mode.ModeRegistry();
    var learning = registry.of(com.example.server.dto.AnalysisMode.LEARNING);
    var general = registry.of(com.example.server.dto.AnalysisMode.GENERAL);

    assertEquals("图文精讲", learning.displayName());
    assertEquals(List.of("outline", "keypoints"), learning.requiredSectionKeys());
    assertEquals("极速概览", general.displayName());
    assertEquals(List.of(), general.requiredSectionKeys());

    AnalysisResult movieRecap =
        new AnalysisResult(
            "星际穿越精讲",
            List.of("库珀通过五维空间向墨菲传递量子数据"),
            List.of(
                new AnalysisResult.Evidence(
                    120_000, "ASR", "库珀进入五维超立方体并通过手表指针传递引力数据", "库珀通过五维空间向墨菲传递量子数据")),
            List.of(),
            List.of(
                new AnalysisResult.Section("outline", "脉络大纲", List.of("00:00 启程与虫洞穿越")),
                new AnalysisResult.Section("keypoints", "核心看点", List.of("时间膨胀与亲情伏笔")),
                new AnalysisResult.Section("quiz", "自测题", List.of()),
                new AnalysisResult.Section("pitfalls", "易错点", List.of("   "))),
            "### 剧情主线\n\n故事从地球沙尘暴危机展开。\n");

    assertTrue(AgentLoopService.isResultValid(movieRecap, learning));
    assertEquals(2, movieRecap.sections().size());

    String guideMarkdown = movieRecap.toMarkdown();
    assertTrue(guideMarkdown.contains("## 脉络大纲"));
    assertTrue(guideMarkdown.contains("## 核心看点"));
    assertFalse(guideMarkdown.contains("## 自测题"));
    assertFalse(guideMarkdown.contains("## 易错点"));

    AnalysisResult structuredOnly =
        new AnalysisResult(
            "会议速览",
            List.of("七月二十五日前完成灰度发布"),
            List.of(
                new AnalysisResult.Evidence(15_000, "ASR", "会议决定在七月二十五日前完成灰度发布", "七月二十五日前完成灰度发布")),
            List.of("张明跟进发布清单"),
            List.of(new AnalysisResult.Section("quiz", "自测题", List.of())),
            "");
    assertFalse(structuredOnly.toMarkdown().contains("## 自测题"));
  }
}
