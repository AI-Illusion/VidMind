package com.example.server.service;

import com.example.server.config.TraceScope;
import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.DocumentAgentDtos;
import com.example.server.dto.VideoContext;
import com.example.server.utils.DeepSeekUtils;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 三级风险漏斗 + Verify-and-Patch 微创修补 Critic：
 *
 * <ol>
 *   <li>第一级（0 成本 Java 确定性门禁）：直接扫描正文时间戳/关键帧自愈、正文高危数字句与原文硬比对、底层锚点引文核验；安全章节 0 Token 直接放行。
 *   <li>第二级（按需单次 Verify-and-Patch）：仅当筛出疑似幻觉高危句时，先零 LLM 补捞相邻/匹配分段复筛，仍存疑才唤起一次轻量 Critic 输出精确局部补丁，Java
 *       原地替换并毫秒级复校。
 *   <li>第三级（诚实降级汇总）：汇总最终核验清单与待复核提示，绝不因局部瑕疵整篇作废。
 * </ol>
 */
@Service
public class DocumentCriticService {

  private static final Logger log = LoggerFactory.getLogger(DocumentCriticService.class);
  private static final int MAX_SUSPECTS_PER_CHAPTER = 5;
  private static final int PATCH_CONCURRENCY = 3;
  private static final long FRAME_SNAP_TOLERANCE_MS = 90_000L;
  private static final Pattern THINK_BLOCK =
      Pattern.compile("<think>[\\s\\S]*?</think>", Pattern.CASE_INSENSITIVE);
  private static final Pattern FRAME_TOKEN =
      Pattern.compile("\\[\\[frame:([^\\]|]+?)(?:\\|([^\\]]*))?\\]\\]");
  private static final Pattern INLINE_TIMESTAMP =
      Pattern.compile("\\[(\\d{1,2}:\\d{2}(?::\\d{2})?)\\]");
  private static final Pattern DISPLAY_MATH = Pattern.compile("\\$\\$[\\s\\S]+?\\$\\$");

  private final EvidenceVerificationService evidenceVerificationService;
  private final LongVideoContextService longVideoContextService;
  private final DeepSeekUtils deepSeekUtils;
  private final AgentTelemetry telemetry;

  public DocumentCriticService(
      EvidenceVerificationService evidenceVerificationService,
      LongVideoContextService longVideoContextService,
      DeepSeekUtils deepSeekUtils,
      AgentTelemetry telemetry) {
    this.evidenceVerificationService = evidenceVerificationService;
    this.longVideoContextService = longVideoContextService;
    this.deepSeekUtils = deepSeekUtils;
    this.telemetry = telemetry;
  }

  public record ChapterReview(
      DocumentAgentDtos.ChapterDraft draft,
      List<AgentState.ClaimCheck> claimChecks,
      List<String> unresolvedWarnings,
      List<Long> missingTimestamps,
      boolean llmPatchInvoked) {}

  public record ReviewOutcome(
      List<DocumentAgentDtos.ChapterDraft> chapters, AgentState.CriticResult critique) {}

