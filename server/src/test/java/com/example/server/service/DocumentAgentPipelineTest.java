package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.service.mode.ModeRegistry;
import com.example.server.utils.DeepSeekUtils;
import java.util.List;
import org.junit.jupiter.api.Test;

class DocumentAgentPipelineTest {

  @Test
  void maxChaptersScalesWithVideoDurationWithoutFixedFiveCap() {
    var shortVideo =
        new VideoContext(
            "short.mp4",
            "精讲",
            List.of(new VideoContext.VideoSegment(0, 180_000, "3分钟短视频", List.of(), List.of())));
    var midVideo =
        new VideoContext(
            "mid.mp4",
            "精讲",
            List.of(new VideoContext.VideoSegment(0, 900_000, "15分钟视频", List.of(), List.of())));
    var longVideo =
        new VideoContext(
            "long.mp4",
            "精讲",
            List.of(new VideoContext.VideoSegment(0, 3_600_000, "60分钟课程", List.of(), List.of())));

    assertEquals(2, AgentLoopService.maxChaptersFor(shortVideo));
    assertEquals(4, AgentLoopService.maxChaptersFor(midVideo));
    assertEquals(12, AgentLoopService.maxChaptersFor(longVideo));
  }

  @Test
  void cleanDocumentChaptersPassTierOneWithZeroCriticLlmCalls() {
    var model = mock(DeepSeekUtils.class);
    var telemetry = mock(AgentTelemetry.class);
    when(telemetry.currentUsage()).thenReturn(new AgentTelemetry.BudgetUsage(0, 0));
    var longCtx = new LongVideoContextService(telemetry, null, null, null, null);
    var verifier = new EvidenceVerificationService();
    var critic = new DocumentCriticService(verifier, longCtx, model, telemetry);
    var loop =
        new AgentLoopService(
            model, longCtx, null, telemetry, verifier, null, critic, 2, 30_000, 50_000, 0);

    var context =
        new VideoContext(
            "transformer.mp4",
            "按视频内容类型生成结构化图文精讲",
            List.of(
                new VideoContext.VideoSegment(
                    0,
                    60_000,
                    "编码器和解码器各由 6 层堆叠组成。",
                    List.of("6层编码器"),
                    List.of(VideoContext.encodeFrame(15_000, "evidence-frames/f1.jpg"))),
                new VideoContext.VideoSegment(
                    60_000,
                    120_000,
                    "多头注意力把 512 维拆成 8 个头，每头 64 维。",
                    List.of("d_model=512, heads=8, d_k=64"),
                    List.of(VideoContext.encodeFrame(85_000, "evidence-frames/f2.jpg")))));

    var docPlan =
        new AgentState.AgentPlan(
            "梳理 Transformer 架构原理",
            List.of(),
            "Transformer 架构图文精讲",
            "TUTORIAL",
            "由浅入深讲清架构与维度计算",
            "FULL_VIDEO",
            List.of(
                new AgentState.ChapterPlan("架构总览", "说明编码器与解码器层数", 0, 60_000, List.of(), true),
                new AgentState.ChapterPlan(
                    "多头注意力维度", "拆解 512 维分 8 头计算", 60_000, 120_000, List.of(), true)));

    when(model.planDocument(anyString(), anyString(), anyString(), anyList(), anyLong(), anyInt()))
        .thenReturn(docPlan);
    when(model.executeChapter(
            eq(docPlan), eq(docPlan.chapters().get(0)), eq(0), eq(2), any(), any()))
        .thenReturn(
            new DocumentAgentDtos.ChapterOutput(
                "Transformer 由 6 层编码器和 6 层解码器堆叠构成。\n\n[[frame:00:15|架构总览]]",
                List.of(
                    new DocumentAgentDtos.EvidenceAnchor(
                        "编码器和解码器各由 6 层堆叠组成", 15_000, "ASR", "编码器和解码器各由 6 层堆叠组成。"))));
    when(model.executeChapter(
            eq(docPlan), eq(docPlan.chapters().get(1)), eq(1), eq(2), any(), any()))
        .thenReturn(
            new DocumentAgentDtos.ChapterOutput(
                "多头注意力把 512 维拆成 8 个头，每头 64 维。\n\n[[frame:01:25|维度拆解板书]]",
                List.of(
                    new DocumentAgentDtos.EvidenceAnchor(
                        "多头注意力把 512 维拆成 8 个头，每头 64 维",
                        85_000,
                        "ASR",
                        "多头注意力把 512 维拆成 8 个头，每头 64 维。"))));
    when(model.synthesizeDocumentTail(eq(docPlan), anyList(), anyString(), anyString(), eq(true)))
        .thenReturn(
            new DocumentAgentDtos.DocumentTail(
                "本文系统梳理 Transformer 的层数结构与多头注意力维度切分。",
                List.of("不要混淆编码器 6 层堆叠与多头注意力的 8 个头。"),
                List.of("多头注意力每头维度是多少？答：512 / 8 = 64。")));

    var profile = new ModeRegistry().of(AnalysisMode.LEARNING);
    AgentState state = loop.run(null, context, profile);

    assertTrue(state.critique().passed());
    assertEquals("TUTORIAL", state.plan().videoGenre());
    assertEquals(2, state.plan().chapters().size());
    // 两章均在第一级 Java 确定性漏斗 0 Token 通过，未调用第二级 LLM Critic
    verify(model, never()).verifyAndPatchChapter(any(), anyList(), any());

    String md = state.result().toMarkdown();
    assertTrue(md.contains("## Transformer 架构图文精讲"));
    assertTrue(md.contains("### [00:00] 架构总览"));
    assertTrue(md.contains("### [01:00] 多头注意力维度"));
    assertTrue(md.contains("## 高频易错点"));
    assertTrue(md.contains("## 自测题"));
    assertTrue(md.contains("### 关键时间线"));
    assertFalse(md.contains("## 脉络大纲"));
    assertFalse(md.contains("## 延伸建议"));
  }

