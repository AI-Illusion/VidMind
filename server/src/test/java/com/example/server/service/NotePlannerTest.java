package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.service.AgentModel.Action;
import com.example.server.service.AgentNotebook.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class NotePlannerTest {
  static final String GOAL = "根据全片实际内容和知识密度生成完整图文笔记。按主题组织，保留关键细节、配图和证据，明确区分原片和扩展。";
  private final ObjectMapper json = new ObjectMapper();
  private final AgentModel model = mock(AgentModel.class);
  private final AgentCheckpointService store = mock(AgentCheckpointService.class);
  private final LongVideoContextService retrieval = mock(LongVideoContextService.class);
  private final AgentTelemetry telemetry = spy(new AgentTelemetry(null, json));
  private final AgentLoopService loop =
      new AgentLoopService(
          model,
          retrieval,
          store,
          telemetry,
          null,
          mock(TaskEventService.class),
          65536,
          120000,
          200000,
          0);
  private final VideoContext ctx =
      new VideoContext(
          "course",
          GOAL,
          List.of(
              new VideoContext.VideoSegment(0, 60000, "深搜用栈。", List.of("DFS 先去最深节点"), List.of()),
              new VideoContext.VideoSegment(60000, 120000, "广搜用队列。", List.of(), List.of()),
              new VideoContext.VideoSegment(
                  120000, 180000, "A* 同时考虑代价和估计。", List.of(), List.of())));

  private Action plan(String... entries) {
    var a = json.createObjectNode();
    var list = a.putArray("chapters");
    for (String entry : entries) {
      String[] parts = entry.split(" ");
      var ids =
          list.addObject().put("heading", parts[0]).put("focus", "分析案例与取舍").putArray("sources");
      for (int i = 1; i < parts.length; i++) ids.add(parts[i]);
    }
    return new Action("planNotes", a);
  }

  private Action ok() {
    return plan("迷宫 D1 D2", "启发式 D3");
  }

  private Action write(int i, String name, String text) {
    return new Action(
        "writeSection",
        json.createObjectNode().put("id", "ch" + i).put("heading", name).put("body", text));
  }

  private Action first() {
    return write(1, "迷宫", "### 深搜\n用栈[E1-S1][E1-F1]。\n### 广搜\n用队列[E2-S1]。");
  }

  private Action last() {
    return write(2, "启发式", "考虑代价和估计[E3-S1]。");
  }

  private Action finish() {
    return new Action("finish", json.createObjectNode().put("title", "搜索算法"));
  }

  private AgentNotebook planned() {
    return NotePlanner.validate(
        AgentNotebook.empty(), ok(), NotePlanner.rows(ctx, List.of(), 3000), true);
  }

  @Test
  void repairsMissingSourcesBeforeAnyWritingAndSkipsEndOfRunRegrouping() {
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(plan("迷宫 D1 D2"), ok(), first(), last(), finish());
    var state = loop.run(56L, ctx);
    var prompts = ArgumentCaptor.forClass(String.class);
    verify(model, times(5)).decide(anyString(), prompts.capture(), anyList());
    assertTrue(prompts.getAllValues().get(1).contains("漏掉目录 [D3]"));
    assertTrue(prompts.getAllValues().get(2).contains("E1-F1"));
    assertTrue(prompts.getAllValues().get(3).contains("当前必须写 ch2"));
    assertTrue(prompts.getAllValues().get(4).contains("审阅阶段"));
    verify(telemetry).incrementCurrent("notePlanError.coverage", 1);
    verify(telemetry).incrementCurrent("notePlanRepaired", 1);
    verify(model, never()).outline(anyString(), anyList());
    var guide = state.result().guide();
    assertTrue(guide.contains("## 一、迷宫"));
    assertTrue(guide.contains("### 1.2 广搜"));
    assertTrue(guide.contains("## 二、启发式"));
    assertTrue(guide.contains("[[frame:"));
    assertEquals(4, state.result().evidence().size());
    var books = ArgumentCaptor.forClass(AgentNotebook.class);
    verify(store, times(3))
        .historyStep(
            eq(56L),
            eq(GOAL),
            books.capture(),
            anyString(),
            anyString(),
            nullable(AgentSession.Turn.class));
    var steps = books.getAllValues();
    assertEquals(2, steps.getFirst().tasks().size());
    assertEquals(0, steps.getFirst().blocks().size());
    assertEquals(Status.DONE, steps.get(1).tasks().get("ch1").status());
    assertEquals("ch2", steps.get(1).openTask().orElseThrow().id());
    assertTrue(steps.getLast().openTask().isEmpty());
  }

  @Test
  void malformedThenDuplicateFallsBackToCompleteOrderedRanges() {
    var bad = new Action("invalid", json.createObjectNode());
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            bad,
            plan("章 D1", "章 D2 D3"),
            write(1, "深搜", "栈[E1-S1]。"),
            write(2, "其他搜索", "队列[E2-S1]。估计值[E3-S1]。"),
            finish());
    var state = loop.run(1L, ctx);
    verify(model, times(5)).decide(anyString(), anyString(), anyList());
    verify(telemetry).incrementCurrent("notePlanError.format", 1);
    verify(telemetry).incrementCurrent("notePlanError.duplicate", 1);
    verify(telemetry).incrementCurrent("notePlanFallbacks", 1);
    assertEquals(2, state.result().sections().size());
    assertFalse(state.result().guide().contains("学习主题"));
  }

  @Test
  void earlyFinishWrongAnchorAndWrongChapterCannotBypassPendingWork() {
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            ok(), finish(), last(), first(), write(2, "启发式", "队列[E2-S1]。"), last(), finish());
    var state = loop.run(1L, ctx);
    assertEquals(4, state.result().evidence().size());
    verify(store, times(1)).publish(eq(1L), same(state), any());
    var queries = ArgumentCaptor.forClass(String.class);
    verify(model, times(7)).decide(anyString(), queries.capture(), anyList());
    assertTrue(queries.getAllValues().get(5).contains("本章范围"));
    assertTrue(queries.getAllValues().get(5).contains("E3-S1"));
    assertFalse(queries.getAllValues().get(5).contains("当前必须写 ch1"));
  }

  @Test
  void checkpointRoundTripAndCompactionPreserveProgressAndDoNotReplan() throws Exception {
    var draft =
        new SectionEditor(new EvidenceIndex(ctx))
            .write(planned(), first().arguments())
            .book()
            .observe("#1 writeSection 已保存", "", "", 0, 0)
            .compact("已经写完迷宫", List.of());
    var saved = json.readValue(json.writeValueAsBytes(draft), AgentNotebook.class);
    when(store.notebook(1L, GOAL)).thenReturn(saved);
    when(model.decide(anyString(), anyString(), anyList())).thenReturn(last(), finish());
    var state = loop.run(1L, ctx);
    verify(model, times(2)).decide(anyString(), anyString(), anyList());
    assertTrue(state.result().guide().contains("用队列"));
    assertEquals("ch2", state.result().sections().getLast().key());
    assertEquals(saved, draft);
    var legacy =
        json.readValue(
            "{\"id\":\"a\",\"title\":\"任务\",\"status\":\"OPEN\",\"reason\":\"\"}", Task.class);
    assertFalse(AgentNotebook.empty().update(legacy).planned());
  }

  @Test
  void repeatedReadsEndAtChapterLimitAndCannotPublishAnIncompleteBook() {
    var read = new Action("readEvidence", json.createObjectNode().put("id", "E3"));
    when(model.decide(anyString(), anyString(), anyList())).thenReturn(ok(), first(), read);
    var failure =
        assertThrows(AgentLoopService.BudgetExceededException.class, () -> loop.run(1L, ctx));
    assertTrue(failure.getMessage().contains("启发式"));
    verify(store, never()).publish(anyLong(), any(), any());
    verify(model, times(7)).decide(anyString(), anyString(), anyList());
  }

  @Test
  void reviewCanAddAMissedChapterAndThenPublishWithoutRewriting() {
    var add =
        new Action(
            "addChapter",
            json.createObjectNode()
                .put("heading", "取舍")
                .put("focus", "对比")
                .put("from", 1)
                .put("to", 2));
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(ok(), first(), last(), add, write(3, "取舍", "两种结构不同[E1-S1][E2-S1]。"), finish());
    var state = loop.run(1L, ctx);
    assertEquals(3, state.result().sections().size());
    assertTrue(state.result().guide().contains("## 三、取舍"));
    verify(model, times(6)).decide(anyString(), anyString(), anyList());
  }

  @Test
  void oneDecisionCanOnlyCommitOneChapter() {
    var batch = new Action("batch", json.createObjectNode(), List.of(first(), last()));
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(ok(), batch, last(), finish());
    var state = loop.run(1L, ctx);
    assertEquals(4, state.round());
    verify(store, times(2))
        .historyStep(eq(1L), eq(GOAL), any(), eq("writeSection"), anyString(), any());
  }

  @Test
  void reviewIsBoundedAndLocalFinishOnlyRunsAfterAllEvidenceIsPresent() {
    var repeat = new Action("readSection", json.createObjectNode().put("id", "ch1"));
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(ok(), first(), last(), repeat);
    var state = loop.run(1L, ctx);
    assertEquals(2, state.result().sections().size());
    verify(model, times(7)).decide(anyString(), anyString(), anyList());
  }

  @Test
  void sourceGroupsCoverWholeTimelineEvenForOversizedInput() {
    var segments = new ArrayList<VideoContext.VideoSegment>();
    for (int i = 0; i < 125; i++)
      segments.add(
          new VideoContext.VideoSegment(i * 100, (i + 1) * 100, "段落" + i, List.of(), List.of()));
    var rows = NotePlanner.rows(new VideoContext("course", GOAL, segments), List.of(), 2400);
    assertEquals(20, rows.size());
    assertTrue(rows.getLast().summary().contains("段落124"));
    int first = 1;
    for (var row : rows) {
      assertEquals(first, row.range().first());
      first = row.range().last() + 1;
    }
    assertEquals(126, first);
    var chunks =
        NotePlanner.rows(
            ctx,
            List.of(
                new DirectoryEntry(0, 125000, "迷宫", null, 0),
                new DirectoryEntry(120000, 180000, "A*", null, 0)),
            1200);
    assertEquals(new SourceRange(1, 2), chunks.getFirst().range());
    assertEquals(new SourceRange(3, 3), chunks.getLast().range());
  }

  @Test
  void customScopeAndScopedRevisionsRemainNarrow() {
    var selected = ctx.withGoal("只整理 A* 的课堂笔记");
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(plan("启发式 D3"), write(1, "启发式", "考虑估计值[E3-S1]。"), finish());
    assertEquals(1, loop.run(1L, selected).result().sections().size());
    verify(telemetry, never()).incrementCurrent("notePlanFallbacks", 1);
    var book = AgentNotebook.revision(List.of(new Block("abc", "原文", "原段落", List.of())), "abc");
    when(store.notebook(1L, GOAL)).thenReturn(book);
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            new Action(
                "reviseSection",
                json.createObjectNode().put("id", "abc").put("heading", "新标题").put("body", "新内容")),
            finish());
    assertEquals("abc", loop.run(1L, ctx).result().sections().getFirst().key());
    verify(model, times(5)).decide(anyString(), anyString(), anyList());
  }

  @Test
  void invalidSourcesRejectedAndCancellationNeverFallsBack() {
    var rows = NotePlanner.rows(ctx, List.of(), 3000);
    assertThrows(
        NotePlanner.Invalid.class,
        () -> NotePlanner.validate(AgentNotebook.empty(), plan("标题 D99"), rows, true));
    when(model.decide(anyString(), anyString(), anyList())).thenThrow(new CancellationException());
    assertThrows(CancellationException.class, () -> loop.run(1L, ctx));
    verify(store, never()).publish(anyLong(), any(), any());
    verify(telemetry, never()).incrementCurrent("notePlanFallbacks", 1);
  }

  @Test
  void redundantCsvMustMatchValidatedInlineAnchors() {
    var editor = new SectionEditor(new EvidenceIndex(ctx));
    var args = (com.fasterxml.jackson.databind.node.ObjectNode) first().arguments();
    args.put("citations", "E1-S1, E1-F1,E2-S1");
    var saved = editor.write(planned(), args).book();
    assertEquals(3, saved.blocks().getFirst().evidence().size());
    args.put("citations", "E1-S1,E3-S1");
    assertThrows(IllegalArgumentException.class, () -> editor.write(planned(), args));
    args.put("citations", "E1-S99").put("body", "假的[E1-S99]");
    assertThrows(IllegalArgumentException.class, () -> editor.write(planned(), args));
    var tools = new AgentTools(1L, ctx, model, retrieval, null, List.of(), new AgentSession());
    var write =
        tools.visible(planned()).stream()
            .filter(v -> v.name().equals("writeSection"))
            .findFirst()
            .orElseThrow();
    assertFalse(write.parameters().properties().containsKey("citations"));
  }

  @Test
  void silentRangesCannotProduceUnwritableChapters() {
    var ctx =
        new VideoContext(
            "silent",
            GOAL,
            List.of(
                new VideoContext.VideoSegment(0, 10, "", List.of(), List.of()),
                new VideoContext.VideoSegment(10, 20, "", List.of("有效板书"), List.of()),
                new VideoContext.VideoSegment(20, 30, "", List.of(), List.of())));
    var rows = NotePlanner.rows(ctx, List.of(), 2000);
    assertEquals(1, rows.size());
    assertEquals(new SourceRange(1, 3), rows.getFirst().range());
    assertTrue(rows.getFirst().summary().contains("有效板书"));
  }

  @Test
  void outlineTimeoutFallsBackButStopSignalsAndBudgetsPropagate() {
    when(model.decide(anyString(), anyString(), anyList()))
        .thenThrow(
            new AgentExecutionBudget.DeadlineExceededException("子任务超时"),
            new AgentLoopService.BudgetExceededException("已达上限"));
    var planned =
        NotePlanner.create(
            AgentNotebook.empty(), ctx, List.of(), null, "", model, telemetry, 65536, () -> {});
    assertEquals(2, planned.tasks().size());
    verify(telemetry).incrementCurrent("notePlanError.timeout", 1);
    assertThrows(
        AgentLoopService.BudgetExceededException.class,
        () ->
            NotePlanner.create(
                AgentNotebook.empty(),
                ctx,
                List.of(),
                null,
                "",
                model,
                telemetry,
                65536,
                () -> {}));
  }
}