  /** 并发审校全部章节：安全章节在第一级毫秒直通，仅有高危疑似句的章节才并发触发第二级局部修补。 */
  public ReviewOutcome reviewAll(
      AgentState.AgentPlan plan,
      VideoContext fullContext,
      List<DocumentAgentDtos.ChapterDraft> drafts,
      List<VideoContext> chapterContexts) {
    if (drafts == null || drafts.isEmpty()) {
      return new ReviewOutcome(
          List.of(),
          new AgentState.CriticResult(false, List.of("无有效章节产物"), List.of(), List.of(), List.of()));
    }
    long totalDurationMs =
        fullContext.segments().isEmpty()
            ? 0L
            : fullContext.segments().get(fullContext.segments().size() - 1).endMs();

    // 第一级：毫秒级全量扫描 + 确定性自愈
    List<TierOneInspection> inspections = new ArrayList<>(drafts.size());
    int needsPatchCount = 0;
    for (int i = 0; i < drafts.size(); i++) {
      AgentState.ChapterPlan chapterPlan =
          i < plan.chapters().size()
              ? plan.chapters().get(i)
              : new AgentState.ChapterPlan(
                  drafts.get(i).heading(),
                  "",
                  drafts.get(i).startMs(),
                  drafts.get(i).endMs(),
                  List.of(),
                  false);
      VideoContext chapterCtx = i < chapterContexts.size() ? chapterContexts.get(i) : fullContext;
      TierOneInspection inspection =
          inspectChapter(
              plan.videoGenre(), chapterPlan, drafts.get(i), chapterCtx, totalDurationMs);
      inspections.add(inspection);
      if (!inspection.suspects().isEmpty()) {
        needsPatchCount++;
      }
    }

    // 第二级：仅对存在高危句的章节触发按需 Verify-and-Patch（多章需要时走虚拟线程受控并发）
    List<ChapterReview> reviews = new ArrayList<>(drafts.size());
    if (needsPatchCount <= 1) {
      for (int i = 0; i < inspections.size(); i++) {
        reviews.add(finalizeChapter(plan, fullContext, inspections.get(i), chapterContexts.get(i)));
      }
    } else {
      reviews = reviewConcurrently(plan, fullContext, inspections, chapterContexts);
    }

    // 第三级：汇总全篇核验结果与诚实降级标记
    List<DocumentAgentDtos.ChapterDraft> finalChapters = new ArrayList<>(reviews.size());
    List<AgentState.ClaimCheck> allChecks = new ArrayList<>();
    List<String> feedback = new ArrayList<>();
    List<String> unsupported = new ArrayList<>();
    List<Long> requiredTimestamps = new ArrayList<>();
    for (ChapterReview review : reviews) {
      finalChapters.add(review.draft());
      allChecks.addAll(review.claimChecks());
      if (!review.unresolvedWarnings().isEmpty()) {
        feedback.addAll(review.unresolvedWarnings());
        unsupported.addAll(review.unresolvedWarnings());
      }
      requiredTimestamps.addAll(review.missingTimestamps());
    }
    boolean passed = unsupported.isEmpty();
    AgentState.CriticResult critique =
        new AgentState.CriticResult(
            passed,
            feedback,
            List.of(),
            unsupported,
            requiredTimestamps.stream().distinct().toList(),
            allChecks);
    return new ReviewOutcome(finalChapters, critique);
  }

