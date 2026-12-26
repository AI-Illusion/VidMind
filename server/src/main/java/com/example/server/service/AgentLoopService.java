package com.example.server.service;

import com.example.server.config.TraceScope;
import com.example.server.dto.AgentState;
import com.example.server.dto.AnalysisMode;
import com.example.server.dto.AnalysisResult;
import com.example.server.dto.TaskStage;
import com.example.server.dto.TaskStatus;
import com.example.server.dto.VideoContext;
import com.example.server.service.mode.ModeProfile;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class AgentLoopService {
  private final DeepSeekUtils model;
  private final LongVideoContextService retrieval;
  private final AgentCheckpointService checkpoints;
  private final AgentTelemetry telemetry;
  private final FrameInspector frames;
  private final TaskEventService events;
  private final int maxActions;
  private final long maxDurationMs, maxEstimatedTokens;
  private final double maxEstimatedCost;
  private static final ToolSpecification FINISH_TOOL =
      tool("finish", "发布已写章节。uncertainty写未解决的问题，没有则为空串", "title", "uncertainty");
  private static final List<ToolSpecification> TOOLS =
      List.of(
          tool("getVideoOverview", "按页读取全片主题目录，每页10条，page从0开始", "page"),
          tool("searchEvidence", "检索原始语音、文字及时间，允许更换关键词补证", "query"),
          tool("readTimeline", "读取给定毫秒附近的连续原文及相邻片段", "at"),
          tool("inspectFrame", "回看指定毫秒的实际画面并回答问题", "at", "question"),
          tool("inspectClip", "在指定毫秒起的6秒内抽取三帧调查变化", "at", "question"),
          tool("delegateResearch", "并行独立检索两个子问题并返回原始命中", "query", "other"),
          tool("saveFinding", "保存值得跨轮保留的事实、时间或证据缺口", "note"),
          tool(
              "writeSection",
              "新增章节。id为稳定英文标识，starts为原始片段起点毫秒，以逗号分隔，纯扩展可空；图文精讲中涉及关键画面/图表/演示时在body独占一行写[[frame:MM:SS|画面说明]]",
              "id",
              "heading",
              "body",
              "starts"),
          tool("readSection", "读取指定章节全文", "id"),
          tool("reviewSection", "按需对照原始证据独立语义审阅，返回问题和建议", "id"),
          tool(
              "reviseSection",
              "完整重写指定章节，保留原id，starts同writeSection",
              "id",
              "heading",
              "body",
              "starts"),
          FINISH_TOOL);

  private static ToolSpecification tool(String name, String description, String... fields) {
    var schema = JsonObjectSchema.builder();
    for (String field : fields) schema.addStringProperty(field, field);
    return ToolSpecification.builder()
        .name(name)
        .description(description)
        .parameters(schema.required(fields).build())
        .build();
  }

  public AgentLoopService(
      DeepSeekUtils model,
      LongVideoContextService retrieval,
      AgentCheckpointService checkpoints,
      AgentTelemetry telemetry,
      FrameInspector frames,
      TaskEventService events,
      @Value("${agent.budget.max-actions:60}") int actions,
      @Value("${agent.budget.max-duration-ms:120000}") long duration,
      @Value("${agent.budget.max-estimated-tokens:800000}") long tokens,
      @Value("${agent.budget.max-estimated-cost:0}") double cost) {
    this.model = model;
    this.retrieval = retrieval;
    this.checkpoints = checkpoints;
    this.telemetry = telemetry;
    this.frames = frames;
    this.events = events;
    if (actions < 1 || duration < 1 || tokens < 1 || cost < 0)
      throw new IllegalArgumentException("Agent 预算无效");
    maxActions = actions;
    maxDurationMs = duration;
    maxEstimatedTokens = tokens;
    maxEstimatedCost = cost;
  }

  public AgentState run(Long id, VideoContext context, ModeProfile profile) {
    if (context.segments().isEmpty() || context.userGoal().isBlank())
      throw new IllegalArgumentException("缺少视频证据或目标");
    return executeWithinBudget(() -> investigate(id, context, profile, true));
  }

  public AgentState followUp(Long id, VideoContext context, ModeProfile profile) {
    return executeWithinBudget(() -> investigate(id, context, profile, false));
  }

  private AgentState investigate(
      Long id, VideoContext context, ModeProfile profile, boolean persist) {
    Long indexId = id;
    if (!persist) id = null;
    long started = System.nanoTime();
    String goal = context.userGoal();
    var mode = profile == null ? AnalysisMode.GENERAL : profile.mode();
    var plan = id == null ? null : checkpoints.loadPlan(id, goal, mode);
    AgentNotebook book = id == null ? null : checkpoints.notebook(id, goal, mode);
    if (book == null) book = AgentNotebook.empty();
    var directory = retrieval.buildDirectory(indexId, context);
    String instruction =
        """
       以用户目标为准，每次只选一个工具。目录仅供导航，按需查阅原文、跨时间补证、回看画面。
       简短问题证据充分可直接用 Markdown 回答。长稿按知识点 writeSection，可跨多个不连续时段，
       不把物理切片当章节。高风险或冲突内容可 reviewSection，再决定补查、修订或保留疑问。
       明确区分视频事实、推断和课外扩展，引用实际片段时间 [MM:SS]，严禁编造原话。
       长视频按主题逐章推进：查清一个主题后立即 writeSection 落盘，再调研下一主题，避免连续检索多轮才动笔。
       保留重要发现用 saveFinding。缺证时标注不确定性，不反复调用相同工具。
       有章节后必须用 finish 发布，不重复输出已写正文。只返回工具调用或最终回答，勿输出内部思考。
       """
            + (profile == null ? "" : profile.focus() + profile.writing() + profile.review());
    if (!persist) instruction += "本次为追问，聚焦当前问题，优先直接回答。";
    String formattedDirectory = formatDirectory(directory, 0);
    boolean fullOverviewIncluded =
        context.segments().size() <= 6
            || (directory.size() <= 20 && formattedDirectory.length() <= 4800);
    String overview =
        context.segments().size() <= 6
            ? timeline(context, 0, context.segments().size(), 4200)
            : clip(formattedDirectory, 4800);
    List<ToolSpecification> availableTools =
        fullOverviewIncluded
            ? TOOLS.stream().filter(t -> !"getVideoOverview".equals(t.name())).toList()
            : TOOLS;
    int budget = actionBudget(context, directory.size(), mode, persist, book.target() != null);
    telemetry.valueCurrent("actionBudget", budget);
    int runSteps = 0;
    String previous = "";
    int repeated = 0;
    while (runSteps < budget) {
      checkBudget(started, "决策");
      int remaining = budget - runSteps;
      boolean canFinishNow =
          !book.blocks().isEmpty()
              && (book.target() == null || book.findings().contains("updated:" + book.target()));
      List<ToolSpecification> stepTools =
          remaining == 1 && canFinishNow ? List.of(FINISH_TOOL) : availableTools;
      String wrapUpNotice = "";
      if (canFinishNow && remaining == 1) {
        wrapUpNotice = "\n【最后一步】剩余行动次数仅剩 1 次，必须立即调用 finish 发布已写章节，不要再继续检索或写作。";
      } else if (canFinishNow && remaining <= 3) {
        wrapUpNotice = "\n【即将达到步数上限】请尽快完成当前收尾并调用 finish 发布，避免行动预算耗尽导致未发布。";
      } else if (remaining <= 3 && book.blocks().isEmpty()) {
        wrapUpNotice = "\n【即将达到步数上限】尚未写入正文，请尽快 writeSection 并 finish 或直接输出完整回答。";
      }
      String scope = book.target() == null ? "全部" : "只能修订 " + book.target();
      long available = maxEstimatedTokens - telemetry.currentUsage().estimatedTokens();
      int window = (int) Math.clamp(available / 4, 800L, 6500L);
      String history = String.join("\n", book.recent());
      String observation =
          "目标 "
              + goal
              + "\n修订要求 "
              + (plan == null ? "" : plan.tasks())
              + "\n可编辑范围 "
              + scope
              + "\n全片目录（共 "
              + directory.size()
              + " 条"
              + (fullOverviewIncluded ? "，已完整展示" : "，每页10条，可调用 getVideoOverview 翻页")
              + "），片尾毫秒 "
              + context.segments().getLast().endMs()
              + "\n"
              + clip(overview, Math.max(window, 4800))
              + "\n已写章节 "
              + book.blocks().stream().map(b -> b.id() + " " + b.heading()).toList()
              + "\n保留发现 "
              + clip(book.findings().toString(), 2200)
              + "\n最近工具反馈 "
              + history.substring(Math.max(0, history.length() - window))
              + "\n剩余行动次数（含提交） "
              + remaining
              + wrapUpNotice;
      var action = model.decide(instruction, observation, stepTools);
      checkBudget(started, "模型");
      String name = action.name();
      JsonNode args =
          action.arguments() == null
              ? com.fasterxml.jackson.databind.node.MissingNode.getInstance()
              : action.arguments();
      String fingerprint = name + args;
      telemetry.incrementCurrent("action." + name, 1);
      repeated = fingerprint.equals(previous) ? repeated + 1 : 0;
      previous = fingerprint;
      if (repeated >= 2) throw new BudgetExceededException("连续重复相同操作，停止执行");
      if (id != null)
        events.publishAnalysis(
            id,
            goal,
            mode,
            TaskStatus.of(TaskStatus.State.PROCESSING, "第 " + (book.steps() + 1) + " 步 · " + name),
            TaskStage.AGENT_LOOP);
      String result;
      try {
        switch (name) {
          case "getVideoOverview" -> {
            int offset = Math.toIntExact(number(args, "page"));
            int totalPages = Math.max(1, (directory.size() + 9) / 10);
            if (offset >= totalPages)
              throw new IllegalArgumentException(
                  "目录页超出范围，共 " + totalPages + " 页（0-" + (totalPages - 1) + "）");
            var pageItems = directory.stream().skip(offset * 10L).limit(10).toList();
            result =
                "第 "
                    + (offset + 1)
                    + "/"
                    + totalPages
                    + " 页\n"
                    + formatDirectory(pageItems, offset * 10);
          }
          case "readTimeline" -> result = near(context, number(args, "at"));
          case "searchEvidence" -> result = search(indexId, context, field(args, "query", 500));
          case "delegateResearch" ->
              result =
                  parallel(indexId, context, field(args, "query", 500), field(args, "other", 500));
          case "inspectFrame", "inspectClip" -> {
            long at = number(args, "at");
            String question = field(args, "question", 400);
            var samples = new ArrayList<String>();
            for (int i = 0; i < (name.equals("inspectClip") ? 3 : 1); i++) {
              long time = at + i * 3000L;
              if (i > 0 && time >= context.segments().getLast().endMs()) break;
              samples.add(frames.inspect(context, time, question));
            }
            result = samples.toString();
          }
          case "saveFinding" -> result = field(args, "note", 600);
          case "readSection" -> result = book.section(field(args, "id", 48)).body();
          case "reviewSection" -> {
            var section = book.section(field(args, "id", 48));
            var sources =
                context.segments().stream()
                    .filter(seg -> section.starts().contains(seg.startMs()))
                    .toList();
            result =
                model.review(
                    "目标 "
                        + goal
                        + "\n正文 "
                        + section.body()
                        + "\n原始材料 "
                        + clip(
                            sources.stream().map(AgentLoopService::evidence).toList().toString(),
                            6500));
          }
          case "writeSection", "reviseSection" -> {
            String key = field(args, "id", 48);
            var starts = new java.util.LinkedHashSet<Long>();
            for (String raw : args.path("starts").asText("").split(",")) {
              if (raw.isBlank()) continue;
              long at = Long.parseLong(raw.trim());
              if (context.segments().stream().noneMatch(seg -> seg.startMs() == at))
                throw new IllegalArgumentException("引用必须使用真实片段起始毫秒");
              starts.add(at);
            }
            var block =
                new AgentNotebook.Block(
                    key,
                    field(args, "heading", 180),
                    field(args, "body", 14000),
                    List.copyOf(starts));
            book = book.edit(block, name.equals("reviseSection"));
            result =
                "已保存 "
                    + key
                    + "，结尾 "
                    + block.body().substring(Math.max(0, block.body().length() - 280));
          }
          case "answer", "finish" -> {
            if (name.equals("answer") && !book.blocks().isEmpty())
              throw new IllegalArgumentException("已存在章节，请用 finish 提交");
            if (name.equals("answer") && book.blocks().isEmpty()) {
              var block =
                  new AgentNotebook.Block("answer", "回答", field(args, "body", 30000), List.of());
              book = book.edit(block, false);
            }
            if (book.blocks().isEmpty()) throw new IllegalArgumentException("请先写正文");
            if (book.target() != null && !book.findings().contains("updated:" + book.target()))
              throw new IllegalArgumentException("尚未修订目标章节");
            String title = name.equals("finish") ? field(args, "title", 180) : "视频解读";
            String warning = args.path("uncertainty").asText("");
            var output = book.render(title, context);
            var finalPlan =
                new AgentState.AgentPlan(
                    goal, book.blocks().stream().map(AgentNotebook.Block::heading).toList());
            var state =
                new AgentState(goal, finalPlan, output, clip(warning, 700), book.steps() + 1);
            checkBudget(started, "发布");
            if (id != null) {
              checkpoints.publish(id, state, mode, book);
            }
            return state;
          }
          default -> throw new IllegalArgumentException("无效动作");
        }
      } catch (IllegalArgumentException | ArithmeticException invalid) {
        AgentExecutionBudget.propagateCancellation(invalid);
        if (invalid.getCause() != null) throw invalid;
        result = "参数错误，请调整：" + invalid.getMessage();
      }
      checkBudget(started, name);
      book = book.observe(name + " " + clip(result, 1800), name.equals("saveFinding"));
      runSteps++;
      if (id != null) checkpoints.saveNotebook(id, goal, mode, book);
    }
    throw new BudgetExceededException("行动预算已耗尽，文稿尚未发布");
  }

  int actionBudget(
      VideoContext context, int directorySize, AnalysisMode mode, boolean persist, boolean scoped) {
    if (!persist) return Math.min(maxActions, 12);
    if (scoped) return Math.min(maxActions, 16);
    long endMs = context.segments().getLast().endMs();
    double minutes = Math.max(0L, endMs) / 60_000.0;
    int base = mode == AnalysisMode.LEARNING ? 16 : 12;
    int adaptive = base + (int) Math.ceil(minutes * 0.6) + Math.max(0, directorySize);
    return Math.clamp((long) adaptive, 1, maxActions);
  }

  private String parallel(Long id, VideoContext context, String q1, String q2) {
    var deadline = AgentExecutionBudget.captureDeadlineNanos();
    var trace = telemetry.currentTraceId();
    var parent = TraceScope.current();
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      var futures =
          List.of(q1, q2).stream()
              .distinct()
              .map(
                  q ->
                      executor.submit(
                          () -> {
                            try (var budget = AgentExecutionBudget.inherit(deadline);
                                var scope = telemetry.bindScope(trace);
                                var mdc = TraceScope.propagate(parent)) {
                              return clip(search(id, context, q), 1600);
                            }
                          }))
              .toList();
      var answers = new ArrayList<String>();
      for (var future : futures) answers.add(future.get());
      return String.join("\n", answers);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new java.util.concurrent.CancellationException();
    } catch (java.util.concurrent.ExecutionException ex) {
      AgentExecutionBudget.propagateCancellation(ex);
      throw new IllegalStateException(ex.getCause());
    }
  }

  private String search(Long id, VideoContext context, String query) {
    var hits =
        retrieval.searchEvidenceDirect(
            id, new VideoContext(context.source(), query, context.segments()));
    return hits.stream()
        .limit(6)
        .map(h -> h.startMs() + "-" + h.endMs() + " " + h.source() + " " + h.snippet())
        .toList()
        .toString();
  }

  private static String formatDirectory(
      List<com.example.server.dto.DirectoryEntry> entries, int startIndex) {
    if (entries == null || entries.isEmpty()) return "";
    var sb = new StringBuilder();
    for (int i = 0; i < entries.size(); i++) {
      var e = entries.get(i);
      sb.append(startIndex + i + 1)
          .append(". [")
          .append(e.startMs())
          .append('-')
          .append(e.endMs())
          .append("ms] ")
          .append(clip(e.summary(), 140));
      if (!e.keywords().isEmpty()) {
        sb.append(" | 词: ").append(String.join("、", e.keywords().stream().limit(6).toList()));
      }
      sb.append('\n');
    }
    return sb.toString().trim();
  }

  private static String field(JsonNode args, String key, int max) {
    String text = args.path(key).asText("").trim();
    if (text.isBlank() || text.length() > max)
      throw new IllegalArgumentException(key + " 不能为空或超过 " + max + " 字");
    return text;
  }

  private static long number(JsonNode args, String key) {
    long n = Long.parseLong(field(args, key, 15));
    if (n < 0) throw new IllegalArgumentException("不能为负数");
    return n;
  }

  private static String clip(String value, int max) {
    return value.substring(0, Math.min(max, value.length()));
  }

  private static String evidence(VideoContext.VideoSegment seg) {
    return seg.startMs()
        + "-"
        + seg.endMs()
        + "ms 语音 "
        + seg.transcript()
        + " OCR "
        + seg.ocrTexts()
        + " 帧数 "
        + seg.evidenceFrames().size();
  }

  private static String timeline(VideoContext c, int from, int end, int cap) {
    return clip(
        String.join(
            "\n",
            c.segments().subList(from, end).stream().map(AgentLoopService::evidence).toList()),
        cap);
  }

  private static String near(VideoContext c, long at) {
    for (int i = 0; i < c.segments().size(); i++) {
      var s = c.segments().get(i);
      if (s.startMs() <= at && at < s.endMs())
        return timeline(c, Math.max(0, i - 1), Math.min(i + 2, c.segments().size()), 3500);
    }
    throw new IllegalArgumentException("没有该时刻的证据");
  }

  static boolean isResultValid(AnalysisResult result, ModeProfile profile) {
    return result != null
        && !result.title().isBlank()
        && (!result.guide().isBlank() || !result.conclusions().isEmpty());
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
}
