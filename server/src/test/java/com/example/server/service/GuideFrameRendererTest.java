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
}
