package com.example.server.controller;

import com.example.server.common.ErrorCode;
import com.example.server.common.Result;
import com.example.server.dto.AgentFeedback;
import com.example.server.dto.AgentState;
import com.example.server.dto.CrossVideoHit;
import com.example.server.dto.KnowledgeAskRequest;
import com.example.server.dto.KnowledgeAskResponse;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.service.AgentCheckpointService;
import com.example.server.service.AgentEvaluationService;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.AiService;
import com.example.server.service.AnalysisDispatchService;
import com.example.server.service.AnalysisStatusService;
import com.example.server.service.AuthService;
import com.example.server.service.CrossVideoKnowledgeService;
import com.example.server.service.MediaService;
import com.example.server.service.MediaTaskOverviewService;
import com.example.server.service.TaskEventService;
import com.example.server.service.VideoContextNotReadyException;
import jakarta.validation.Valid;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/analysis")
public class AnalysisController {

  private static final int MAX_GOAL_LENGTH = 500;

  private final AiService aiService;
  private final AnalysisDispatchService dispatchService;
  private final AgentCheckpointService checkpointService;
  private final AgentEvaluationService evaluationService;
  private final AgentTelemetry telemetry;
  private final MediaService mediaService;
  private final TaskEventService taskEventService;
  private final AnalysisStatusService statusService;
  private final CrossVideoKnowledgeService knowledgeService;
  private final MediaTaskOverviewService taskOverviewService;
  private final Executor aiTaskExecutor;

  public AnalysisController(
      AiService aiService,
      AnalysisDispatchService dispatchService,
      AgentCheckpointService checkpointService,
      AgentEvaluationService evaluationService,
      AgentTelemetry telemetry,
      MediaService mediaService,
      TaskEventService taskEventService,
      AnalysisStatusService statusService,
      Executor aiTaskExecutor) {
    this(
        aiService,
        dispatchService,
        checkpointService,
        evaluationService,
        telemetry,
        mediaService,
        taskEventService,
        statusService,
        null,
        null,
        aiTaskExecutor);
  }

  public AnalysisController(
      AiService aiService,
      AnalysisDispatchService dispatchService,
      AgentCheckpointService checkpointService,
      AgentEvaluationService evaluationService,
      AgentTelemetry telemetry,
      MediaService mediaService,
      TaskEventService taskEventService,
      AnalysisStatusService statusService,
      CrossVideoKnowledgeService knowledgeService,
      Executor aiTaskExecutor) {
    this(
        aiService,
        dispatchService,
        checkpointService,
        evaluationService,
        telemetry,
        mediaService,
        taskEventService,
        statusService,
        knowledgeService,
        null,
        aiTaskExecutor);
  }

  @Autowired
  public AnalysisController(
      AiService aiService,
      AnalysisDispatchService dispatchService,
      AgentCheckpointService checkpointService,
      AgentEvaluationService evaluationService,
      AgentTelemetry telemetry,
      MediaService mediaService,
      TaskEventService taskEventService,
      AnalysisStatusService statusService,
      CrossVideoKnowledgeService knowledgeService,
      MediaTaskOverviewService taskOverviewService,
      @Qualifier("aiTaskExecutor") Executor aiTaskExecutor) {
    this.aiService = aiService;
    this.dispatchService = dispatchService;
    this.checkpointService = checkpointService;
    this.evaluationService = evaluationService;
    this.telemetry = telemetry;
    this.mediaService = mediaService;
    this.taskEventService = taskEventService;
    this.statusService = statusService;
    this.knowledgeService = knowledgeService;
    this.taskOverviewService = taskOverviewService;
    this.aiTaskExecutor = aiTaskExecutor;
  }

  @GetMapping("/active-tasks")
  public Result<List<com.example.server.dto.ActiveTaskView>> activeTasks(
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    return Result.ok(
        taskOverviewService == null ? List.of() : taskOverviewService.listActiveTasks(userId));
  }

  public record Workspace(
      String runId, String draft, List<?> tasks, java.util.List<String> directions) {}

