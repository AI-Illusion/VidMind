package com.example.server.service;

import com.example.server.dto.*;
import java.util.*;

/** A single analysis attempt. Durable sessions resume by notebook ID, follow-ups stay local. */
final class AgentSession {
  // Only a real state transition or new material advances a turn. Retrieval and compaction
  // are independent: a previously seen response remains available but does not reset the guard.
  final NoteWriting writing = new NoteWriting();
  private final Set<Integer> seen = new HashSet<>();
  private final Set<String> hits = new HashSet<>();
  private static final java.util.regex.Pattern HIT =
      java.util.regex.Pattern.compile("(?m)^(E[1-9][0-9]*) [0-9]+ms ");
  private int stagnant;
  private int repeated;
  private static final int DRAFT_AFTER_REVIEWS = 3;
  private int reviewTurns;
  private int readingTurns;
  private int scopedRewrites;
  private boolean readThisTurn;
  private boolean changedDraft;
  private boolean repeatedTask;
  private boolean progressed;
  private boolean advanced;
  private boolean rebuilding;
  private boolean resumed;
  private String feedback = "";

  private final Long media;
  private final String goal;
  private final AgentCheckpointService store;
  private final Map<Integer, String> localHistory = new LinkedHashMap<>();
  private String previous = "";
  private String steering = "";
  private Turn turn;

  // One decision may yield multiple steps. Store it only with the first committed result.
  record Turn(String goal, String directions, AgentModel.Action decision) {}

  AgentSession(Long media, String goal, AgentCheckpointService store) {
    this.media = media;
    this.goal = goal;
    this.store = media == null ? null : store;
  }

  AgentSession() {
    this(null, "", null);
  }

  AgentNotebook restore() {
    var book = store == null ? null : store.notebook(media, goal);
    if (book == null) return AgentNotebook.empty();
    previous = book.directions();
    resumed = book.steps() > 0;
    if (!resumed) return book;
    feedback = "已从检查点恢复。保留已有章节，优先完成未写主题，引用只核对所需原文，勿从头通读。";
    return book;
  }

  boolean steer(String incoming) {
    if (steering.equals(incoming)) return false;
    steering = incoming;
    writing.steer();
    scopedRewrites = 0;
    reviewTurns = 0;
    readingTurns = 0;
    stagnant = 0;
    rebuilding = false;
    feedback = "";
    return true;
  }

  String notes() {
    return merge(previous, steering);
  }

  static String merge(String previous, String additions) {
    if (previous.isBlank() || additions.startsWith(previous)) return additions;
    if (additions.isBlank() || previous.endsWith(additions)) return previous;
    return previous + "\n" + additions;
  }

  void startTurn(AgentModel.Action decision) {
    if (store != null) turn = new Turn(goal, notes(), decision);
  }

  AgentNotebook recordStep(AgentToolBatch.Step step, String run, long tokens, double cost) {
    String entry = "#" + (step.book().steps() + 1) + " " + step.tool() + " " + step.view();
    var next = step.book().observe(entry, notes(), run, tokens, cost);
    if (store == null) localHistory.put(next.steps(), step.raw());
    else store.historyStep(media, goal, next, step.tool(), step.raw(), turn);
    turn = null;
    return next;
  }

  String read(AgentNotebook book, int step) {
    if (step < 1 || step > book.steps()) return "未找到";
    return store == null
        ? localHistory.getOrDefault(step, "未找到")
        : store.readStep(media, book.session(), step);
  }

  String search(AgentNotebook book, String query) {
    if (store != null) return store.findSteps(media, book.session(), query, book.steps());
    return localHistory.entrySet().stream()
        .filter(e -> e.getKey() <= book.steps() && e.getValue().contains(query))
        .map(Map.Entry::getKey)
        .toList()
        .toString();
  }

  void observeSuccess(
      AgentNotebook before, AgentNotebook after, String tool, String view, boolean independent) {
    if (view.isBlank()) return;
    boolean changed =
        switch (tool) {
          case "readEvidence", "readTimeline" ->
              !before.reading().sources().equals(after.reading().sources());
          case "searchEvidence" -> {
            var matches = HIT.matcher(view);
            boolean fresh = false;
            while (matches.find()) {
              String id = matches.group(1);
              if (hits.add(id) && !after.reading().sources().containsKey(id)) fresh = true;
            }
            yield fresh;
          }
          case "updateTasks" -> {
            boolean moved = !before.tasks().equals(after.tasks());
            repeatedTask |= !moved;
            yield moved;
          }
          case "saveFinding" -> !before.findings().equals(after.findings());
          case "writeSection", "reviseSection", "patchSection" ->
              !before.blocks().equals(after.blocks())
                  && seen.add(Objects.hash(tool, after.blocks()));
          default ->
              !view.contains("无法确认") && !view.equals("未找到") && seen.add(Objects.hash(tool, view));
        };
    if ("reviseSection".equals(tool) && after.target() != null && after.revised()) scopedRewrites++;
    readThisTurn |= independent;
    changedDraft |= !before.blocks().equals(after.blocks());
    advanced |= changed;
    // A fresh review can be useful, but rephrasing a verdict does not advance the draft.
    progressed |=
        changed
            && switch (tool) {
              case "readTimeline",
                  "readEvidence",
                  "updateTasks",
                  "writeSection",
                  "reviseSection",
                  "patchSection",
                  "searchEvidence" ->
                  true;
              default -> false;
            };
    if (!changed && independent) repeated++;
  }