  private List<ChapterReview> reviewConcurrently(
      AgentState.AgentPlan plan,
      VideoContext fullContext,
      List<TierOneInspection> inspections,
      List<VideoContext> chapterContexts) {
    Long deadline = AgentExecutionBudget.captureDeadlineNanos();
    String traceId = telemetry.currentTraceId();
    String traceparent = TraceScope.current();
    Semaphore semaphore = new Semaphore(PATCH_CONCURRENCY);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<ChapterReview>> futures = new ArrayList<>(inspections.size());
      for (int i = 0; i < inspections.size(); i++) {
        int idx = i;
        futures.add(
            pool.submit(
                () -> {
                  try (var ignoredBudget = AgentExecutionBudget.inherit(deadline);
                      var ignoredTelemetry = telemetry.bindScope(traceId);
                      var ignoredTrace = TraceScope.propagate(traceparent)) {
                    TierOneInspection ins = inspections.get(idx);
                    if (ins.suspects().isEmpty()) {
                      return finalizeChapter(plan, fullContext, ins, chapterContexts.get(idx));
                    }
                    semaphore.acquire();
                    try {
                      return finalizeChapter(plan, fullContext, ins, chapterContexts.get(idx));
                    } finally {
                      semaphore.release();
                    }
                  }
                }));
      }
      List<ChapterReview> results = new ArrayList<>(futures.size());
      for (Future<ChapterReview> future : futures) {
        results.add(future.get());
      }
      return results;
    } catch (Exception e) {
      AgentExecutionBudget.propagateCancellation(e);
      if (e.getCause() instanceof RuntimeException runtime) throw runtime;
      throw new IllegalStateException("并发局部核验失败", e);
    }
  }

  record TierOneInspection(
      AgentState.ChapterPlan chapterPlan,
      DocumentAgentDtos.ChapterDraft sanitizedDraft,
      List<DocumentAgentDtos.EvidenceAnchor> verifiedAnchors,
      List<DocumentAgentDtos.SuspectSentence> suspects,
      List<AgentState.ClaimCheck> ruleChecks) {}

  /** 第一级：0 成本确定性门禁（自愈越界帧 + 扫描正文高危数字句 + 核验锚点引文）。 */
  TierOneInspection inspectChapter(
      String videoGenre,
      AgentState.ChapterPlan chapterPlan,
      DocumentAgentDtos.ChapterDraft draft,
      VideoContext chapterContext,
      long totalDurationMs) {
    String sanitizedBody = sanitizeBody(draft.bodyMarkdown(), chapterContext, totalDurationMs);
    Set<String> corpusNumbers = extractCorpusNumbers(chapterContext);
    List<DocumentAgentDtos.SuspectSentence> suspects =
        scanBodySuspects(draft.index(), sanitizedBody, corpusNumbers, videoGenre);

    List<DocumentAgentDtos.EvidenceAnchor> validAnchors = new ArrayList<>();
    List<AgentState.ClaimCheck> ruleChecks = new ArrayList<>();
    for (DocumentAgentDtos.EvidenceAnchor anchor : draft.evidenceAnchors()) {
      if (anchor.claim().isBlank()) continue;
      AnalysisResult.Evidence ev =
          new AnalysisResult.Evidence(
              anchor.timestampMs(), anchor.source(), anchor.quote(), anchor.claim());
      EvidenceVerificationService.Verdict verdict =
          evidenceVerificationService.check(chapterContext, anchor.claim(), ev);
      if (verdict == EvidenceVerificationService.Verdict.DIRECT) {
        validAnchors.add(anchor);
        ruleChecks.add(
            new AgentState.ClaimCheck(
                anchor.claim(), anchor.timestampMs(), "ENTAILED", "原文直接核验通过"));
      } else if (verdict == EvidenceVerificationService.Verdict.UNVERIFIED) {
        // 引文真实出自原片且无数值/极性矛盾，视为事实底座有效，记入核验清单。
        validAnchors.add(anchor);
        ruleChecks.add(
            new AgentState.ClaimCheck(
                anchor.claim(), anchor.timestampMs(), "ENTAILED", "引文与数值一致性规则核验通过"));
      } else {
        // CONTRADICTED 或 MISSING：标为高危句送第二级核实，不直接当可信锚点保留。
        List<String> unmatched =
            evidenceVerificationService.extractNumbers(anchor.claim()).stream()
                .filter(n -> !corpusNumbers.contains(n))
                .toList();
        suspects.add(
            new DocumentAgentDtos.SuspectSentence(
                draft.index(),
                anchor.claim(),
                anchor.quote().isBlank() ? anchor.claim() : anchor.quote(),
                verdict == EvidenceVerificationService.Verdict.CONTRADICTED
                    ? "底层锚点与引文存在数值或极性冲突"
                    : "底层锚点引文未在当前章节原文命中",
                unmatched));
      }
    }
    List<DocumentAgentDtos.SuspectSentence> capped =
        suspects.size() > MAX_SUSPECTS_PER_CHAPTER
            ? suspects.subList(0, MAX_SUSPECTS_PER_CHAPTER)
            : List.copyOf(suspects);
    DocumentAgentDtos.ChapterDraft cleanedDraft =
        draft.withBodyAndAnchors(sanitizedBody, validAnchors);
    return new TierOneInspection(chapterPlan, cleanedDraft, validAnchors, capped, ruleChecks);
  }

  private ChapterReview finalizeChapter(
      AgentState.AgentPlan plan,
      VideoContext fullContext,
      TierOneInspection inspection,
      VideoContext chapterContext) {
    DocumentAgentDtos.ChapterDraft draft = inspection.sanitizedDraft();
    List<AgentState.ClaimCheck> checks = new ArrayList<>(inspection.ruleChecks());
    if (inspection.suspects().isEmpty()) {
      telemetry.incrementCurrent("criticFastPassChapters", 1);
      return new ChapterReview(draft, checks, List.of(), List.of(), false);
    }

    // 先由 Java 零 LLM 补捞相邻 ±60s 及命中未匹配词的全片分段，并做二次规则预筛。
    List<String> unmatchedTokens =
        inspection.suspects().stream()
            .flatMap(s -> s.unmatchedTokens().stream())
            .distinct()
            .toList();
    VideoContext supplemented =
        longVideoContextService == null
            ? chapterContext
            : longVideoContextService.supplementForSuspects(
                fullContext, chapterContext, unmatchedTokens);
    Set<String> supplementedNumbers = extractCorpusNumbers(supplemented);
    List<DocumentAgentDtos.SuspectSentence> remainingSuspects = new ArrayList<>();
    for (DocumentAgentDtos.SuspectSentence suspect : inspection.suspects()) {
      boolean clearedBySupplement =
          !suspect.unmatchedTokens().isEmpty()
              && supplementedNumbers.containsAll(suspect.unmatchedTokens())
              && suspect.reason().startsWith("正文数值");
      if (!clearedBySupplement) {
        remainingSuspects.add(suspect);
      }
    }
    if (remainingSuspects.isEmpty()) {
      telemetry.incrementCurrent("criticFastPassChapters", 1);
      return new ChapterReview(draft, checks, List.of(), List.of(), false);
    }

    // 第二级：单次 Verify-and-Patch 轻量 LLM 核验与定点修补
    telemetry.incrementCurrent("criticPatchCalls", 1);
    DocumentAgentDtos.VerifyPatchResponse patchResponse;
    try {
      patchResponse =
          deepSeekUtils.verifyAndPatchChapter(
              inspection.chapterPlan(), remainingSuspects, supplemented);
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      log.warn("critic_patch_failed chapter={} reason={}", draft.heading(), e.getMessage());
      List<String> warnings =
          remainingSuspects.stream()
              .map(s -> "第" + (draft.index() + 1) + "章待核对：" + s.sentence())
              .toList();
      return new ChapterReview(draft, checks, warnings, List.of(draft.startMs()), true);
    }

    String updatedBody = draft.bodyMarkdown();
    List<String> unresolved = new ArrayList<>();
    List<Long> missingTs = new ArrayList<>();
    if (patchResponse != null && !patchResponse.actions().isEmpty()) {
      for (DocumentAgentDtos.PatchAction action : patchResponse.actions()) {
        if ("KEEP".equals(action.action()) && "ENTAILED".equals(action.verdict())) {
          checks.add(
              new AgentState.ClaimCheck(
                  action.sentence(), draft.startMs(), "ENTAILED", action.rationale()));
          continue;
        }
        if ("REPLACE".equals(action.action())
            && !action.sentence().isBlank()
            && !action.replacement().isBlank()
            && updatedBody.contains(action.sentence())) {
          updatedBody = updatedBody.replace(action.sentence(), action.replacement());
          telemetry.incrementCurrent("criticPatchedSentences", 1);
          // 毫秒级复校替换后的句子是否命中补全后的原文数值
          List<String> residual =
              evidenceVerificationService
                  .extractNumbers(stripTimestampMarkup(action.replacement()))
                  .stream()
                  .filter(n -> !supplementedNumbers.contains(n))
                  .toList();
          if (!residual.isEmpty()) {
            unresolved.add("第" + (draft.index() + 1) + "章修正句仍需复核：" + action.replacement());
            missingTs.add(draft.startMs());
          }
          continue;
        }
        if ("REMOVE".equals(action.action())
            && !action.sentence().isBlank()
            && updatedBody.contains(action.sentence())) {
          updatedBody = removeSentenceCleanly(updatedBody, action.sentence());
          telemetry.incrementCurrent("criticRemovedSentences", 1);
          continue;
        }
        if (!"ENTAILED".equals(action.verdict())) {
          unresolved.add(
              "第"
                  + (draft.index() + 1)
                  + "章待核对："
                  + action.sentence()
                  + (action.rationale().isBlank() ? "" : "（" + action.rationale() + "）"));
          missingTs.add(draft.startMs());
        }
      }
    }
    if (!unresolved.isEmpty()) {
      telemetry.incrementCurrent("criticUnresolvedSuspects", unresolved.size());
    }
    return new ChapterReview(
        draft.withBodyAndAnchors(updatedBody.trim(), draft.evidenceAnchors()),
        checks,
        unresolved,
        missingTs,
        true);
  }

  /** 正文自愈：清理残留思考标签，并校验/吸附 [[frame:MM:SS|说明]] 与越界时间戳。 */
  String sanitizeBody(String bodyMarkdown, VideoContext chapterContext, long totalDurationMs) {
    if (bodyMarkdown == null || bodyMarkdown.isBlank()) return "";
    String cleaned = THINK_BLOCK.matcher(bodyMarkdown).replaceAll("").trim();
    List<Long> availableFrameMs = collectFrameTimestamps(chapterContext);
    Matcher matcher = FRAME_TOKEN.matcher(cleaned);
    StringBuilder out = new StringBuilder();
    while (matcher.find()) {
      String rawTime = matcher.group(1).trim();
      String caption = matcher.group(2) == null ? "" : matcher.group(2).trim();
      long ts = GuideFrameRenderer.parseTimestampMs(rawTime);
      String replacement;
      if (ts < 0 || (totalDurationMs > 0 && ts > totalDurationMs + 5_000L)) {
        // 越界时间戳：若有章内真实关键帧则就近吸附，否则优雅降级为纯说明文字
        replacement =
            availableFrameMs.isEmpty()
                ? (caption.isBlank() ? "" : caption)
                : "[[frame:"
                    + formatMmSs(availableFrameMs.get(0))
                    + "|"
                    + (caption.isBlank() ? "关键画面" : caption)
                    + "]]";
      } else if (!availableFrameMs.isEmpty()) {
        long nearest = nearestFrame(availableFrameMs, ts);
        if (Math.abs(nearest - ts) <= FRAME_SNAP_TOLERANCE_MS) {
          replacement = matcher.group(0);
        } else {
          // 90s 容差外无真实帧：降级为可点击时间戳，避免前端出现失效截图占位
          replacement = "[" + formatMmSs(ts) + "]" + (caption.isBlank() ? "" : " " + caption);
        }
      } else {
        replacement = matcher.group(0);
      }
      matcher.appendReplacement(out, Matcher.quoteReplacement(replacement));
    }
    matcher.appendTail(out);
    return out.toString().trim();
  }

  /** 直接扫描正文高危句（含数字/参数/占比的陈述句），未在当前章节 ASR/OCR 中命中硬支撑则标为 SUSPECT。 */
  List<DocumentAgentDtos.SuspectSentence> scanBodySuspects(
      int chapterIndex, String bodyMarkdown, Set<String> corpusNumbers, String videoGenre) {
    List<DocumentAgentDtos.SuspectSentence> suspects = new ArrayList<>();
    if (bodyMarkdown == null || bodyMarkdown.isBlank()) return suspects;

    if ("NARRATIVE".equalsIgnoreCase(videoGenre) && DISPLAY_MATH.matcher(bodyMarkdown).find()) {
      Matcher mathMatcher = DISPLAY_MATH.matcher(bodyMarkdown);
      if (mathMatcher.find()) {
        suspects.add(
            new DocumentAgentDtos.SuspectSentence(
                chapterIndex,
                mathMatcher.group(0),
                mathMatcher.group(0),
                "影视/叙事类视频正文中混入了无关独立公式块",
                List.of()));
      }
    }

    String[] lines = bodyMarkdown.split("\\R");
    boolean inCodeBlock = false;
    for (int i = 0; i < lines.length; i++) {
      String rawLine = lines[i].trim();
      if (rawLine.startsWith("```")) {
        inCodeBlock = !inCodeBlock;
        continue;
      }
      if (inCodeBlock
          || rawLine.isBlank()
          || rawLine.startsWith("#")
          || rawLine.startsWith("[[frame:")
          || rawLine.startsWith("|---")
          || rawLine.startsWith("| ---")) {
        continue;
      }
      String[] sentences = rawLine.split("(?<=[。！？；])");
      for (String rawSentence : sentences) {
        String sentence = rawSentence.trim();
        if (sentence.length() < 6) continue;
        // 剥离列表前缀序号（如 "1. " / "2、"）和时间戳标记后再抽内容数字，避免误把序号和时间戳当成正文数字
        String withoutBullet = sentence.replaceFirst("^(?:[-*+]|\\d+[.)、])\\s*", "");
        String contentOnly = stripTimestampMarkup(withoutBullet);
        List<String> nums = evidenceVerificationService.extractNumbers(contentOnly);
        if (nums.isEmpty()) continue;
        List<String> unmatched =
            nums.stream()
                .filter(n -> !isBenignOrdinalOrSingleDigit(n))
                .filter(n -> !corpusNumbers.contains(n))
                .distinct()
                .toList();
        if (!unmatched.isEmpty()) {
          String contextSnippet =
              (i > 0 ? lines[i - 1].trim() + "\n" : "")
                  + rawLine
                  + (i + 1 < lines.length ? "\n" + lines[i + 1].trim() : "");
          suspects.add(
              new DocumentAgentDtos.SuspectSentence(
                  chapterIndex,
                  sentence,
                  contextSnippet.trim(),
                  "正文数值未在当前章节原始语音/OCR中直接匹配: " + String.join(", ", unmatched),
                  unmatched));
        }
      }
    }
    return suspects;
  }

  private Set<String> extractCorpusNumbers(VideoContext context) {
    Set<String> numbers = new LinkedHashSet<>();
    if (context == null || context.segments() == null) return numbers;
    for (VideoContext.VideoSegment seg : context.segments()) {
      numbers.addAll(evidenceVerificationService.extractNumbers(seg.transcript()));
      for (String ocr : seg.ocrTexts()) {
        numbers.addAll(evidenceVerificationService.extractNumbers(ocr));
      }
    }
    return numbers;
  }

  private boolean isBenignOrdinalOrSingleDigit(String token) {
    // 排除纯 "1" / "2" 这种在中文叙述中极高频出现的修辞数词（如“第一”“两个方面”），
    // 保留带单位的（如 "1%"、"2倍"、"2层"）及 >= 3 或多位数字（如 "6"、"8"、"512"、"2025年"）。
    return "1".equals(token) || "2".equals(token);
  }

  private String stripTimestampMarkup(String text) {
    String noFrames = FRAME_TOKEN.matcher(text).replaceAll("");
    return INLINE_TIMESTAMP.matcher(noFrames).replaceAll("");
  }

  private List<Long> collectFrameTimestamps(VideoContext context) {
    List<Long> timestamps = new ArrayList<>();
    if (context == null || context.segments() == null) return timestamps;
    for (VideoContext.VideoSegment seg : context.segments()) {
      long span = Math.max(1L, seg.endMs() - seg.startMs());
      int count = seg.evidenceFrames().size();
      for (int i = 0; i < count; i++) {
        String entry = seg.evidenceFrames().get(i);
        String obj = VideoContext.frameObject(entry);
        if (obj.isBlank() || obj.startsWith("#") || obj.contains("#timestampMs=")) continue;
        long fallback = seg.startMs() + (span * i) / Math.max(1, count);
        timestamps.add(VideoContext.frameTimestampMs(entry, fallback));
      }
    }
    timestamps.sort(Long::compareTo);
    return timestamps;
  }

  private long nearestFrame(List<Long> frames, long targetMs) {
    long best = frames.get(0);
    long bestDiff = Math.abs(best - targetMs);
    for (long ts : frames) {
      long diff = Math.abs(ts - targetMs);
      if (diff < bestDiff) {
        bestDiff = diff;
        best = ts;
      }
    }
    return best;
  }

  private String removeSentenceCleanly(String body, String sentence) {
    String updated = body.replace(sentence, "");
    return updated.replaceAll("(?m)^\\s*[-*+]\\s*$", "").replaceAll("\\n{3,}", "\n\n").trim();
  }

  private String formatMmSs(long ms) {
    long totalSeconds = Math.max(0L, ms / 1000L);
    return String.format("%02d:%02d", totalSeconds / 60, totalSeconds % 60);
  }
}
