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
        new AgentState("学习", new AgentState.AgentPlan("学习", List.of("拆解原理")), result, "", 1);

    GuideFrameRenderer renderer = new GuideFrameRenderer(checkpoints, minio);
    var status = renderer.renderCompleted(9L, state);

    assertTrue(
        status
            .result()
            .contains(
                "[![Cross-Attention 架构图 · 03:20](http://localhost:19000/media/evidence-frames/f2.jpg?sig=abc \"video-frame:200\")](#video-t=200)"));
    assertTrue(status.result().contains("<details>"));
    assertTrue(status.result().contains("视频时间线与原始证据"));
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
  void documentFirstLearningProfileAllowsPureGuideAndPlacesTimelineInBottomFold() {
    var registry = new com.example.server.service.mode.ModeRegistry();
    var learning = registry.of(com.example.server.dto.AnalysisMode.LEARNING);
    var general = registry.of(com.example.server.dto.AnalysisMode.GENERAL);

    assertEquals("图文精讲", learning.displayName());
    assertEquals(List.of(), learning.requiredSectionKeys());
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
                new AnalysisResult.Section("quiz", "自测题", List.of()),
                new AnalysisResult.Section("pitfalls", "高频易错点", List.of("   "))),
            "### [00:00] 剧情主线\n\n故事从地球沙尘暴危机展开。\n");

    assertTrue(AgentLoopService.isResultValid(movieRecap, learning));
    assertEquals(0, movieRecap.sections().size());

    String guideMarkdown = movieRecap.toMarkdown();
    assertTrue(guideMarkdown.contains("### [00:00] 剧情主线"));
    assertTrue(guideMarkdown.contains("### 关键时间线"));
    assertTrue(guideMarkdown.contains("视频时间线与原始证据"));
    assertFalse(guideMarkdown.contains("## 自测题"));
    assertFalse(guideMarkdown.contains("## 高频易错点"));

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

  @Test
  void timelineDeduplicatesRepeatedTimestampHeadingsAndUncertaintyRendersInFooterDetails() {
    AnalysisResult duplicated =
        new AnalysisResult(
            "工具测评",
            List.of(),
            List.of(
                new AnalysisResult.Evidence(0, "ASR", "语音开场内容", "开场概览"),
                new AnalysisResult.Evidence(0, "OCR", "画面文字1", "开场概览"),
                new AnalysisResult.Evidence(0, "OCR", "画面文字2", "开场概览"),
                new AnalysisResult.Evidence(120_000, "ASR", "原生 Git 演示", "原生 Git")),
            List.of(),
            List.of(),
            "## 开场概览\n\n正文内容\n\n> 待确认：演示数据仅反映录制时状态");

    String markdown = duplicated.toMarkdown();
    assertTrue(markdown.contains("展开查看：视频时间线与原始证据（4 条原始引文）"));
    assertFalse(markdown.contains("0 条结论"));
    String timelineSection =
        markdown.substring(markdown.indexOf("### 关键时间线"), markdown.indexOf("### 原始时间戳证据"));
    assertEquals(1, timelineSection.split("- \\[00:00\\] 开场概览", -1).length - 1);
    assertEquals(1, timelineSection.split("- \\[02:00\\] 原生 Git", -1).length - 1);

    var state = new com.example.server.dto.AgentState("goal", null, duplicated, "演示数据仅反映录制时状态", 3);
    var completed = com.example.server.dto.TaskStatus.completed(state);
    assertFalse(completed.result().startsWith("> **结果提示：**"));
    assertFalse(completed.result().contains("> 待确认："));
    int evidenceEnd = completed.result().indexOf("</details>");
    int uncertaintyStart = completed.result().indexOf("<summary>展开查看：待确认说明</summary>");
    assertTrue(uncertaintyStart > evidenceEnd);
    assertTrue(completed.result().contains("演示数据仅反映录制时状态"));
  }

  @Test
  void extractsExactFrameOnDemandAndReusesMinioCacheWhenContextHasNoPreloadedFrames()
      throws Exception {
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    MinioUtils minio = mock(MinioUtils.class);
    var runner = mock(com.example.server.utils.MediaProcessRunner.class);
    String source = "http://localhost:19000/media/video.mp4";
    VideoContext context =
        new VideoContext(
            source,
            "装机",
            List.of(new VideoContext.VideoSegment(0, 600_000, "CPU 安装", List.of(), List.of())));
    when(checkpoints.loadContext(23L)).thenReturn(context);
    when(minio.isManagedFile(source)).thenReturn(true);
    when(minio.readableSource(source)).thenReturn(source + "?sig=video");
    String cacheObj = "evidence-frames/guide-23-430s.jpg";
    String cacheUrl = "http://localhost:19000/media/" + cacheObj;
    when(minio.objectExists(cacheObj)).thenReturn(false, true);
    when(minio.objectUrl(cacheObj)).thenReturn(cacheUrl);
    doAnswer(
            inv -> {
              List<String> args = inv.getArgument(0);
              java.nio.file.Files.write(java.nio.file.Path.of(args.getLast()), new byte[] {1, 2});
              return null;
            })
        .when(runner)
        .ffmpeg(anyList(), any(), any());
    when(minio.uploadObject(eq(cacheObj), any(), eq(2L), eq("image/jpeg"))).thenReturn(cacheUrl);
    when(minio.readableSource(cacheUrl)).thenReturn(cacheUrl + "?sig=frame");

    GuideFrameRenderer renderer = new GuideFrameRenderer(checkpoints, minio, runner);
    String first = renderer.resolveFrames(23L, "[[frame:07:10|AMD 插槽金三角]]");
    String second = renderer.resolveFrames(23L, "[[frame:07:10|AMD 插槽金三角]]");

    String expected =
        "[![AMD 插槽金三角 · 07:10](http://localhost:19000/media/evidence-frames/guide-23-430s.jpg?sig=frame \"video-frame:430\")](#video-t=430)";
    assertEquals(expected, first);
    assertEquals(expected, second);
    verify(runner, times(1)).ffmpeg(anyList(), any(), any());
  }
}