  @GetMapping("/workspace")
  public Result<Workspace> workspace(
      @RequestParam Long id,
      @RequestParam String goal,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    mediaService.requireOwnedMetadata(id, user);
    String key = normalizeText(goal, "分析目标");
    var book = checkpointService.notebook(id, key);
    return Result.ok(
        new Workspace(
            dispatchService.currentRun(id, key),
            book == null ? "" : statusService.draft(id, key, book),
            book == null ? List.of() : List.copyOf(book.tasks().values()),
            book == null ? List.of() : book.directions().lines().toList()));
  }

  @PostMapping("/control")
  public Result<Void> control(
      @RequestParam Long id,
      @RequestParam String goal,
      @RequestParam String runId,
      @RequestParam String action,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    mediaService.requireOwnedMetadata(id, user);
    dispatchService.control(id, normalizeText(goal, "分析目标"), runId, action);
    return Result.ok();
  }

  public record Preview(
      com.example.server.dto.VideoInsight insight,
      boolean pending,
      String state,
      String message,
      AgentTelemetry.MediaProgress progress) {}

  @GetMapping("/media-progress")
  public Result<AgentTelemetry.MediaProgress> mediaProgress(
      @RequestParam Long id,
      @RequestParam String goal,
      @RequestParam(required = false) String runId,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    mediaService.requireOwnedMetadata(id, user);
    String key = normalizeText(goal, "分析目标");
    String active = dispatchService.currentRun(id, key);
    if (active == null || runId != null && !runId.equals(active)) return Result.ok(null);
    return Result.ok(telemetry.mediaProgress(id, key, active));
  }

  @GetMapping("/insight")
  public Result<Preview> preview(
      @RequestParam Long id, @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    mediaService.requireOwnedMetadata(id, user);
    String key = com.example.server.dto.AnalysisTaskMsg.PREPARE_KEY;
    String run = dispatchService.currentRun(id, key);
    var insight = checkpointService.insight(id);
    if (insight != null && run == null)
      return Result.ok(new Preview(insight, false, "COMPLETED", "", null));
    var status = statusService.current(id, key);
    var progress = telemetry.mediaProgress(id, key, run);
    boolean pending =
        status.state() == TaskStatus.State.QUEUED || status.state() == TaskStatus.State.PROCESSING;
    // The result may have been committed between reads.
    if (!pending) insight = checkpointService.insight(id);
    return Result.ok(
        new Preview(
            insight, pending, status.state().name(), status.message(), pending ? progress : null));
  }

  @PostMapping("/prepare")
  public ResponseEntity<Result<Void>> prepare(
      @RequestParam Long id, @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    var file = mediaService.requireOwnedMetadata(id, user);
    if (checkpointService.insight(id) != null && !checkpointService.needsFrameRepair(id))
      return ResponseEntity.ok(Result.ok());
    return submissionResponse(dispatchService.submitPreparation(file));
  }

  @PostMapping("/ai")
  public ResponseEntity<Result<Void>> aiAnalyze(
      @RequestParam Long id,
      @RequestParam(defaultValue = "理解视频核心内容并生成结构化分析报告") String goal,
      @RequestParam(required = false) String requestId,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    String normalizedGoal = normalizeText(goal, "分析目标");
    MediaFile mediaFile = mediaService.requireOwnedMetadata(id, userId);
    String receipt = dispatchService.lookup(mediaFile, normalizedGoal, requestId);
    if (receipt != null) return ResponseEntity.ok().header("X-Run-Id", receipt).body(Result.ok());
    if (checkpointService.loadResult(id, normalizedGoal) != null
        && !checkpointService.needsFrameRepair(id)) {
      // 已有可复用结果，是“已完成”而非“已受理”，用 200 与异步受理区分开。
      return ResponseEntity.ok(Result.ok());
    }
    var result = dispatchService.submit(mediaFile, normalizedGoal, null, requestId);
    if (requestId != null
        && (result == AnalysisDispatchService.SubmissionResult.ACCEPTED
            || result == AnalysisDispatchService.SubmissionResult.DUPLICATE)) {
      String run = dispatchService.lookup(mediaFile, normalizedGoal, requestId);
      if (run != null) return ResponseEntity.accepted().header("X-Run-Id", run).body(Result.ok());
    }
    return submissionResponse(result);
  }

