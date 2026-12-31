package com.example.server.service;

import static com.example.server.service.ToolArguments.field;

import com.example.server.service.AgentModel.Action;
import com.example.server.service.AgentTools.Edit;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Consecutive reads share a snapshot. Commit their results in source order before the next write.
 */
record AgentToolBatch(
    AgentTools tools, AgentSession session, int windowTokens, AgentTelemetry telemetry) {
  private static final Semaphore READS = new Semaphore(4, true);

  // Deduplicate identical writes once per response. Reads only share a snapshot until a write.
  List<Action> plan(Action decision) {
    if (decision.actions().isEmpty()) return List.of(decision);
    var calls = new ArrayList<Action>();
    var reads = new HashSet<Action>();
    var writes = new HashSet<Action>();
    for (var action : decision.actions()) {
      if (tools.independent(action.name())) {
        if (reads.add(action)) calls.add(action);
      } else if (writes.add(action)) {
        reads.clear();
        calls.add(action);
      }
    }
    return calls;
  }

  record Step(AgentNotebook book, String tool, String raw, String view, boolean valid) {}

  AgentNotebook execute(
      AgentNotebook book,
      List<Action> calls,
      Edit rejectedPublication,
      Consumer<String> startTool,
      Function<Step, AgentNotebook> commit) {
    int priorSteps = book.steps();
    boolean writeFailed = false;
    for (int start = 0; start < calls.size(); ) {
      AnalysisRuns.checkControl();
      var first = calls.get(start);
      boolean read = tools.independent(first.name());
      int end = start + 1;
      while (read && end < calls.size() && tools.independent(calls.get(end).name())) end++;
      var group = calls.subList(start, end);
      for (var action : group) startTool.accept(action.name());
      List<Edit> results;
      if (rejectedPublication != null) results = List.of(rejectedPublication);
      else if (first.isPublication()) results = List.of(Edit.failed(book, "请核对本轮结果后单独发布"));
      else if (writeFailed && !read) results = List.of(Edit.failed(book, "前序写入失败，确认依赖后再提交此操作"));
      else if (group.size() > 1) results = parallel(book, group);
      else results = List.of(tools.invoke(book, first.name(), first.arguments()));

      for (int i = 0; i < results.size(); i++) {
        var result = results.get(i);
        var step = observe(book, group.get(i), result, read, priorSteps);
        if (!read && !result.success()) writeFailed = true;
        book = commit.apply(step);
        // Do not accept a second chapter from a decision made before the current checkpoint.
        if (book.planned() && !read) {
          if (!step.valid() && step.tool().equals("writeSection")) session.writing.failedWrite();
          return book;
        }
      }
      start = end;
    }
    return book;
  }

  private Step observe(
      AgentNotebook before, Action action, Edit result, boolean read, int priorSteps) {
    String tool = action.name();
    // A parallel result has the group's initial snapshot, not the preceding step's reading cursor.
    var book = read ? before : result.book();
    String raw = result.message();
    String view;
    boolean valid = result.success();
    int pageSize = "inspectClip".equals(tool) ? 4_000 : Math.min(windowTokens / 4, 8_000);
    try {
      view =
          ToolArguments.page(
              raw,
              result.success()
                  ? action.arguments()
                  : com.fasterxml.jackson.databind.node.MissingNode.getInstance(),
              pageSize);
    } catch (IllegalArgumentException | ArithmeticException invalid) {
      valid = false;
      view = "分页位置无效，请从offset=0重试";
    }
    if (!valid) return new Step(book, tool, raw, view, false);
    book =
        book.withReading(
            tools.index.coverage(book.reading(), action, book.steps() + 1, pageSize, raw));
    if (tool.equals("readEvidence")
        && book.reading().sources().equals(before.reading().sources())
        && action.arguments().path("purpose").asText("").isBlank()) {
      String evidenceId = field(action.arguments(), "id", 32);
      var prior = book.reading().sources().get(evidenceId);
      if (prior != null && view.length() > 320)
        view =
            ToolArguments.clip(view, 240)
                + "… 此页已读，按需用readEvidence指定purpose和offset核实引文，或查历史 #"
                + prior.step();
    }
    if (tool.equals("readTimeline")
        && book.reading().sources().equals(before.reading().sources())
        && view.length() > 500)
      view =
          ToolArguments.clip(view, 360)
              + "… 此页时间轴已调取。用readHistory查看本步完整记录，核对单段引文可用readEvidence并说明purpose。";
    if (tool.equals("updateTasks") && result.book() != before) {
      String task = field(action.arguments(), "id", 48);
      String previousFocus = book.reading().focus();
      boolean open = book.tasks().get(task).status() == AgentNotebook.Status.OPEN;
      if (open && !previousFocus.isBlank() && !previousFocus.equals(task))
        book = AgentWorkingMemory.changeTopic(book, priorSteps);
      if (open || task.equals(previousFocus))
        book = book.withReading(book.reading().focus(open ? task : ""));
    }
    if (tool.equals("writeSection")) book = AgentWorkingMemory.changeTopic(book, priorSteps);
    session.observeSuccess(before, book, tool, view, read);
    return new Step(book, tool, raw, view, true);
  }

  private List<Edit> parallel(AgentNotebook b, List<Action> actions) {
    if (actions.stream().anyMatch(a -> !tools.independent(a.name())))
      throw new IllegalArgumentException("并行分组只允许独立读取");
    var deadline = AgentExecutionBudget.captureDeadlineNanos();
    var trace = telemetry.currentTraceId();
    var parent = com.example.server.config.TraceScope.current();
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var jobs =
          actions.stream()
              .map(
                  a ->
                      executor.submit(
                          () -> {
                            try (var budget = AgentExecutionBudget.inherit(deadline);
                                var scope = telemetry.bindScope(trace);
                                var mdc = com.example.server.config.TraceScope.propagate(parent)) {
                              if (!READS.tryAcquire(
                                  AgentExecutionBudget.remainingMillis(), TimeUnit.MILLISECONDS))
                                throw new AgentLoopService.BudgetExceededException("并行工具等待超时");
                              try {
                                return tools.invoke(b, a.name(), a.arguments());
                              } finally {
                                READS.release();
                              }
                            }
                          }))
              .toList();
      var results = new ArrayList<Edit>();
      for (var job : jobs) results.add(job.get());
      return results;
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new CancellationException();
    } catch (ExecutionException ex) {
      AgentExecutionBudget.propagateCancellation(ex);
      throw new IllegalStateException(ex.getCause());
    }
  }
}
