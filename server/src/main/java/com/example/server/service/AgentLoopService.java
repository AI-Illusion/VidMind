package com.example.server.service;

import com.example.server.config.TraceScope;
import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.DocumentAgentDtos;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.VideoContext;
import com.example.server.service.mode.ModeProfile;
import com.example.server.utils.DeepSeekUtils;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** 受控 Agent 编排器：支持文档优先不定长分章并发 + 三级漏斗 Verify-and-Patch Critic，并向后兼容旧契约。 */
@Service
public class AgentLoopService {

  private static final Logger log = LoggerFactory.getLogger(AgentLoopService.class);
  private static final int MAX_PLAN_TASKS = 12;
  private static final int CHAPTER_CONCURRENCY = 3;

  private final DeepSeekUtils deepSeekUtils;
  private final LongVideoContextService longVideoContextService;
  private final AgentCheckpointService checkpointService;
  private final AgentTelemetry telemetry;
  private final EvidenceVerificationService evidenceVerificationService;
  private final TaskEventService taskEventService;
  private final DocumentCriticService documentCriticService;
  private final int maxRounds;
  private final long maxDurationMs;
  private final long maxEstimatedTokens;
  private final double maxEstimatedCost;

  public AgentLoopService(
      DeepSeekUtils deepSeekUtils,
      LongVideoContextService longVideoContextService,
      AgentCheckpointService checkpointService,
      AgentTelemetry telemetry,
      EvidenceVerificationService evidenceVerificationService,
      TaskEventService taskEventService,
      int maxRounds,
      long maxDurationMs,
      long maxEstimatedTokens,
      double maxEstimatedCost) {
    this(
        deepSeekUtils,
        longVideoContextService,
        checkpointService,
        telemetry,
        evidenceVerificationService,
        taskEventService,
        new DocumentCriticService(
            evidenceVerificationService, longVideoContextService, deepSeekUtils, telemetry),
        maxRounds,
        maxDurationMs,
        maxEstimatedTokens,
        maxEstimatedCost);
  }

  @Autowired
  public AgentLoopService(
      DeepSeekUtils deepSeekUtils,
      LongVideoContextService longVideoContextService,
      AgentCheckpointService checkpointService,
      AgentTelemetry telemetry,
      EvidenceVerificationService evidenceVerificationService,
      TaskEventService taskEventService,
      DocumentCriticService documentCriticService,
      @Value("${agent.budget.max-rounds:2}") int maxRounds,
      @Value("${agent.budget.max-duration-ms:120000}") long maxDurationMs,
      @Value("${agent.budget.max-estimated-tokens:50000}") long maxEstimatedTokens,
      @Value("${agent.budget.max-estimated-cost:0}") double maxEstimatedCost) {
    this.deepSeekUtils = deepSeekUtils;
    this.longVideoContextService = longVideoContextService;
    this.checkpointService = checkpointService;
    this.telemetry = telemetry;
    this.evidenceVerificationService = evidenceVerificationService;
    this.taskEventService = taskEventService;
    this.documentCriticService = documentCriticService;
    if (maxRounds < 1 || maxDurationMs < 1 || maxEstimatedTokens < 1 || maxEstimatedCost < 0) {
      throw new IllegalArgumentException("Agent 终止预算配置无效");
    }
    this.maxRounds = maxRounds;
    this.maxDurationMs = maxDurationMs;
    this.maxEstimatedTokens = maxEstimatedTokens;
    this.maxEstimatedCost = maxEstimatedCost;
  }

  public AgentState run(VideoContext context) {
    return run(null, context, null);
  }

  /** 兼容旧调用方:无模式 = GENERAL(空指令 Profile)。 */
  public AgentState run(Long mediaId, VideoContext context) {
    return run(mediaId, context, null);
  }

  /**
   * 执行一轮受控 Agent 分析。{@code profile} 为空时等价于 GENERAL——三段模式指令均为空串, 拼接后 prompt 与引入模式体系前完全一致,因此默认行为不变。
   */
  public AgentState run(Long mediaId, VideoContext context, ModeProfile profile) {
    validateContext(context);
    return executeWithinBudget(() -> runWithinBudget(mediaId, context, profile));
  }

  /** 让追问检索等 Agent 前置步骤与主循环共享同一个截止时间；嵌套调用会继承更早的 deadline。 */
  public <T> T executeWithinBudget(Supplier<T> action) {
    try (AgentExecutionBudget.Scope ignored = AgentExecutionBudget.open(maxDurationMs)) {
      return action.get();
    } catch (BudgetExceededException e) {
      throw e;
    } catch (RuntimeException e) {
      AgentExecutionBudget.DeadlineExceededException deadline = findDeadline(e);
      if (deadline == null) throw e;
      OperationCounter.BUDGET_REJECTIONS.increment();
      telemetry.incrementCurrent("budgetTerminations", 1);
      throw new BudgetExceededException(deadline.getMessage(), e);
    }
  }

