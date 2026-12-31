package com.example.server.service;

import com.example.server.dto.VideoContext;
import com.example.server.media.vision.FrameInspector;
import dev.langchain4j.agent.tool.ToolSpecification;
import java.util.*;
import java.util.function.Consumer;

/** A per-question policy sharing the main agent's model, evidence tools and execution budget. */
public record FollowUpAgent(
    AgentModel model,
    LongVideoContextService retrieval,
    FrameInspector frames,
    AgentTelemetry telemetry) {
  static final int MAX_TURNS = 4;
  public static final long TIMEOUT_MS = 60_000;
  private static final long ANSWER_RESERVE_MS = 12_000;
  private static final ToolSpecification SEARCH =
      AgentTools.spec("searchEvidence", "已有笔记不足时，用与当前问题相关的关键词检索本视频一次", "query");
  private static final ToolSpecification READ =
      AgentTools.spec("readEvidence", "核对检索命中的一个片段的原文，id 如 E2", "id");
  private static final ToolSpecification FRAME =
      AgentTools.spec("inspectFrame", "仅当文字不足以回答图表、板书或代码细节时，核对一个有依据的时间点。at 为毫秒", "at", "question");
  private static final String POLICY =
      """
      本次为追问，简明回答当前问题，使用中文 Markdown。先读已有笔记和最近对话，能回答时直接给出答案。
      信息不足才检索一次，按需核实一段原文。只有确实需要看图时才检查一个相关画面。每轮最多选一个工具。
      工具调用时不要附带回答。不要规划任务、撰写章节或复述整篇笔记。不要输出思考过程。
      沿用笔记中已有的时间戳，检索材料可引用返回的精确编号如 [E2]。不要编造引用或时间。
      用户要求配图时仅用已有的 [[frame:MM:SS|说明]] 格式，不输出外部图片地址。区分原片和补充解释，缺乏依据就直说。
      """;

  String answer(Long id, VideoContext context, Consumer<String> phase, Consumer<String> delta) {
    try (var budget = AgentExecutionBudget.open(TIMEOUT_MS)) {
      var allowed = new ArrayList<>(List.of(SEARCH));
      var prompt = new StringBuilder(context.userGoal());
      var times = new HashMap<String, Long>();
      for (int turn = 1; turn <= MAX_TURNS; turn++) {
        check();
        if (turn == MAX_TURNS || AgentExecutionBudget.remainingMillis() <= ANSWER_RESERVE_MS)
          allowed.clear();
        String label = turn == 1 ? "查阅已有笔记" : "整理回答";
        phase.accept(label);
        telemetry.phase(label);
        var decision =
            model.streamDecision(
                allowed.isEmpty() ? POLICY + "现在仅根据已有材料回答，明确说明无法核实的部分。" : POLICY,
                prompt.toString(),
                List.copyOf(allowed),
                delta);
        check();
        if ("answer".equals(decision.name())) {
          String answer = ToolArguments.field(decision.arguments(), "body", 32_000);
          String resolved =
              EvidenceIndex.LINK
                  .matcher(answer)
                  .replaceAll(
                      m -> {
                        Long ms = times.get(m.group(1));
                        if (ms == null) return "";
                        long sec = ms / 1000;
                        return sec >= 3600
                            ? "[%02d:%02d:%02d]".formatted(sec / 3600, sec / 60 % 60, sec % 60)
                            : "[%02d:%02d]".formatted(sec / 60, sec % 60);
                      });
          if (resolved.isBlank()) break;
          return resolved;
        }
        if (allowed.isEmpty()) break;
        // A provider can batch or invent calls. Authorize and execute at most one per turn.
        var call = decision.actions().isEmpty() ? decision : decision.actions().getFirst();
        if (!allowed.removeIf(spec -> spec.name().equals(call.name()))) {
          allowed.clear();
          continue;
        }
        if (AgentExecutionBudget.remainingMillis() <= ANSWER_RESERVE_MS) {
          allowed.clear();
          continue;
        }
        phase.accept(
            switch (call.name()) {
              case "searchEvidence" -> "检索视频证据";
              case "readEvidence" -> "核对片段原文";
              default -> "查看关键画面";
            });
        telemetry.incrementCurrent("action." + call.name(), 1);
        String material;
        try (var toolBudget =
            AgentExecutionBudget.open(
                Math.max(1, AgentExecutionBudget.remainingMillis() - ANSWER_RESERVE_MS))) {
          material = ToolArguments.clip(lookup(id, context, call, times), 4000);
          if ("searchEvidence".equals(call.name())) {
            if (!times.isEmpty()) allowed.add(READ);
            allowed.add(FRAME);
          }
        } catch (AgentExecutionBudget.DeadlineExceededException slow) {
          allowed.clear();
          material = "取证超时，请说明证据缺口。";
        } catch (RuntimeException failure) {
          AgentExecutionBudget.propagateCancellation(failure);
          telemetry.incrementCurrent("followUpToolFailures", 1);
          allowed.clear();
          material = "本轮证据暂不可用。";
        }
        prompt.append("\n本轮资料（").append(call.name()).append("）\n").append(material);
      }
      throw new IllegalStateException("追问未生成有效回答");
    }
  }

  private String lookup(
      Long id, VideoContext context, AgentModel.Action call, Map<String, Long> times) {
    var args = call.arguments();
    return switch (call.name()) {
      case "searchEvidence" -> {
        var hits =
            retrieval.searchForFollowUp(
                id, context.withGoal(ToolArguments.field(args, "query", 500)));
        yield hits.isEmpty() ? "没有匹配的证据。" : AgentTools.formatHits(context, hits, times::put);
      }
      case "readEvidence" -> {
        String key = ToolArguments.field(args, "id", 32);
        if (!times.containsKey(key)) yield "未检索到该片段，请根据已有资料回答。";
        var index = new EvidenceIndex(context);
        String material = ToolArguments.clip(index.evidence(key), 4000);
        for (var unit : index.units(key)) {
          if (material.contains(unit.display())) times.put(unit.id(), unit.at());
        }
        yield material;
      }
      case "inspectFrame" ->
          frames.inspect(
              context,
              ToolArguments.parseMillis(args, "at"),
              ToolArguments.field(args, "question", 400));
      default -> throw new IllegalArgumentException("追问不支持该工具");
    };
  }

  static void check() {
    if (Thread.currentThread().isInterrupted())
      throw new java.util.concurrent.CancellationException();
    AgentExecutionBudget.check("追问");
  }
}
