package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.DirectoryEntry;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoInsight;
import com.example.server.media.vision.FrameInspector;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class AgentLoopService {
  private final AgentModel model;
  private final LongVideoContextService retrieval;
  private final AgentCheckpointService checkpoints;
  private final AgentTelemetry telemetry;
  private final FrameInspector frames;
  private final TaskEventService events;
  private final int windowTokens;
  private final long maxDurationMs, maxEstimatedTokens;
  private final double maxEstimatedCost;
  private List<AgentExtension> extensions = List.of();

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void register(List<AgentExtension> plugins) {
    extensions = List.copyOf(plugins);
  }

  public AgentLoopService(
      AgentModel model,
      LongVideoContextService retrieval,
      AgentCheckpointService checkpoints,
      AgentTelemetry telemetry,
      FrameInspector frames,
      TaskEventService events,
      @Value("${agent.context.window-tokens:65536}") int window,
      @Value("${agent.budget.max-duration-ms:1800000}") long duration,
      @Value("${agent.budget.max-estimated-tokens:2500000}") long tokens,
      @Value("${agent.budget.max-estimated-cost:0}") double cost) {
    this.model = model;
    this.retrieval = retrieval;
    this.checkpoints = checkpoints;
    this.telemetry = telemetry;
    this.frames = frames;
    this.events = events;
    if (window < 1 || duration < 1 || tokens < 1 || cost < 0)
      throw new IllegalArgumentException("Agent 预算无效");
    windowTokens = window;
    maxDurationMs = duration;
    maxEstimatedTokens = tokens;
    maxEstimatedCost = cost;
  }

  public VideoInsight insight(VideoContext context, List<DirectoryEntry> entries) {
    return model.insight(AgentPrompt.overview(context, entries, Math.min(windowTokens / 2, 24000)));
  }

  public AgentState run(Long id, VideoContext context) {
    if (context.segments().isEmpty() || context.userGoal().isBlank())
      throw new IllegalArgumentException("缺少视频证据或目标");
    return executeWithinBudget(() -> investigate(id, context));
  }

  public String followUp(
      Long id,
      VideoContext context,
      java.util.function.Consumer<String> phase,
      java.util.function.Consumer<String> delta) {
    return executeWithinBudget(
        () ->
            new FollowUpAgent(model, retrieval, frames, telemetry)
                .answer(id, context, phase, delta));
  }

  record BudgetLimit(long tokens, double cost, double scale) {}

  BudgetLimit dynamicBudget(VideoContext context, boolean persist, boolean scoped) {
    double scale = 1.0;
    if (persist && !scoped && context != null && !context.segments().isEmpty()) {
      double minutes = context.timelineEndMs() / 60_000.0;
      long sourceChars = 0, visualFrames = 0;
      for (var seg : context.segments()) {
        sourceChars += seg.transcript().length();
        for (String line : seg.ocrTexts()) sourceChars += line.length();
        visualFrames += seg.evidenceFrames().size();
      }
      double durationFactor = 1.0 + Math.max(0.0, minutes - 15.0) / 25.0;
      double textDensityFactor = 1.0 + Math.max(0.0, sourceChars - 8_000.0) / 15_000.0;
      double visualDensityFactor = 1.0 + Math.max(0.0, visualFrames - 30.0) / 80.0;
      double densityFactor = Math.max(textDensityFactor, visualDensityFactor);
      scale = Math.clamp(0.6 * durationFactor + 0.4 * densityFactor, 1.0, 4.0);
    }
    long tokens = Math.round(maxEstimatedTokens * scale);
    double cost = maxEstimatedCost > 0 ? maxEstimatedCost * scale : 0.0;
    return new BudgetLimit(tokens, cost, scale);
  }

  static boolean isResultValid(AnalysisResult result) {
    return result != null
        && !result.title().isBlank()
        && (!result.guide().isBlank() || !result.conclusions().isEmpty());
  }

  private AgentState investigate(Long id, VideoContext context) {
    String goal = context.userGoal();
    var plan = id == null ? null : checkpoints.loadPlan(id, goal);
    var session = new AgentSession(id, goal, checkpoints);
    var book = session.restore();
    var directory = retrieval.buildDirectory(id, context);
    String overview = AgentPrompt.overview(context, directory, Math.min(24000, windowTokens / 4));
    var budget = dynamicBudget(context, true, book.target() != null);
    telemetry.setBudgetOverride(budget.tokens(), budget.cost());
    telemetry.phase("调查证据与撰写文稿");
    telemetry.notebookProgress(book);
    var tools = new AgentTools(id, context, model, retrieval, frames, extensions, session);
    var prompts = new AgentPrompt(context, overview, plan, windowTokens, tools.index);
    var batch = new AgentToolBatch(tools, session, windowTokens, telemetry);
    var run = new Run(id, goal, budget, book);
    run.signal("session.started", "已读取视频目录和任务记录");

    if (book.target() == null
        && book.steps() == 0
        && book.blocks().isEmpty()
        && book.tasks().isEmpty()
        && NotePlanner.requested(goal)) {
      if (id != null) session.steer(AnalysisRuns.steering());
      telemetry.phase("规划笔记大纲");
      run.signal("plan.started", "正在规划章节并检查视频覆盖范围");
      book =
          NotePlanner.create(
              book,
              context,
              directory,
              plan,
              session.notes(),
              model,
              telemetry,
              windowTokens,
              run::beforeDecision);
      if (book.planned()) {
        String titles =
            book.tasks().values().stream().map(t -> t.id() + " " + t.title()).toList().toString();
        book =
            run.commit(
                new AgentToolBatch.Step(
                    book, NotePlanner.TOOL, titles, "已保存大纲，共 " + book.tasks().size() + " 章", true),
                session);
      } else telemetry.phase("检查可用画面与证据");
    }

    while (true) {
      run.beforeDecision();
      String steering = id == null ? "" : AnalysisRuns.steering();
      if (session.steer(steering)) run.signal("steering.received", "正在处理补充要求");

      AgentModel.Action decision;
      if (book.planned()) {
        String phase = session.writing.begin(book);
        telemetry.phase(phase);
        run.signal(book.openTask().isEmpty() ? "review.started" : "chapter.started", phase);
      }
      if (session.writing.autoFinish(book)) {
        telemetry.incrementCurrent("noteReviewLimit", 1);
        decision = session.writing.finish(book);
      } else {
        var visible = tools.visible(book);
        var prompt = prompts.prepare(book, session, visible, model);
        if (prompt.notebook() != book) {
          book = prompt.notebook();
          run.signal("context.compacted", "已整理工作区，保留主题、证据索引和章节");
          run.check("整理上下文");
        }
        run.signal("model.started", "正在结合证据决定下一步");
        decision = model.decide(prompt.instruction(), prompt.observation(), visible);
      }
      AnalysisRuns.checkControl();
      run.check("模型");
      var calls = batch.plan(decision);
      if (book.planned() && calls.size() > 8) calls = calls.subList(0, 8);
      run.signal("model.completed", "已选择 " + calls.size() + " 项操作");

      AgentTools.Edit rejected = null;
      if (decision.isPublication()) {
        try {
          return run.publish(
              AgentPublication.prepare(book, decision, context, run::arrange),
              steering,
              session.notes());
        } catch (AnalysisRuns.DirectionChanged changed) {
          rejected = AgentTools.Edit.failed(book, "收到新要求，重新检查后再提交");
        } catch (IllegalArgumentException invalid) {
          rejected = AgentTools.Edit.failed(book, invalid.getMessage());
        }
      }
      if (book.planned() && rejected != null && book.openTask().isPresent()) {
        rejected = AgentTools.Edit.failed(book, "大纲尚有未写章节，请使用 writeSection 保存当前章节和引文。");
        session.writing.failedWrite();
      }
      session.startTurn(decision);
      book =
          batch.execute(
              book,
              calls,
              rejected,
              name -> run.signal("tool.started", "开始 " + name),
              step -> run.commit(step, session));
      if (session.finishTurn(book)) {
        book = AgentWorkingMemory.shift(book);
        run.signal("context.recovery", "调查重复，已整理证据，正在检查缺口并继续撰写");
        telemetry.incrementCurrent("contextRecoveries", 1);
      }
    }
  }

  /**
   * Only this attempt's checkpoints, events and carried usage belong here, never on the singleton.
   */
  private final class Run {
    private final Long id;
    private final String goal;
    private final BudgetLimit budget;
    private final String run = java.util.Objects.toString(AnalysisRuns.claimedRun(), "");
    private final long carried;
    private final double accrued;
    private boolean outlineAttempted;

    Run(Long id, String goal, BudgetLimit budget, AgentNotebook book) {
      this.id = id;
      this.goal = goal;
      this.budget = budget;
      boolean resumed = !run.isEmpty() && run.equals(book.usageRun());
      carried = resumed ? book.tokens() : 0;
      accrued = resumed ? book.cost() : 0;
    }

    List<AgentNotebook.Block> arrange(List<AgentNotebook.Block> blocks) {
      var usage = check("整理目录");
      if (outlineAttempted
          || blocks.size() > 48
          || AgentExecutionBudget.remainingMillis() < 8000
          || carried + usage.estimatedTokens() + 18000 >= budget.tokens()
          || budget.cost() > 0 && accrued > 0) return NoteOutline.local(blocks);
      outlineAttempted = true;
      signal("outline.started", "正在整理章节层级与顺序");
      telemetry.phase("整理章节层级与顺序");
      return NoteOutline.arrange(blocks, goal, model, telemetry);
    }

    void signal(String kind, String text) {
      if (id != null) events.agent(id, goal, kind, text);
    }

    AgentTelemetry.BudgetUsage check(String stage) {
      AgentExecutionBudget.check(stage);
      var usage = telemetry.currentUsage();
      String reason;
      if (usage.estimatedTokens() > budget.tokens())
        reason = "Agent 超过最大 Token 预算 " + budget.tokens();
      else if (budget.cost() > 0 && usage.estimatedCost() > budget.cost())
        reason = "Agent 超过最大成本预算 " + budget.cost();
      else return usage;
      telemetry.incrementCurrent("budgetTerminations", 1);
      throw new BudgetExceededException(stage + " 后终止：" + reason);
    }

    // Reaching the exact limit permits a final commit, but never another model call.
    void beforeDecision() {
      checkTotal(check("决策"), true);
    }

    private void checkTotal(AgentTelemetry.BudgetUsage usage, boolean beforeModel) {
      long tokens = carried + usage.estimatedTokens();
      double cost = accrued + usage.estimatedCost();
      if ((beforeModel ? tokens >= budget.tokens() : tokens > budget.tokens())
          || budget.cost() > 0 && (beforeModel ? cost >= budget.cost() : cost > budget.cost()))
        throw new BudgetExceededException(beforeModel ? "本次运行累计资源已用完" : "达到累计资源上限");
    }

    AgentState publish(AgentPublication publication, String steering, String notes) {
      checkTotal(check("发布"), false);
      if (id != null) {
        AnalysisRuns.expectSteering(steering);
        checkpoints.publish(id, publication.state(), publication.notebook().withDirections(notes));
      }
      return publication.state();
    }

    AgentNotebook commit(AgentToolBatch.Step step, AgentSession session) {
      var usage = telemetry.currentUsage();
      String tool = step.tool();
      var book =
          session.recordStep(
              step, run, carried + usage.estimatedTokens(), accrued + usage.estimatedCost());
      telemetry.notebookProgress(book);
      telemetry.incrementCurrent("action." + tool, 1);
      signal(
          step.valid() ? "tool.completed" : "tool.failed",
          "第 " + book.steps() + " 步 · " + tool + (step.valid() ? " 已完成" : " 需调整"));
      check(tool);
      return book;
    }
  }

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
}