  private AgentState runWithinBudget(Long mediaId, VideoContext context, ModeProfile profile) {
    long runStartedNanos = System.nanoTime();
    AgentState savedState =
        mediaId == null
            ? null
            : checkpointService.loadCriticState(mediaId, context.userGoal(), modeOf(profile));
    boolean terminalCheckpoint =
        savedState != null
            && savedState.result() != null
            && savedState.critique() != null
            && (savedState.round() >= maxRounds || savedState.critique().passed());
    if (terminalCheckpoint
        && isPlanValid(savedState.plan())
        && isResultValid(savedState.result(), profile)) {
      var reviewed = enforceEvidenceBounds(context, savedState.result(), savedState.critique());
      savedState =
          new AgentState(
              savedState.goal(),
              savedState.plan(),
              savedState.result(),
              reviewed,
              savedState.round());
      checkpointService.saveResult(mediaId, savedState, modeOf(profile));
      telemetry.incrementCurrent("terminalCheckpointHits", 1);
      return savedState;
    }
    if (terminalCheckpoint) {
      telemetry.incrementCurrent("invalidTerminalCheckpointRepairs", 1);
      savedState =
          new AgentState(
              savedState.goal(), savedState.plan(), savedState.result(), savedState.critique(), 0);
    }

    // 文档优先（Document-First）主路径：LEARNING / GENERAL 模式走“分层目录规划 → 不定长章节并发撰稿 → 三级漏斗微创修补”；
    // 兼容模式（REVIEW / CREATION）、用户自定义纯文本任务修订及旧单测 Mock 自动回落至传统闭环。
    boolean hasSavedLegacyDraft =
        savedState != null
            && savedState.result() != null
            && savedState.critique() == null
            && savedState.round() > 0;
    AgentState.AgentPlan existingPlan =
        mediaId == null
            ? null
            : checkpointService.loadPlan(mediaId, context.userGoal(), modeOf(profile));
    if (!hasSavedLegacyDraft
        && isDocumentMode(profile)
        && (existingPlan == null || existingPlan.hasChapters())) {
      AgentState.AgentPlan documentPlan =
          resolveDocumentPlan(mediaId, context, existingPlan, profile);
      if (documentPlan != null && documentPlan.hasChapters()) {
        return runDocumentPipeline(mediaId, context, documentPlan, profile, runStartedNanos);
      }
    }

    VideoContext relevantContext = longVideoContextService.selectRelevant(mediaId, context);
    AgentState.AgentPlan plan = resolvePlan(mediaId, relevantContext, savedState, profile);
    checkBudget(runStartedNanos, "Planner");
    if (mediaId != null) {
      taskEventService.publishAnalysis(
          mediaId,
          relevantContext.userGoal(),
          modeOf(profile),
          TaskStatus.of(TaskStatus.State.PROCESSING, "Planner 已完成任务拆解"),
          TaskStage.PLAN_COMPLETED);
    }
    AgentState state =
        savedState == null
            ? new AgentState(relevantContext.userGoal(), plan, null, null, 0)
            : savedState;
    if (state.critique() != null && !state.critique().passed()) {
      relevantContext =
          contextForRetry(mediaId, context, relevantContext, state.critique(), profile);
      plan = revisePlanForRetry(mediaId, relevantContext, plan, state.critique(), profile);
    }

    // Executor 草稿已经落盘时，MQ 重试直接从 Critic 接着走，避免重复生成整份产物。
    if (state.result() != null && state.critique() == null && state.round() > 0) {
      telemetry.incrementCurrent("criticCheckpointResumes", 1);
      checkBudget(runStartedNanos, "Executor Checkpoint");
      state =
          critiqueRound(
              mediaId,
              relevantContext,
              plan,
              state.result(),
              state.round(),
              profile,
              runStartedNanos);
      if (!state.critique().passed() && state.round() < maxRounds) {
        relevantContext =
            contextForRetry(mediaId, context, relevantContext, state.critique(), profile);
        plan = revisePlanForRetry(mediaId, relevantContext, plan, state.critique(), profile);
      }
    }

    for (int round = state.round() + 1;
        round <= maxRounds && (state.critique() == null || !state.critique().passed());
        round++) {
      checkBudget(runStartedNanos, "Agent Round " + round);
      state =
          executeRound(
              mediaId, relevantContext, plan, state.critique(), round, runStartedNanos, profile);
      if (state.critique().passed()) break;
      if (round < maxRounds) {
        relevantContext =
            contextForRetry(mediaId, context, relevantContext, state.critique(), profile);
        plan = revisePlanForRetry(mediaId, relevantContext, plan, state.critique(), profile);
      }
    }
    validateResult(state.result(), profile);
    if (mediaId != null) checkpointService.saveResult(mediaId, state, modeOf(profile));
    return state;
  }

  private boolean isDocumentMode(ModeProfile profile) {
    AnalysisMode mode = modeOf(profile);
    return mode == AnalysisMode.LEARNING || mode == AnalysisMode.GENERAL;
  }

  /** 按视频总时长动态计算章节防失控上限：最小 2 章、最大 12 章，不硬绑 1~5。 */
  static int maxChaptersFor(VideoContext context) {
    if (context == null || context.segments().isEmpty()) return 2;
    long endMs = context.segments().get(context.segments().size() - 1).endMs();
    double minutes = Math.max(1.0, endMs / 60_000.0);
    int computed = (int) Math.ceil(minutes / 5.0) + 1;
    return Math.max(2, Math.min(MAX_PLAN_TASKS, computed));
  }