  @Test
  void narrativeVideoCatchesHallucinatedBodyNumberPatchesInPlaceAndOmitsQuiz() {
    var model = mock(DeepSeekUtils.class);
    var telemetry = mock(AgentTelemetry.class);
    when(telemetry.currentUsage()).thenReturn(new AgentTelemetry.BudgetUsage(0, 0));
    var longCtx = new LongVideoContextService(telemetry, null, null, null, null);
    var verifier = new EvidenceVerificationService();
    var critic = new DocumentCriticService(verifier, longCtx, model, telemetry);
    var loop =
        new AgentLoopService(
            model, longCtx, null, telemetry, verifier, null, critic, 2, 30_000, 50_000, 0);

    var context =
        new VideoContext(
            "movie.mp4",
            "按视频内容类型生成结构化图文精讲",
            List.of(
                new VideoContext.VideoSegment(
                    0,
                    60_000,
                    "探险队穿过虫洞后共考察了 3 颗候选行星，米勒星球一小时等于地球 7 年。",
                    List.of("3颗候选行星"),
                    List.of(VideoContext.encodeFrame(20_000, "evidence-frames/m1.jpg")))));

    var docPlan =
        new AgentState.AgentPlan(
            "星际穿越剧情精讲",
            List.of(),
            "星际穿越剧情精讲",
            "NARRATIVE",
            "按叙事脉络解读关键名场面，禁止公式",
            "FULL_VIDEO",
            List.of(
                new AgentState.ChapterPlan(
                    "穿越虫洞与行星考察", "梳理候选行星与时间膨胀", 0, 60_000, List.of(), true)));

    when(model.planDocument(anyString(), anyString(), anyString(), anyList(), anyLong(), anyInt()))
        .thenReturn(docPlan);
    when(model.executeChapter(eq(docPlan), any(), eq(0), eq(1), any(), any()))
        .thenReturn(
            new DocumentAgentDtos.ChapterOutput(
                "探险队穿过虫洞后共考察了 12 颗候选行星。米勒星球一小时等于地球 7 年。\n\n[[frame:99:00|越界名场面]]",
                List.of(
                    new DocumentAgentDtos.EvidenceAnchor(
                        "米勒星球一小时等于地球 7 年", 20_000, "ASR", "米勒星球一小时等于地球 7 年。"))));
    when(model.verifyAndPatchChapter(any(), anyList(), any()))
        .thenReturn(
            new DocumentAgentDtos.VerifyPatchResponse(
                List.of(
                    new DocumentAgentDtos.PatchAction(
                        "探险队穿过虫洞后共考察了 12 颗候选行星。",
                        "CONTRADICTED",
                        "REPLACE",
                        "探险队穿过虫洞后共考察了 3 颗候选行星。",
                        "原片明确说明为 3 颗候选行星而非 12 颗"))));
    when(model.synthesizeDocumentTail(eq(docPlan), anyList(), anyString(), anyString(), eq(false)))
        .thenReturn(new DocumentAgentDtos.DocumentTail("围绕虫洞探索与时间膨胀展开精讲。", List.of(), List.of()));

    var profile = new ModeRegistry().of(AnalysisMode.LEARNING);
    AgentState state = loop.run(null, context, profile);

    assertTrue(state.critique().passed());
    // 第二级 Verify-and-Patch 仅被按需调用 1 次，且没有重跑整章 Executor
    verify(model, times(1)).verifyAndPatchChapter(any(), anyList(), any());
    verify(model, times(1)).executeChapter(any(), any(), anyInt(), anyInt(), any(), any());

    String md = state.result().toMarkdown();
    assertTrue(md.contains("共考察了 3 颗候选行星。"));
    assertFalse(md.contains("12 颗候选行星"));
    // 越界帧 [[frame:99:00|越界名场面]] 在第一级自动吸附为真实帧 00:20
    assertTrue(md.contains("[[frame:00:20|越界名场面]]"));
    assertFalse(md.contains("99:00"));
    // 影视题材不输出易错点与自测题
    assertFalse(md.contains("## 高频易错点"));
    assertFalse(md.contains("## 自测题"));
  }
}
