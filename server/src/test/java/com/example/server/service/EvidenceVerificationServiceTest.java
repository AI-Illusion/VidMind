package com.example.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import java.util.List;
import org.junit.jupiter.api.Test;

class EvidenceVerificationServiceTest {

  private final EvidenceVerificationService service = new EvidenceVerificationService();

  @Test
  void rejectsUnknownSourcesEvenWhenTheyContainAValidSourceName() {
    for (String source : List.of("NOT_ASR", "OCR_GUESS", "ASR+WEB", "UNKNOWN_ASR_OCR")) {
      assertFalse(
          service.supported(context, new AnalysisResult.Evidence(125_000, source, "前序遍历", "遍历")),
          source);
    }
  }

  @Test
  void acceptsOnlyDeclaredSourcesAndHonorsExclusiveSegmentEnd() {
    for (String source : List.of("ASR", "OCR", "ASR+OCR", "asr")) {
      assertTrue(
          service.supported(context, new AnalysisResult.Evidence(120_000, source, "前序遍历", "遍历")),
          source);
      assertFalse(
          service.supported(context, new AnalysisResult.Evidence(180_000, source, "前序遍历", "遍历")),
          source);
    }
  }

  private final VideoContext context =
      new VideoContext(
          "lesson.mp4",
          "总结课程",
          List.of(
              new VideoContext.VideoSegment(
                  120_000,
                  180_000,
                  "接下来讲解二叉树的前序遍历",
                  List.of("前序遍历：根节点、左子树、右子树"),
                  List.of("frame_000125.jpg"))));

  @Test
  void acceptsVerbatimEvidenceAtTheDeclaredTimestamp() {
    AnalysisResult.Evidence evidence =
        new AnalysisResult.Evidence(125_000, "OCR", "根节点、左子树、右子树", "前序遍历顺序");

    assertTrue(service.supported(context, evidence));
    assertTrue(service.supportsClaim(context, "前序遍历顺序", evidence));
  }

  @Test
  void rejectsTextThatOnlyLooksSimilarToTheSource() {
    AnalysisResult.Evidence evidence =
        new AnalysisResult.Evidence(125_000, "OCR", "根节点左子树不存在，因此应跳过", "前序遍历顺序");

    assertFalse(service.supported(context, evidence));
  }

  @Test
  void matchesChineseSpokenNumeralsWithArabicClaimNumeralsWhileRejectingRealMismatches() {
    VideoContext mathContext =
        new VideoContext(
            "transformer.mp4",
            "学习",
            List.of(
                new VideoContext.VideoSegment(
                    240_000,
                    300_000,
                    "embedding 矩阵的大小为十五乘五百一十二，十五就是词汇表中词的数量，五百一十二就代表每个 token 被映射到五百一十二维。由于太短填充了两个零，同时把 K 矩阵分成八个头，残差连接求导加上了一。",
                    List.of(),
                    List.of())));
    var matrixEvidence =
        new AnalysisResult.Evidence(
            245_000,
            "ASR",
            "embedding 矩阵的大小为十五乘五百一十二，十五就是词汇表中词的数量，五百一十二就代表每个 token 被映射到五百一十二维。",
            "Embedding 矩阵的大小为 15×512，其中 15 是词表数量，512 是每个 token 的维度。");
    var headEvidence = new AnalysisResult.Evidence(250_000, "ASR", "把 K 矩阵分成八个头", "把 K 矩阵分成 8 个头。");
    var padEvidence = new AnalysisResult.Evidence(255_000, "ASR", "由于太短填充了两个零", "该短句填充了两个 0。");
    var wrongHeadEvidence =
        new AnalysisResult.Evidence(250_000, "ASR", "把 K 矩阵分成八个头", "把 K 矩阵分成 6 个头。");
    var swappedOrderEvidence =
        new AnalysisResult.Evidence(
            245_000, "ASR", "embedding 矩阵的大小为十五乘五百一十二", "Embedding 矩阵的大小为 512×15。");

    assertTrue(service.supportsClaim(mathContext, matrixEvidence.claim(), matrixEvidence));
    assertTrue(service.supportsClaim(mathContext, headEvidence.claim(), headEvidence));
    assertTrue(service.supportsClaim(mathContext, padEvidence.claim(), padEvidence));
    assertFalse(service.supportsClaim(mathContext, wrongHeadEvidence.claim(), wrongHeadEvidence));
    assertFalse(
        service.supportsClaim(mathContext, swappedOrderEvidence.claim(), swappedOrderEvidence));
  }

  @Test
  void supportsContiguousBoundaryQuotesEllipsisAndNormalizedClaimChecks() {
    VideoContext multi =
        new VideoContext(
            "lecture.mp4",
            "学习",
            List.of(
                new VideoContext.VideoSegment(
                    720_000, 780_000, "这里我们先通过残差连接把输入", List.of(), List.of()),
                new VideoContext.VideoSegment(
                    780_000, 840_000, "直接加到输出上，呃也就是所谓的跳连结构，用来缓解梯度消失问题。", List.of(), List.of())));

    // 1. Cross-60s boundary quote spanning 720s-780s into 780s-840s
    var boundary =
        new AnalysisResult.Evidence(780_000, "ASR", "通过残差连接把输入直接加到输出上", "残差连接将输入直接加到输出上");
    assertTrue(service.supported(multi, boundary));

    // A quote wholly inside the previous segment must NOT pass with the next segment's timestamp
    var wrongSegment = new AnalysisResult.Evidence(785_000, "ASR", "这里我们先通过残差连接", "残差连接");
    assertFalse(service.supported(multi, wrongSegment));

    // 2. Ellipsis ordered matching (valid vs reversed vs fabricated)
    var ellipsisOk = new AnalysisResult.Evidence(785_000, "ASR", "直接加到输出上……用来缓解梯度消失问题", "跳连缓解梯度消失");
    var ellipsisReversed =
        new AnalysisResult.Evidence(785_000, "ASR", "用来缓解梯度消失问题……直接加到输出上", "跳连缓解梯度消失");
    var ellipsisFabricated =
        new AnalysisResult.Evidence(785_000, "ASR", "直接加到输出上……顺便做了批归一化", "批归一化");
    assertTrue(service.supported(multi, ellipsisOk));
    assertFalse(service.supported(multi, ellipsisReversed));
    assertFalse(service.supported(multi, ellipsisFabricated));

    // 3. Normalized claimChecks match despite punctuation/spacing variance
    String claim = "残差连接将输入直接加到输出上，缓解梯度消失。";
    var evidence =
        new AnalysisResult.Evidence(780_000, "ASR", "通过残差连接把输入直接加到输出上……用来缓解梯度消失问题", claim);
    var result =
        new AnalysisResult("title", List.of(claim), List.of(evidence), List.of(), List.of());
    var critique =
        new AgentState.CriticResult(
            true,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new AgentState.ClaimCheck(
                    "残差连接将输入直接加到输出上, 缓解梯度消失", 780_000L, "ENTAILED", "引文完整支撑")));
    assertEquals(
        EvidenceVerificationService.Verdict.MODEL_REVIEWED,
        service.assess(multi, claim, result, critique));
  }
}
