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
  void resolvesAllThreeAngleFramesForCompletedAndHistoricalNotes() {
    var checkpoints = mock(AgentCheckpointService.class);
    var minio = mock(MinioUtils.class);
    var times = List.of(117067L, 143467L, 194133L);
    var images =
        times.stream()
            .map(time -> VideoContext.encodeFrame(time, "evidence-frames/" + time + ".jpg"))
            .toList();
    var segment = new VideoContext.VideoSegment(0, 237400, "", List.of(), images);
    when(checkpoints.loadContext(43L))
        .thenReturn(new VideoContext("demo.mp4", "", List.of(segment)));
    when(minio.readableSource(anyString()))
        .thenAnswer(call -> "https://demo/" + call.getArgument(0));
    var renderer = new GuideFrameRenderer(checkpoints, minio);
    String guide =
        "正文\n\n<frame:117067ms|head/tail 与 Node 的 next/prev 指针示意>\n\n"
            + "原因二\n\n<frame:143467ms|thread1 经 interrupt() 指向 CANCELLED 的 Node>\n\n"
            + "原因三\n\n<frame:194133ms|判断前置节点是否是 head 节点>\n\n结论";
    var result = new AnalysisResult("AQS", List.of(), List.of(), List.of(), List.of(), guide);
    var state = new AgentState("学习", null, result, "", 1);
    String completed = renderer.renderCompleted(43L, state).result();
    String history = renderer.resolveFrames(43L, result.toMarkdown());
    assertEquals(completed, history);
    assertFalse(completed.contains("<frame:"));
    assertFalse(completed.contains("[[frame:"));
    assertTrue(completed.contains("head/tail 与 Node 的 next/prev 指针示意 · 01:57"));
    for (long time : times) {
      long sec = time / 1000;
      assertTrue(
          completed.contains(
              "https://demo/evidence-frames/"
                  + time
                  + ".jpg \"video-frame:"
                  + sec
                  + "\")](#video-t="
                  + sec
                  + ")"));
    }
  }

  @Test
  void handlesMixedNotationAndPreservesNonFrameText() {
    var renderer =
        new GuideFrameRenderer(mock(AgentCheckpointService.class), mock(MinioUtils.class));
    String guide =
        "<details>\r\n  <frame:01:25|Node[0] -> $1> \r\n[[frame:90s|原格式]]\r\n"
            + "<frame:194133ms>\r\n<frame:invalid|示例>\r\n</details>";
    assertEquals(
        "<details>\r\n[01:25](#video-t=85) Node 0 -> $1\r\n[01:30](#video-t=90) 原格式\r\n"
            + "[03:14](#video-t=194) 关键画面\r\n<frame:invalid|示例>\r\n</details>",
        renderer.resolveFrames(1L, guide));
  }

  private VideoContext lecture() {
    var start =
        new VideoContext.VideoSegment(
            0,
            60000,
            "开场",
            List.of("标题", "交点"),
            List.of("0|black", "1602|intro", "47900|graph"),
            List.of(),
            List.of(1602L, 47900L),
            List.of());
    var second =
        new VideoContext.VideoSegment(
            60000,
            120000,
            "矩阵",
            List.of("矩阵 A"),
            List.of("69900|matrix"),
            List.of(),
            List.of(69900L),
            List.of());
    return new VideoContext("lecture.mp4", "", List.of(start, second));
  }

  @Test
  void resolvesLegacyMarkersAndPrefersDescribedOpeningOverBlankZero() {
    var checkpoints = mock(AgentCheckpointService.class);
    when(checkpoints.loadContext(54L)).thenReturn(lecture());
    var files = mock(MinioUtils.class);
    when(files.readableSource(anyString()))
        .thenAnswer(call -> "https://demo/" + call.getArgument(0));
    var renderer = new GuideFrameRenderer(checkpoints, files);
    String guide = "[[frame:00:00|片头]]\n[[frame:E1:47900|交点]]\n<img>[[frame:E2-F1|矩阵]]</img>";
    String output = renderer.resolveFrames(54L, guide);
    assertEquals(output, renderer.preview(54L, guide));
    assertTrue(output.contains("https://demo/intro \"video-frame:1\""));
    assertTrue(output.contains("https://demo/graph \"video-frame:47\""));
    assertTrue(output.contains("https://demo/matrix \"video-frame:69\""));
    assertFalse(output.contains("<img>"));
    assertEquals("无效", renderer.resolveFrames(54L, "[[frame:E1:69900|无效]]"));
    assertEquals("无效", renderer.resolveFrames(54L, "[[frame:E1-F9|无效]]"));
    assertEquals("无效", renderer.resolveFrames(54L, "[[frame:E44-F1|无效]]"));
    assertEquals(47900, GuideIllustrations.timestamp("E1-F2", lecture()));
    assertEquals(0, GuideIllustrations.timestamp("00:00", null));
  }

  @Test
  void inlineTimeDoesNotDuplicateStandaloneIllustration() {
    var checkpoints = mock(AgentCheckpointService.class);
    when(checkpoints.loadContext(54L)).thenReturn(lecture());
    var files = mock(MinioUtils.class);
    when(files.readableSource(anyString())).thenReturn("https://demo/graph");
    var renderer = new GuideFrameRenderer(checkpoints, files);
    String md = "### 2.1 示例\n讲解[[frame:E1-F2|00:47]]。\n\n[[frame:E1-F2|交点]]";
    String out = renderer.resolveFrames(54L, md);
    assertTrue(out.contains("讲解[00:47]。"));
    assertTrue(out.contains("交点 · 00:47"));
    assertEquals(out.indexOf("video-frame:"), out.lastIndexOf("video-frame:"));
    assertEquals(out, renderer.preview(54L, md));
  }

  @Test
  void restoresOnlyChaptersThatActuallyCiteAnAvailableVisualFrame() {
    String intro = "## 开场\n\n[[frame:00:00|片头]]\n\n";
    String row = "## 交点\n\n交点[00:47]。\n\n";
    String speech = "## 推导\n\n仅口述[01:09]。\n";
    String ledger = "\n<details>\n### 原始时间戳证据\n- [00:47] OCR：交点\n- [01:09] ASR：仅口述\n</details>\n";
    String recovered = GuideIllustrations.restore(intro + row + speech + ledger, lecture());
    assertTrue(recovered.startsWith(intro));
    assertTrue(recovered.contains("交点[00:47]。\n\n[[frame:47900ms|原片画面]]"));
    assertTrue(recovered.endsWith(speech + ledger));
    assertEquals(recovered, GuideIllustrations.restore(recovered, lecture()));
    assertEquals(row, GuideIllustrations.restore(row, lecture()));
    var renderer =
        new GuideFrameRenderer(mock(AgentCheckpointService.class), mock(MinioUtils.class));
    assertEquals(row + ledger, renderer.resolveFrames(54L, row + ledger));
  }

  @Test
  void illustratedNotesAddOneVerifiedFramePerOtherwiseUnillustratedChapter() {
    var refs =
        List.of(
            new AnalysisResult.Evidence(1602, "OCR", "标题", "标题", "E1-F1"),
            new AnalysisResult.Evidence(47900, "OCR", "交点", "交点", "E1-F2"));
    var block = new AgentNotebook.Block("row", "行图像", "交点[00:47]", refs);
    var b = AgentNotebook.empty().edit(block, false);
    var illustrated = b.render("课程", List.of(), true);
    assertTrue(illustrated.guide().contains("[[frame:47900ms|原片画面]]"));
    assertFalse(illustrated.guide().contains("1602ms"));
    assertFalse(b.render("纯文字").guide().contains("[[frame:"));
    assertEquals("原文", GuideIllustrations.illustrate("原文", List.of()));
    assertEquals("[[frame:01:00]]", GuideIllustrations.illustrate("[[frame:01:00]]", refs));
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

    assertTrue(AgentLoopService.isResultValid(movieRecap));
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
  void timelineDeduplicatesRepeatedTimestampHeadingsAndReviewPrecedesEvidence() {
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
    int review = completed.result().indexOf("<summary>待核实内容（1 项）</summary>");
    assertTrue(review >= 0 && review < completed.result().indexOf("视频时间线与原始证据"));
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
    String second = renderer.resolveFrames(23L, "<frame:430000ms|AMD 插槽金三角>");

    String expected =
        "[![AMD 插槽金三角 · 07:10](http://localhost:19000/media/evidence-frames/guide-23-430s.jpg?sig=frame \"video-frame:430\")](#video-t=430)";
    assertEquals(expected, first);
    assertEquals(expected, second);
    verify(runner, times(1)).ffmpeg(anyList(), any(), any());
  }
}