  private AgentState.AgentPlan resolveDocumentPlan(
      Long mediaId, VideoContext context, AgentState.AgentPlan existingPlan, ModeProfile profile) {
    if (existingPlan != null && existingPlan.hasChapters()) {
      return existingPlan;
    }
    List<DocumentAgentDtos.DirectoryEntry> directory =
        longVideoContextService.buildDirectory(mediaId, context);
    long totalDurationMs =
        context.segments().isEmpty()
            ? 0L
            : context.segments().get(context.segments().size() - 1).endMs();
    int maxChapters = maxChaptersFor(context);
    AgentState.AgentPlan rawPlan =
        deepSeekUtils.planDocument(
            context.userGoal(),
            profileDisplayName(profile),
            planInstruction(profile),
            directory,
            totalDurationMs,
            maxChapters);
    if (rawPlan == null || !rawPlan.hasChapters()) {
      return null;
    }
    AgentState.AgentPlan normalized =
        normalizeDocumentPlan(rawPlan, context, totalDurationMs, maxChapters);
    if (mediaId != null) {
      checkpointService.savePlan(mediaId, context.userGoal(), modeOf(profile), normalized);
    }
    return normalized;
  }

  private AgentState.AgentPlan normalizeDocumentPlan(
      AgentState.AgentPlan raw, VideoContext context, long totalDurationMs, int maxChapters) {
    long safeEnd = Math.max(1L, totalDurationMs);
    List<AgentState.ChapterPlan> cleaned = new ArrayList<>();
    for (AgentState.ChapterPlan chapter : raw.chapters()) {
      if (chapter == null || (chapter.heading().isBlank() && chapter.focus().isBlank())) continue;
      if (cleaned.size() >= maxChapters) break;
      long start = Math.max(0L, Math.min(chapter.startMs(), safeEnd));
      long end = chapter.endMs() <= start ? safeEnd : Math.min(chapter.endMs(), safeEnd);
      String heading =
          chapter.heading().isBlank() ? ("核心主题 " + (cleaned.size() + 1)) : chapter.heading();
      String focus = chapter.focus().isBlank() ? heading : chapter.focus();
      cleaned.add(
          new AgentState.ChapterPlan(
              heading, focus, start, end, chapter.retrievalQueries(), chapter.includeFrames()));
    }
    if (cleaned.isEmpty()) {
      cleaned.add(
          new AgentState.ChapterPlan("核心内容精讲", context.userGoal(), 0L, safeEnd, List.of(), true));
    }
    String genre =
        switch (raw.videoGenre()) {
          case "TUTORIAL", "NARRATIVE", "CONVERSATION", "PRACTICAL" -> raw.videoGenre();
          default -> "TUTORIAL";
        };
    String scope = "FOCUSED_QUERY".equals(raw.scopeStrategy()) ? "FOCUSED_QUERY" : "FULL_VIDEO";
    String docTitle = raw.docTitle().isBlank() ? context.userGoal() : raw.docTitle();
    String understood = raw.understoodGoal().isBlank() ? docTitle : raw.understoodGoal();
    return new AgentState.AgentPlan(
        understood, List.of(), docTitle, genre, raw.writingGuideline(), scope, cleaned);
  }

  /** 文档优先核心闭环：目录规划 → 按章精准加载证据 → 虚拟线程并发撰稿 → 三级漏斗微创修补 → 装配文档与底端折叠时间线。 */
  private AgentState runDocumentPipeline(
      Long mediaId,
      VideoContext fullContext,
      AgentState.AgentPlan plan,
      ModeProfile profile,
      long runStartedNanos) {
    checkBudget(runStartedNanos, "Planner");
    List<AgentState.ChapterPlan> chapters = plan.chapters();
    publishStage(
        mediaId,
        fullContext.userGoal(),
        modeOf(profile),
        "Planner 已完成题材定性（" + plan.videoGenre() + "）与 " + chapters.size() + " 章蓝图规划",
        TaskStage.PLAN_COMPLETED);

    List<VideoContext> chapterContexts = new ArrayList<>(chapters.size());
    for (AgentState.ChapterPlan chapter : chapters) {
      chapterContexts.add(
          longVideoContextService.selectChapterContext(
              mediaId, fullContext, chapter, plan.scopeStrategy()));
    }

    publishStage(
        mediaId,
        fullContext.userGoal(),
        modeOf(profile),
        "Executor 正在并发撰写 " + chapters.size() + " 个章节的图文正文",
        TaskStage.EXECUTOR_STARTED);
    List<DocumentAgentDtos.ChapterDraft> drafts =
        executeChaptersConcurrently(plan, chapters, chapterContexts, profile);
    checkBudget(runStartedNanos, "Executor");
    publishStage(
        mediaId,
        fullContext.userGoal(),
        modeOf(profile),
        "各章节草稿已就绪，开始三级漏斗核验与局部修补",
        TaskStage.EXECUTOR_COMPLETED);

    publishStage(
        mediaId,
        fullContext.userGoal(),
        modeOf(profile),
        "Critic 正在扫描正文高危句与时间戳证据",
        TaskStage.CRITIC_STARTED);
    DocumentCriticService.ReviewOutcome reviewed =
        documentCriticService.reviewAll(plan, fullContext, drafts, chapterContexts);
    checkBudget(runStartedNanos, "Critic");
    telemetry.incrementCurrent("criticRounds", 1);
    if (reviewed.critique().passed()) {
      telemetry.incrementCurrent("criticPassed", 1);
    }

    boolean includeStudyExtras = shouldIncludeStudyExtras(plan, profile, fullContext.userGoal());
    DocumentAgentDtos.DocumentTail tail =
        synthesizeTailSafely(
            plan, reviewed.chapters(), profile, fullContext.userGoal(), includeStudyExtras);

    AnalysisResult finalResult =
        assembleDocumentResult(plan, fullContext, reviewed.chapters(), tail);
    validateResult(finalResult, profile);

    AgentState finalState =
        new AgentState(fullContext.userGoal(), plan, finalResult, reviewed.critique(), 1);
    if (mediaId != null) {
      checkpointService.saveCriticState(mediaId, finalState, modeOf(profile));
      checkpointService.saveResult(mediaId, finalState, modeOf(profile));
      if (reviewed.critique().passed()) {
        publishStage(
            mediaId,
            fullContext.userGoal(),
            modeOf(profile),
            "三级核验通过，正在输出图文文档",
            TaskStage.CRITIC_PASSED);
      } else {
        publishStage(
            mediaId,
            fullContext.userGoal(),
            modeOf(profile),
            "核验完成（保留局部待复核提示），正在输出图文文档",
            TaskStage.ANALYSIS_COMPLETED_WITH_WARNINGS);
      }
    }
    return finalState;
  }

