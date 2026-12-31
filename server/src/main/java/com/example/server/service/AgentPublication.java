package com.example.server.service;

import static com.example.server.service.ToolArguments.field;

import com.example.server.dto.AgentState;
import com.example.server.dto.VideoContext;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashSet;
import java.util.List;

/** Validate the final answer before any persistent change to the draft. */
record AgentPublication(AgentState state, AgentNotebook notebook) {
  static AgentPublication prepare(
      AgentNotebook book, AgentModel.Action decision, VideoContext context) {
    return prepare(book, decision, context, NoteOutline::local);
  }

  static AgentPublication prepare(
      AgentNotebook book,
      AgentModel.Action decision,
      VideoContext context,
      java.util.function.UnaryOperator<List<AgentNotebook.Block>> arrange) {
    var args = decision.arguments();
    String goal = context.userGoal();
    NoteWriting.verify(book);
    var pending = book.openTask();
    if (pending.isPresent())
      throw new IllegalArgumentException(
          "任务 "
              + pending.get().id()
              + " 仍为 OPEN。补齐正文后用原ID标记 DONE，无法核实用 UNRESOLVED 并说明 reason。"
              + (book.blocks().isEmpty() ? "" : "处理完所有待办后单独调用 finish。"));
    var publishing = book;
    boolean direct = decision.name().equals("answer");
    if (direct) {
      if (!book.blocks().isEmpty()) throw new IllegalArgumentException("已有正文，请用finish");
      String answer = field(args, "body", 64000);
      if (EvidenceIndex.LINK.matcher(answer).find())
        throw new IllegalArgumentException("带引文的回答请使用writeSection和citations");
      publishing = book.edit(new AgentNotebook.Block("answer", "回答", answer, List.of()), false);
    }
    if (publishing.blocks().isEmpty() || book.target() != null && !book.revised())
      throw new IllegalArgumentException("请先完成正文或指定修订");
    String title = direct ? "视频解读" : field(args, "title", 180);
    var checks = items(args, "uncertainty");
    book.tasks().values().stream()
        .filter(t -> t.status() == AgentNotebook.Status.UNRESOLVED)
        .map(t -> t.title() + " " + t.reason())
        .forEach(checks::add);
    String gap = context.gapWarning();
    if (!gap.isBlank()) checks.add(gap);
    var supplements = items(args, "supplements");
    supplements.removeAll(checks);
    if (!direct && publishing.blocks().size() > 1)
      publishing =
          publishing.arranged(
              book.target() == null && !book.planned()
                  ? arrange.apply(book.blocks())
                  : NoteOutline.local(book.blocks()));
    var result =
        publishing.render(title, List.copyOf(supplements), GuideIllustrations.requested(goal));
    var state =
        new AgentState(
            goal,
            new AgentState.AgentPlan(goal, result.sections().stream().map(s -> s.title()).toList()),
            result,
            String.join("\n", checks),
            book.steps() + 1);
    return new AgentPublication(state, publishing);
  }

  private static LinkedHashSet<String> items(JsonNode args, String key) {
    var items = new LinkedHashSet<String>();
    var value = args.get(key);
    if (value == null || value.isNull()) return items;
    // Some providers still send a single text value for an optional list.
    for (var item : value.isArray() ? value : List.of(value)) {
      if (!item.isTextual()) throw new IllegalArgumentException(key + " 应为字符串数组");
      String text = item.asText().strip();
      if (!text.isBlank()) items.add(text);
    }
    return items;
  }
}