  public record Steering(Long id, String goal, String runId, String note) {}

  @PostMapping("/steer")
  public Result<Void> steer(
      @RequestBody Steering input, @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    if (input.id() == null
        || input.runId() == null
        || input.runId().length() != 36
        || input.note() == null
        || input.note().length() > 500)
      throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "本次任务标识或补充要求无效");
    mediaService.requireOwnedMetadata(input.id(), user);
    dispatchService.steer(
        input.id(),
        normalizeText(input.goal(), "分析目标"),
        input.runId(),
        normalizeText(input.note(), "补充要求"));
    return Result.ok();
  }

  public record Question(Long id, String question, String goal) {}

  @PostMapping(value = "/follow-up", consumes = MediaType.APPLICATION_JSON_VALUE)
  public CompletableFuture<Result<String>> ask(
      @RequestBody Question q, @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    return followUp(q.id(), q.question(), q.goal(), user);
  }

  @PostMapping(value = "/follow-up", params = "question")
  public CompletableFuture<Result<String>> followUp(
      @RequestParam Long id,
      @RequestParam String question,
      @RequestParam(required = false) String goal,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    var work = prepareFollowUp(new Question(id, question, goal), userId);
    return runInteractive(() -> work.answer(ignored -> {}, ignored -> {}));
  }

  @PostMapping(
      value = "/follow-up/stream",
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public SseEmitter streamFollowUp(
      @RequestBody Question q, @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    var work = prepareFollowUp(q, user);
    try {
      return FollowUpStream.start(aiTaskExecutor, work);
    } catch (RejectedExecutionException e) {
      throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "AI 请求较多，请稍后再试");
    }
  }

  private FollowUpStream.Work prepareFollowUp(Question q, Long user) {
    if (q.id() == null) throw new IllegalArgumentException("缺少媒体 ID");
    String question = normalizeText(q.question(), "追问内容");
    String goal = q.goal() == null || q.goal().isBlank() ? null : normalizeText(q.goal(), "原始分析目标");
    mediaService.requireOwnedMetadata(q.id(), user);
    var context = requireVideoContext(q.id());
    dispatchService.requireAiQuota(user);
    return (phase, delta) ->
        statusService.renderAnswer(
            q.id(), aiService.followUp(q.id(), context, goal, question, phase, delta));
  }

  @PostMapping(value = "/kb/ask", consumes = MediaType.APPLICATION_JSON_VALUE)
  public CompletableFuture<Result<KnowledgeAskResponse>> askKnowledgeBase(
      @RequestBody KnowledgeAskRequest request,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    if (request == null) throw new IllegalArgumentException("请求体不能为空");
    String normalizedQuestion = normalizeText(request.question(), "知识库提问");
    List<Long> mediaIds = request.mediaIds();
    dispatchService.requireAiQuota(userId);
    return runInteractive(() -> knowledgeService.ask(userId, normalizedQuestion, mediaIds));
  }

  @PostMapping(value = "/kb/search", consumes = MediaType.APPLICATION_JSON_VALUE)
  public CompletableFuture<Result<List<CrossVideoHit>>> searchKnowledgeBase(
      @RequestBody KnowledgeAskRequest request,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    if (request == null) throw new IllegalArgumentException("请求体不能为空");
    String normalizedQuery = normalizeText(request.question(), "检索问题");
    List<Long> mediaIds = request.mediaIds();
    dispatchService.requireAiQuota(userId);
    return runInteractive(() -> knowledgeService.search(userId, normalizedQuery, mediaIds));
  }

  @GetMapping("/evidence-search")
  public CompletableFuture<Result<List<VideoEvidenceHit>>> searchEvidence(
      @RequestParam Long id,
      @RequestParam String query,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    String normalizedQuery = normalizeText(query, "检索问题");
    mediaService.requireOwnedMetadata(id, userId);
    requireVideoContext(id);
    dispatchService.requireAiQuota(userId);
    return runInteractive(() -> aiService.searchEvidence(id, normalizedQuery));
  }

  @GetMapping("/evidence-detail")
  public Result<VideoEvidenceHit> evidenceDetail(
      @RequestParam Long id,
      @RequestParam long startMs,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    mediaService.requireOwnedMetadata(id, user);
    var context = checkpointService.loadContext(id);
    if (context == null) throw new java.util.NoSuchElementException("视频上下文不存在");
    var s =
        context.segments().stream()
            .filter(segment -> segment.startMs() == startMs)
            .findFirst()
            .orElseThrow(() -> new java.util.NoSuchElementException("证据片段不存在"));
    String source = s.transcript().isBlank() ? "OCR" : s.ocrTexts().isEmpty() ? "ASR" : "ASR+OCR";
    return Result.ok(
        new VideoEvidenceHit(s.startMs(), s.endMs(), source, "", s.transcript(), s.ocrTexts()));
  }

  @PostMapping("/agent-feedback")
  public Result<Void> agentFeedback(
      @Valid @RequestBody AgentFeedback feedback,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    ensureRating(feedback);
    mediaService.requireOwnedMetadata(feedback.mediaId(), userId);
    checkpointService.saveFeedback(feedback.normalized());
    return Result.ok();
  }

  @PostMapping("/agent-revise")
  public ResponseEntity<Result<Void>> reviseAgentResult(
      @Valid @RequestBody AgentFeedback feedback,
      @RequestParam(required = false) String requestId,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    ensureRating(feedback);
    MediaFile mediaFile = mediaService.requireOwnedMetadata(feedback.mediaId(), userId);
    String revisedGoal = aiService.revisionGoal(feedback);
    String receipt = dispatchService.lookup(mediaFile, revisedGoal, requestId);
    if (receipt != null) return ResponseEntity.ok().header("X-Run-Id", receipt).body(Result.ok());
    var result = dispatchService.submit(mediaFile, revisedGoal, feedback, requestId);
    if (result == AnalysisDispatchService.SubmissionResult.ACCEPTED) {
      String run =
          requestId != null
              ? dispatchService.lookup(mediaFile, revisedGoal, requestId)
              : dispatchService.currentRun(feedback.mediaId(), revisedGoal);
      if (run == null) {
        run = dispatchService.currentRun(feedback.mediaId(), revisedGoal);
      }
      if (run != null) return ResponseEntity.accepted().header("X-Run-Id", run).body(Result.ok());
    }
    return submissionResponse(result);
  }

  @GetMapping("/agent-feedback")
  public Result<List<AgentFeedback>> agentFeedback(
      @RequestParam Long id, @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    mediaService.requireOwnedMetadata(id, userId);
    return Result.ok(checkpointService.loadFeedback(id));
  }

  public record Chapter(String id, String heading) {}

  public record Documents(List<AgentCheckpointService.Version> versions, List<Chapter> chapters) {}

  @GetMapping("/documents")
  public Result<Documents> documents(
      @RequestParam Long id,
      @RequestParam String goal,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    mediaService.requireOwnedMetadata(id, user);
    var query = normalizeText(goal, "分析目标");
    var book = checkpointService.notebook(id, query);
    return Result.ok(
        new Documents(
            checkpointService.versions(id, query),
            book == null
                ? List.of()
                : book.render("目录").sections().stream()
                    .map(s -> new Chapter(s.key(), s.title()))
                    .toList()));
  }

  @GetMapping("/documents/history")
  public Result<List<AgentCheckpointService.HistoryEntry>> history(
      @RequestParam Long id, @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    mediaService.requireOwnedMetadata(id, user);
    return Result.ok(checkpointService.history(id));
  }

  @GetMapping("/documents/{version}")
  public Result<String> document(
      @RequestParam Long id,
      @org.springframework.web.bind.annotation.PathVariable long version,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long user) {
    mediaService.requireOwnedMetadata(id, user);
    return Result.ok(statusService.render(id, checkpointService.document(id, version)));
  }

  @GetMapping("/agent-plan")
  public Result<AgentState.AgentPlan> agentPlan(
      @RequestParam Long id,
      @RequestParam String goal,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    mediaService.requireOwnedMetadata(id, userId);
    return Result.ok(checkpointService.loadPlan(id, normalizeText(goal, "分析目标")));
  }

  @GetMapping("/analysis-status")
  public ResponseEntity<Result<TaskStatus>> analysisStatus(
      @RequestParam Long id,
      @RequestParam String goal,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    mediaService.requireOwnedMetadata(id, userId);
    String normalizedGoal = normalizeText(goal, "分析目标");
    var status = statusService.current(id, normalizedGoal);
    var response = ResponseEntity.ok();
    if (status.state() == TaskStatus.State.PROCESSING
        || status.state() == TaskStatus.State.QUEUED) {
      var run = dispatchService.currentRun(id, normalizedGoal);
      if (run != null) response.header("X-Run-Id", run);
    }
    return response.body(Result.ok(status));
  }

  @GetMapping(value = "/analysis-events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public SseEmitter analysisEvents(
      @RequestParam(defaultValue = "0") long after,
      @RequestParam Long id,
      @RequestParam String goal,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    mediaService.requireOwnedMetadata(id, userId);
    String normalizedGoal = normalizeText(goal, "分析目标");
    return taskEventService.subscribe(
        id,
        TaskEventService.ANALYSIS,
        normalizedGoal,
        () -> statusService.snapshot(id, normalizedGoal),
        after);
  }

  @GetMapping("/agent-evaluation")
  public Result<Map<String, Object>> agentEvaluation(
      @RequestParam Long id,
      @RequestParam String goal,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    mediaService.requireOwnedMetadata(id, userId);
    return Result.ok(evaluationService.evaluate(id, normalizeText(goal, "分析目标")));
  }

  @GetMapping("/agent-trace")
  public Result<Map<String, Object>> agentTrace(
      @RequestParam Long id,
      @RequestParam String goal,
      @RequestAttribute(AuthService.REQUEST_USER_ID) Long userId) {
    mediaService.requireOwnedMetadata(id, userId);
    return Result.ok(telemetry.latest(id, normalizeText(goal, "分析目标")));
  }

  /**
   * 请求参数的规整 + 校验：既做 trim 归一（结果参与幂等 key 计算，不能省）， 又限制长度。请求体（DTO）改用 Bean Validation，参数这里保留是因为它承担了归一职责。
   */
  private String normalizeText(String value, String field) {
    if (value == null || value.isBlank() || value.length() > MAX_GOAL_LENGTH) {
      throw new IllegalArgumentException(field + "不能为空且不能超过 " + MAX_GOAL_LENGTH + " 字");
    }
    if (value.trim().equals(com.example.server.dto.AnalysisTaskMsg.PREPARE_KEY))
      throw new IllegalArgumentException("保留任务标识");
    return value.trim();
  }

  private void ensureRating(AgentFeedback feedback) {
    Integer rating = feedback.rating();
    if (rating != null && rating != -1 && rating != 1) {
      throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "rating 只能是 -1 或 1");
    }
  }

  private VideoContext requireVideoContext(Long mediaId) {
    var context = checkpointService.loadContext(mediaId);
    if (context == null) throw new VideoContextNotReadyException();
    return context;
  }

  private <T> CompletableFuture<Result<T>> runInteractive(Supplier<T> action) {
    try {
      return CompletableFuture.supplyAsync(() -> Result.ok(action.get()), aiTaskExecutor);
    } catch (RejectedExecutionException e) {
      throw new BusinessException(ErrorCode.SERVICE_UNAVAILABLE, "AI 请求较多，请稍后再试");
    }
  }

  /** 异步任务受理返回 202 Accepted：明确告诉客户端“已接单、结果稍后轮询/订阅”， 与同步完成的 200 区分开，便于前端区分“已完成”“已受理”“需重试”三种状态。 */
  private ResponseEntity<Result<Void>> submissionResponse(
      AnalysisDispatchService.SubmissionResult result) {
    return switch (result) {
      case ACCEPTED -> ResponseEntity.accepted().body(Result.ok());
      case RATE_LIMITED -> throw new BusinessException(ErrorCode.RATE_LIMITED, "系统繁忙，请稍后再试");
      case DUPLICATE -> throw new BusinessException(ErrorCode.CONFLICT, "相同视频和分析目标正在处理中");
      case FAILED -> throw new BusinessException(ErrorCode.INTERNAL_ERROR, "任务提交失败");
    };
  }
}