  private List<DocumentAgentDtos.ChapterDraft> executeChaptersConcurrently(
      AgentState.AgentPlan plan,
      List<AgentState.ChapterPlan> chapters,
      List<VideoContext> chapterContexts,
      ModeProfile profile) {
    if (chapters.size() == 1) {
      return List.of(
          executeSingleChapter(plan, chapters.get(0), 0, 1, chapterContexts.get(0), profile));
    }
    Long deadline = AgentExecutionBudget.captureDeadlineNanos();
    String traceId = telemetry.currentTraceId();
    String traceparent = TraceScope.current();
    Semaphore semaphore = new Semaphore(CHAPTER_CONCURRENCY);
    AtomicBoolean aborted = new AtomicBoolean(false);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<DocumentAgentDtos.ChapterDraft>> futures = new ArrayList<>(chapters.size());
      for (int i = 0; i < chapters.size(); i++) {
        int idx = i;
        futures.add(
            pool.submit(
                () -> {
                  try (var ignoredBudget = AgentExecutionBudget.inherit(deadline);
                      var ignoredTelemetry = telemetry.bindScope(traceId);
                      var ignoredTrace = TraceScope.propagate(traceparent)) {
                    if (aborted.get()) {
                      throw new IllegalStateException("章节并发撰稿因其他章节失败而中止");
                    }
                    semaphore.acquire();
                    try {
                      if (aborted.get()) {
                        throw new IllegalStateException("章节并发撰稿因其他章节失败而中止");
                      }
                      return executeSingleChapter(
                          plan,
                          chapters.get(idx),
                          idx,
                          chapters.size(),
                          chapterContexts.get(idx),
                          profile);
                    } finally {
                      semaphore.release();
                    }
                  } catch (RuntimeException e) {
                    aborted.set(true);
                    throw e;
                  }
                }));
      }
      List<DocumentAgentDtos.ChapterDraft> drafts = new ArrayList<>(futures.size());
      try {
        for (Future<DocumentAgentDtos.ChapterDraft> future : futures) {
          drafts.add(future.get());
        }
        return drafts;
      } catch (Exception e) {
        aborted.set(true);
        futures.forEach(f -> f.cancel(true));
        AgentExecutionBudget.propagateCancellation(e);
        if (e.getCause() instanceof RuntimeException runtime) throw runtime;
        throw new IllegalStateException("并发章节撰稿失败", e);
      }
    }
  }

  private DocumentAgentDtos.ChapterDraft executeSingleChapter(
      AgentState.AgentPlan plan,
      AgentState.ChapterPlan chapter,
      int index,
      int total,
      VideoContext chapterContext,
      ModeProfile profile) {
    DocumentAgentDtos.ChapterOutput out =
        deepSeekUtils.executeChapter(
            plan, chapter, index, total, chapterContext, executeInstruction(profile));
    String body = out == null ? "" : out.bodyMarkdown();
    List<DocumentAgentDtos.EvidenceAnchor> anchors =
        out == null ? List.of() : out.evidenceAnchors();
    return new DocumentAgentDtos.ChapterDraft(
        index, chapter.heading(), chapter.startMs(), chapter.endMs(), body, anchors);
  }

  private boolean shouldIncludeStudyExtras(
      AgentState.AgentPlan plan, ModeProfile profile, String userGoal) {
    String goal = userGoal == null ? "" : userGoal;
    boolean explicitlyAsked =
        goal.contains("自测")
            || goal.contains("易错")
            || goal.contains("避坑")
            || goal.contains("习题")
            || goal.contains("学习笔记");
    if (explicitlyAsked) return true;
    if (modeOf(profile) != AnalysisMode.LEARNING) return false;
    return "TUTORIAL".equals(plan.videoGenre()) || "PRACTICAL".equals(plan.videoGenre());
  }

  private DocumentAgentDtos.DocumentTail synthesizeTailSafely(
      AgentState.AgentPlan plan,
      List<DocumentAgentDtos.ChapterDraft> chapters,
      ModeProfile profile,
      String userGoal,
      boolean includeStudyExtras) {
    try {
      DocumentAgentDtos.DocumentTail tail =
          deepSeekUtils.synthesizeDocumentTail(
              plan, chapters, profileDisplayName(profile), userGoal, includeStudyExtras);
      return tail == null ? new DocumentAgentDtos.DocumentTail("", List.of(), List.of()) : tail;
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      log.warn("document_tail_synthesis_skipped reason={}", e.getMessage());
      return new DocumentAgentDtos.DocumentTail("", List.of(), List.of());
    }
  }

  private AnalysisResult assembleDocumentResult(
      AgentState.AgentPlan plan,
      VideoContext fullContext,
      List<DocumentAgentDtos.ChapterDraft> chapters,
      DocumentAgentDtos.DocumentTail tail) {
    StringBuilder guide = new StringBuilder();
    if (tail != null && !tail.intro().isBlank()) {
      guide.append(tail.intro()).append("\n\n");
    }
    Map<String, AnalysisResult.Evidence> dedupEvidence = new LinkedHashMap<>();
    List<String> conclusions = new ArrayList<>();
    for (int i = 0; i < chapters.size(); i++) {
      DocumentAgentDtos.ChapterDraft chapter = chapters.get(i);
      if (i > 0) guide.append("\n\n");
      guide
          .append("### [")
          .append(formatTimestamp(chapter.startMs()))
          .append("] ")
          .append(chapter.heading())
          .append("\n\n")
          .append(chapter.bodyMarkdown());
      for (DocumentAgentDtos.EvidenceAnchor anchor : chapter.evidenceAnchors()) {
        if (anchor.claim().isBlank() || anchor.quote().isBlank()) continue;
        if (!dedupEvidence.containsKey(anchor.claim())) {
          conclusions.add(anchor.claim());
          dedupEvidence.put(
              anchor.claim(),
              new AnalysisResult.Evidence(
                  anchor.timestampMs(), anchor.source(), anchor.quote(), anchor.claim()));
        }
      }
    }
    // 兜底保障：若个别短片章节锚点被过滤为空，从全片首段有效转写/OCR补一条真实引文满足结构契约。
    if (conclusions.isEmpty() && !fullContext.segments().isEmpty()) {
      VideoContext.VideoSegment first = fullContext.segments().get(0);
      String quote =
          !first.transcript().isBlank()
              ? first.transcript()
              : (first.ocrTexts().isEmpty() ? plan.understoodGoal() : first.ocrTexts().get(0));
      String source = !first.transcript().isBlank() ? "ASR" : "OCR";
      String claim = quote.length() > 120 ? quote.substring(0, 120) : quote;
      conclusions.add(claim);
      dedupEvidence.put(claim, new AnalysisResult.Evidence(first.startMs(), source, quote, claim));
    }

    // 底部按需保留 pitfalls 与 quiz（影视/纪录片或极速概览默认留空，不渲染占位）
    List<AnalysisResult.Section> bottomSections = new ArrayList<>();
    if (tail != null && !tail.pitfalls().isEmpty()) {
      bottomSections.add(new AnalysisResult.Section("pitfalls", "高频易错点", tail.pitfalls()));
    }
    if (tail != null && !tail.quiz().isEmpty()) {
      bottomSections.add(new AnalysisResult.Section("quiz", "自测题", tail.quiz()));
    }
    String title = plan.docTitle().isBlank() ? plan.understoodGoal() : plan.docTitle();
    return new AnalysisResult(
        title,
        conclusions,
        new ArrayList<>(dedupEvidence.values()),
        List.of(),
        bottomSections,
        guide.toString().trim());
  }

  private String profileDisplayName(ModeProfile profile) {
    return profile == null || profile.displayName() == null || profile.displayName().isBlank()
        ? "极速概览"
        : profile.displayName();
  }

  private String formatTimestamp(long ms) {
    long totalSeconds = Math.max(0L, ms / 1000L);
    return String.format(Locale.ROOT, "%02d:%02d", totalSeconds / 60, totalSeconds % 60);
  }

  private AgentState.AgentPlan resolvePlan(
      Long mediaId, VideoContext context, AgentState savedState, ModeProfile profile) {
    AgentState.AgentPlan plan =
        mediaId == null
            ? null
            : checkpointService.loadPlan(mediaId, context.userGoal(), modeOf(profile));
    if (plan == null && savedState != null) plan = savedState.plan();
    boolean shouldPersist = false;
    if (plan == null) {
      plan = deepSeekUtils.plan(context, planInstruction(profile));
      shouldPersist = true;
    }
    if (!isPlanValid(plan)) {
      plan = deepSeekUtils.repairPlan(context, plan, planInstruction(profile));
      telemetry.incrementCurrent("planStructureRepairs", 1);
      shouldPersist = true;
    }
    validatePlan(plan);
    if (mediaId != null && shouldPersist) {
      checkpointService.savePlan(mediaId, context.userGoal(), modeOf(profile), plan);
    }
    return plan;
  }

  private AgentState executeRound(
      Long mediaId,
      VideoContext context,
      AgentState.AgentPlan plan,
      AgentState.CriticResult previousCritique,
      int round,
      long runStartedNanos,
      ModeProfile profile) {
    publishStage(
        mediaId,
        context.userGoal(),
        modeOf(profile),
        "Executor 正在按计划生成结构化产物",
        TaskStage.EXECUTOR_STARTED);
    AnalysisResult result =
        deepSeekUtils.execute(context, plan, previousCritique, executeInstruction(profile));
    AgentState draft = new AgentState(context.userGoal(), plan, result, null, round);
    if (mediaId != null) {
      checkpointService.saveExecutionState(mediaId, draft, modeOf(profile));
      publishStage(
          mediaId,
          context.userGoal(),
          modeOf(profile),
          "Executor 草稿已保存，开始校验证据",
          TaskStage.EXECUTOR_COMPLETED);
    }
    checkBudget(runStartedNanos, "Executor");
    return critiqueRound(mediaId, context, plan, result, round, profile, runStartedNanos);
  }

  private AgentState critiqueRound(
      Long mediaId,
      VideoContext context,
      AgentState.AgentPlan plan,
      AnalysisResult result,
      int round,
      ModeProfile profile,
      long runStartedNanos) {
    publishStage(
        mediaId,
        context.userGoal(),
        modeOf(profile),
        "Critic 正在核验目标覆盖与时间戳证据",
        TaskStage.CRITIC_STARTED);
    AgentState.CriticResult critique =
        normalizeCritique(
            deepSeekUtils.critique(context, plan, result, criticInstruction(profile)));
    checkBudget(runStartedNanos, "Critic");
    critique = enforceStructureBounds(result, critique, profile);
    critique = enforceEvidenceBounds(context, result, critique);
    telemetry.incrementCurrent("criticRounds", 1);
    if (critique.passed()) telemetry.incrementCurrent("criticPassed", 1);

    AgentState state = new AgentState(context.userGoal(), plan, result, critique, round);
    if (mediaId != null) {
      checkpointService.saveCriticState(mediaId, state, modeOf(profile));
      String message;
      TaskStage stage;
      if (critique.passed()) {
        message = "Critic 校验通过，正在整理结构化结果";
        stage = TaskStage.CRITIC_PASSED;
      } else if (round >= maxRounds) {
        message = "Critic 达到最大校验轮次，正在保留警告并生成结果";
        stage = TaskStage.ANALYSIS_COMPLETED_WITH_WARNINGS;
      } else if (requiresEvidenceRefresh(critique)) {
        message = "Critic 发现证据缺口，正在定向补充证据";
        stage = TaskStage.CRITIC_RETRY_REQUIRED;
      } else {
        message = "Critic 发现目标覆盖或结构问题，正在按反馈重写";
        stage = TaskStage.CRITIC_RETRY_REQUIRED;
      }
      publishStage(mediaId, context.userGoal(), modeOf(profile), message, stage);
    }
    return state;
  }

  private void validateContext(VideoContext context) {
    if (context == null
        || context.userGoal() == null
        || context.userGoal().isBlank()
        || context.segments() == null
        || context.segments().isEmpty()
        || context.segments().stream().anyMatch(java.util.Objects::isNull)) {
      throw new IllegalArgumentException("Agent 需要目标和至少一个视频片段");
    }
  }

  private void validatePlan(AgentState.AgentPlan plan) {
    if (!isPlanValid(plan)) {
      throw new IllegalStateException("Planner 返回了无效任务列表");
    }
  }

  private boolean isPlanValid(AgentState.AgentPlan plan) {
    return plan != null
        && plan.understoodGoal() != null
        && !plan.understoodGoal().isBlank()
        && plan.tasks() != null
        && !plan.tasks().isEmpty()
        && plan.tasks().size() <= MAX_PLAN_TASKS
        && plan.tasks().stream()
            .noneMatch(task -> task == null || task.isBlank() || task.length() > 500);
  }

  private void validateResult(AnalysisResult result, ModeProfile profile) {
    if (!isResultValid(result, profile)) {
      throw new IllegalStateException("Executor 未生成完整结构化结果");
    }
  }

  static boolean isResultValid(AnalysisResult result, ModeProfile profile) {
    boolean commonFieldsValid =
        result != null
            && result.title() != null
            && !result.title().isBlank()
            && result.conclusions() != null
            && !result.conclusions().isEmpty()
            && result.conclusions().stream().noneMatch(String::isBlank)
            && result.evidence() != null
            && !result.evidence().isEmpty();
    if (!commonFieldsValid || profile == null || profile.requiredSectionKeys().isEmpty()) {
      return commonFieldsValid;
    }
    List<String> presentKeys =
        result.sections().stream()
            .filter(
                section ->
                    section != null
                        && section.key() != null
                        && !section.key().isBlank()
                        && section.items().stream().anyMatch(item -> !item.isBlank())
                        && !section.title().isBlank())
            .map(section -> section.key().trim())
            .distinct()
            .toList();
    return presentKeys.size() == result.sections().size()
        && presentKeys.containsAll(profile.requiredSectionKeys());
  }

  private AgentState.CriticResult enforceEvidenceBounds(
      VideoContext context, AnalysisResult result, AgentState.CriticResult critique) {
    critique = normalizeCritique(critique);
    boolean hasDeclaredProblems =
        !critique.feedback().isEmpty()
            || !critique.missingRequirements().isEmpty()
            || !critique.unsupportedClaims().isEmpty()
            || !critique.requiredTimestamps().isEmpty();
    if (critique.passed() && hasDeclaredProblems) {
      critique =
          new AgentState.CriticResult(
              false,
              critique.feedback(),
              critique.missingRequirements(),
              critique.unsupportedClaims(),
              critique.requiredTimestamps(),
              critique.claimChecks());
    }
    if (!critique.passed()
        && critique.feedback().isEmpty()
        && critique.missingRequirements().isEmpty()
        && critique.unsupportedClaims().isEmpty()
        && critique.requiredTimestamps().isEmpty()) {
      critique =
          new AgentState.CriticResult(
              false, List.of("重新检查目标覆盖、结构完整性和证据绑定"), List.of(), List.of(), List.of());
    }
    if (result == null || result.evidence() == null || result.evidence().isEmpty())
      return new AgentState.CriticResult(
          false,
          List.of("请补充可核验的时间戳证据"),
          critique.missingRequirements(),
          critique.unsupportedClaims(),
          critique.requiredTimestamps(),
          critique.claimChecks());
    List<AnalysisResult.Evidence> invalidEvidence =
        result.evidence().stream()
            .filter(evidence -> !evidenceVerificationService.supported(context, evidence))
            .toList();
    var reviewed = critique;
    List<String> unsupportedClaims =
        result.conclusions().stream()
            .filter(
                claim -> {
                  var verdict =
                      evidenceVerificationService.assess(context, claim, result, reviewed);
                  return verdict != EvidenceVerificationService.Verdict.DIRECT
                      && verdict != EvidenceVerificationService.Verdict.MODEL_REVIEWED;
                })
            .toList();
    if (invalidEvidence.isEmpty() && unsupportedClaims.isEmpty()) return critique;

    List<String> unsupported = new ArrayList<>(critique.unsupportedClaims());
    unsupportedClaims.stream()
        .filter(claim -> !unsupported.contains(claim))
        .forEach(unsupported::add);
    invalidEvidence.stream()
        .map(evidence -> "证据无法在原始 ASR/OCR 中核验: " + evidence.timestampMs())
        .forEach(unsupported::add);
    List<String> feedback = new ArrayList<>(critique.feedback());
    feedback.add("为每条结论重新检索并绑定可核验的时间戳证据");
    List<Long> requiredTimestamps = new ArrayList<>(critique.requiredTimestamps());
    invalidEvidence.stream()
        .map(AnalysisResult.Evidence::timestampMs)
        .filter(timestamp -> !requiredTimestamps.contains(timestamp))
        .forEach(requiredTimestamps::add);
    return new AgentState.CriticResult(
        false,
        feedback,
        critique.missingRequirements(),
        unsupported,
        requiredTimestamps,
        critique.claimChecks());
  }

  private AgentState.CriticResult enforceStructureBounds(
      AnalysisResult result, AgentState.CriticResult critique, ModeProfile profile) {
    critique = normalizeCritique(critique);
    List<String> feedback = new ArrayList<>(critique.feedback());
    if (result == null || result.title() == null || result.title().isBlank()) {
      feedback.add("补充明确的产物标题");
    }
    if (result == null || result.conclusions() == null || result.conclusions().isEmpty()) {
      feedback.add("补充覆盖 Planner 任务的核心结论");
    }
    if (result == null || result.evidence() == null || result.evidence().isEmpty()) {
      feedback.add("为核心结论补充带时间戳的 ASR 或 OCR 证据");
    }
    List<String> missingSections = missingSectionKeys(result, profile);
    if (!missingSections.isEmpty()) {
      feedback.add("补充当前分析模式要求的结构化段落: " + String.join(", ", missingSections));
    }
    if (feedback.equals(critique.feedback())) return critique;
    return new AgentState.CriticResult(
        false,
        feedback,
        critique.missingRequirements(),
        critique.unsupportedClaims(),
        critique.requiredTimestamps(),
        critique.claimChecks());
  }

  private VideoContext contextForRetry(
      Long mediaId,
      VideoContext fullContext,
      VideoContext selectedContext,
      AgentState.CriticResult critique,
      ModeProfile profile) {
    if (!requiresEvidenceRefresh(critique)) {
      telemetry.incrementCurrent("criticRewriteOnlyRetries", 1);
      return selectedContext;
    }
    telemetry.incrementCurrent("criticEvidenceRefreshes", 1);
    VideoContext refined =
        longVideoContextService.refineForCritique(mediaId, fullContext, selectedContext, critique);
    publishStage(
        mediaId,
        fullContext.userGoal(),
        modeOf(profile),
        "已按 Critic 反馈补充定向证据",
        TaskStage.EVIDENCE_REFRESHED);
    return refined;
  }

  private boolean requiresEvidenceRefresh(AgentState.CriticResult critique) {
    return critique != null
        && (!safeList(critique.requiredTimestamps()).isEmpty()
            || !safeList(critique.missingRequirements()).isEmpty()
            || !safeList(critique.unsupportedClaims()).isEmpty());
  }

  private AgentState.AgentPlan revisePlanForRetry(
      Long mediaId,
      VideoContext context,
      AgentState.AgentPlan currentPlan,
      AgentState.CriticResult critique,
      ModeProfile profile) {
    if (critique == null || safeList(critique.missingRequirements()).isEmpty()) return currentPlan;

    try {
      AgentState.AgentPlan revisedPlan =
          deepSeekUtils.replan(context, currentPlan, critique, planInstruction(profile));
      validatePlan(revisedPlan);
      telemetry.incrementCurrent("planRevisions", 1);
      if (mediaId != null) {
        checkpointService.savePlan(mediaId, context.userGoal(), modeOf(profile), revisedPlan);
        taskEventService.publishAnalysis(
            mediaId,
            context.userGoal(),
            modeOf(profile),
            TaskStatus.of(TaskStatus.State.PROCESSING, "Planner 根据 Critic 反馈补充了遗漏任务"),
            TaskStage.PLAN_COMPLETED);
      }
      return revisedPlan;
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      telemetry.incrementCurrent("planRevisionFallbacks", 1);
      log.warn("agent_replan_failed mediaId={}, fallback to current plan", mediaId, e);
      return currentPlan;
    }
  }

  private void publishStage(
      Long mediaId, String goal, AnalysisMode mode, String message, TaskStage stage) {
    if (mediaId == null) return;
    taskEventService.publishAnalysis(
        mediaId, goal, mode, TaskStatus.of(TaskStatus.State.PROCESSING, message), stage);
  }

  private List<String> missingSectionKeys(AnalysisResult result, ModeProfile profile) {
    if (profile == null || profile.requiredSectionKeys().isEmpty()) return List.of();
    List<String> presentKeys =
        result == null || result.sections() == null
            ? List.of()
            : result.sections().stream()
                .filter(
                    section ->
                        section != null
                            && section.key() != null
                            && !section.key().isBlank()
                            && section.items() != null
                            && section.items().stream().anyMatch(item -> !item.isBlank())
                            && !section.title().isBlank())
                .map(section -> section.key().trim())
                .distinct()
                .toList();
    return profile.requiredSectionKeys().stream()
        .filter(required -> !presentKeys.contains(required))
        .toList();
  }

  private void checkBudget(long startedNanos, String completedStage) {
    AgentExecutionBudget.check(completedStage);
    long elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000;
    AgentTelemetry.BudgetUsage usage = telemetry.currentUsage();
    String reason = null;
    if (elapsedMs > maxDurationMs) {
      reason = "Agent 超过最大执行时长 " + maxDurationMs + "ms";
    } else if (usage.estimatedTokens() > maxEstimatedTokens) {
      reason = "Agent 超过最大 Token 预算 " + maxEstimatedTokens;
    } else if (maxEstimatedCost > 0 && usage.estimatedCost() > maxEstimatedCost) {
      reason = "Agent 超过最大成本预算 " + maxEstimatedCost;
    }
    if (reason == null) return;
    telemetry.incrementCurrent("budgetTerminations", 1);
    throw new BudgetExceededException(completedStage + " 后终止：" + reason);
  }

  public static class BudgetExceededException extends IllegalStateException {
    public BudgetExceededException(String message) {
      super(message);
    }

    public BudgetExceededException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  private AgentExecutionBudget.DeadlineExceededException findDeadline(Throwable error) {
    Throwable current = error;
    for (int depth = 0; current != null && depth < 16; depth++) {
      if (current instanceof BudgetExceededException exhausted) throw exhausted;
      if (current instanceof AgentExecutionBudget.DeadlineExceededException deadline) {
        return deadline;
      }
      if (current.getCause() == current) break;
      current = current.getCause();
    }
    return null;
  }

  private AgentState.CriticResult normalizeCritique(AgentState.CriticResult critique) {
    if (critique == null) {
      return new AgentState.CriticResult(
          false, List.of("Critic 未返回有效结果"), List.of(), List.of(), List.of());
    }
    return new AgentState.CriticResult(
        critique.passed(),
        safeList(critique.feedback()),
        safeList(critique.missingRequirements()),
        safeList(critique.unsupportedClaims()),
        safeList(critique.requiredTimestamps()),
        critique.claimChecks());
  }

  private <T> List<T> safeList(List<T> values) {
    return values == null ? List.of() : values;
  }

  // profile 为空(GENERAL)时返回空指令/GENERAL 模式,使 prompt 与 checkpoint 键都与引入模式前一致。
  private static AnalysisMode modeOf(ModeProfile profile) {
    return profile == null ? AnalysisMode.GENERAL : profile.mode();
  }

  private static String planInstruction(ModeProfile profile) {
    return profile == null ? "" : profile.planInstruction();
  }

  private static String executeInstruction(ModeProfile profile) {
    return profile == null ? "" : profile.executeInstruction();
  }

  private static String criticInstruction(ModeProfile profile) {
    return profile == null ? "" : profile.criticInstruction();
  }
}