  boolean readyToPublishRevision(AgentNotebook book) {
    return scopedRewrites >= 2
        && book.target() != null
        && book.revised()
        && book.openTask().isEmpty();
  }

  boolean focusOnDraft() {
    return reviewTurns >= DRAFT_AFTER_REVIEWS || readingTurns >= 4;
  }

  boolean finishTurn(AgentNotebook book) {
    // Limit only the next decision. Recording a gap always allows further investigation.
    boolean focused = focusOnDraft();
    if (changedDraft || focused) readingTurns = 0;
    else if (readThisTurn && !book.reading().sources().isEmpty()) readingTurns++;
    readThisTurn = false;
    changedDraft = false;
    if (progressed || book.blocks().isEmpty() || focused) reviewTurns = 0;
    else if (repeatedTask) reviewTurns = DRAFT_AFTER_REVIEWS;
    else reviewTurns++;
    repeatedTask = false;
    progressed = false;
    boolean moved = advanced;
    advanced = false;
    int reads = repeated;
    repeated = 0;
    resumed = false;
    stagnant = moved ? 0 : stagnant + 1;
    if (moved) rebuilding = false;
    feedback = reads > 0 ? "本轮重复读取 " + reads + " 项。优先复用已取回的资料。" : "";
    if (stagnant == 0) return false;
    feedback += "本轮没有新增有效材料或修改。证据充分请写下一节，缺少材料请明确待核实的问题并针对性补查；参数错误只修正失败项。";
    // A last-resort stop after diagnosis and a fresh working context, never triggered by
    // compression.
    if (stagnant >= 8) {
      String pending = book.openTask().map(t -> "待处理主题为“" + t.title() + "”。").orElse("");
      String draft = store == null ? "" : "已保存 " + book.blocks().size() + " 章草稿。";
      throw new AgentLoopService.BudgetExceededException(
          "连续 " + stagnant + " 轮没有新进展，已停止本次分析。" + draft + pending);
    }
    if (!rebuilding && (stagnant >= 2 || reads > 1)) {
      rebuilding = true;
      return true;
    }
    return false;
  }

  String hint(AgentNotebook book, VideoContext context, int limit) {
    var pending = book.openTask();
    if (readyToPublishRevision(book)) return "指定章节已完整修订两次，没有待办。只需单独调用finish交付，保留文稿原标题。";
    var out = new StringBuilder(feedback);
    pending.ifPresent(t -> out.append("\n当前主题 ").append(t.id()).append(" ").append(t.title()));
    if (rebuilding) out.append("\n已重整工作区。检查未完成主题，避免重复整批读取。可以先写有依据的一节，或说明具体证据缺口。");
    out.append('\n').append(book.reading().index(context.segments().size(), limit / 2));
    var sources = book.reading().sources();
    if (!book.blocks().isEmpty()
        && !sources.isEmpty()
        && sources.size() == context.segments().size()
        && sources.values().stream().allMatch(AgentReading.Pages::complete)) {
      out.append("\n全部原文已读，已有正文。优先核对目标与章节，勿循环检索。");
      if (!focusOnDraft() && pending.isPresent())
        out.append("已覆盖的待办标记 DONE，缺证据标记 UNRESOLVED 并说明原因。");
    }
    if (focusOnDraft()) {
      out.append("\n本轮优先处理正文。连续读取不会生成笔记，直接用 writeSection 写一个未覆盖主题，禁止换ID重写已有章节。");
      pending.ifPresentOrElse(
          task ->
              out.append("待办 ").append(task.id()).append(" 已写完请标记 DONE，无法核实请用 UNRESOLVED 说明原因。"),
          () -> out.append("当前无待办，目标已覆盖请单独调用 finish，有遗漏直接补写或修订。"));
      out.append("仍需调查用 saveFinding 记下具体缺口，下轮可继续取证。");
    } else if (pending.isEmpty() && !book.tasks().isEmpty() && !book.blocks().isEmpty()) {
      out.append("\n已登记的任务均已关闭，若目标已覆盖请单独调用 finish。");
    }
    if (!resumed && !rebuilding && !focusOnDraft()) return out.toString();

    // Provide exact, short quote anchors on recovery so the model can start drafting immediately.
    var cited = new java.util.TreeSet<Long>();
    book.blocks().forEach(block -> block.evidence().forEach(e -> cited.add(e.timestampMs())));
    for (int i = 0; i < context.segments().size() && out.length() < limit; i++) {
      String id = "E" + (i + 1);
      var seg = context.segments().get(i);
      if (!book.reading().sources().containsKey(id)
          || !cited.subSet(seg.startMs(), seg.endMs()).isEmpty()) continue;
      String source = seg.transcript().isBlank() ? "OCR" : "ASR";
      String raw = source.equals("ASR") ? seg.transcript() : String.join("\n", seg.ocrTexts());
      if (!raw.isBlank())
        out.append("\n未引用原文摘录 ")
            .append(id)
            .append(" ")
            .append(source)
            .append(" ")
            .append(ToolArguments.clip(raw, 96));
    }
    return out.toString();
  }
}
