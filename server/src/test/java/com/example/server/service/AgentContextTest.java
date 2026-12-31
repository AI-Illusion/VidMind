package com.example.server.service;

import static com.example.server.service.AgentTelemetry.estimateTokens;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.VideoContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentContextTest {
  @Test
  void reviewLoopPromptsOneDraftDecisionAndStillAllowsMoreResearch() {
    var session = new AgentSession();
    var book =
        AgentNotebook.revision(List.of(new AgentNotebook.Block("a", "A", "B", List.of())), null);
    for (int i = 0; i < 3; i++) {
      session.observeSuccess(book, book, "reviewSection", "意见" + i, false);
      session.finishTurn(book);
    }
    assertTrue(session.focusOnDraft());
    session.finishTurn(book);
    assertFalse(session.focusOnDraft());
    for (int i = 0; i < 4; i++) {
      session.observeSuccess(book, book, "searchEvidence", "E" + (i + 1) + " 0ms 新材料", true);
      session.finishTurn(book);
      assertFalse(session.focusOnDraft());
    }
  }

  @Test
  void coalescesOnlyAdjacentLinksAndValidatesEveryAnchor() {
    var evidence =
        List.of(
            new com.example.server.dto.AnalysisResult.Evidence(30000, "ASR", "甲", "甲", "E1-S1"),
            new com.example.server.dto.AnalysisResult.Evidence(30500, "ASR", "乙", "乙", "E1-S2"),
            new com.example.server.dto.AnalysisResult.Evidence(3605000, "ASR", "丙", "丙", "E2-S1"));
    var block = new AgentNotebook.Block("a", "标题", "甲[E1-S1][E1-S2][E2-S1]乙[E1-S2]", evidence);
    assertEquals("甲[00:30][01:00:05]乙[00:30]", SectionEditor.linkTimes(block));
    assertEquals(3, block.evidence().size());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SectionEditor.linkTimes(
                new AgentNotebook.Block("a", "标题", "[E1-S1][E1-S3]", evidence)));
  }

  private final AgentModel model = mock(AgentModel.class);
  private final ObjectMapper json = new ObjectMapper();

  private AgentNotebook append(AgentNotebook book, String tool, String body) {
    return book.observe("#" + (book.steps() + 1) + " " + tool + " " + body, "", "", 0, 0);
  }

  @Test
  void sameHistoryCrossesSoftThresholdOnlyWhenPinnedTokensCount() {
    var book = append(AgentNotebook.empty(), "readEvidence", "原".repeat(3000));
    var input = append(book, "inspectFrame", "新".repeat(3000));
    var size = estimateTokens(AgentWorkingMemory.render(input, 8000));
    assertSame(input, new AgentCompaction(10000, 7000 - size).prepare(input, model));
    var trimmed = new AgentCompaction(10000, 7001 - size).prepare(input, model);
    assertEquals(List.of(input.recent().getLast()), trimmed.recent());
    assertTrue(AgentWorkingMemory.render(trimmed, 8000).contains("readHistory"));
    verifyNoInteractions(model);
  }

  @Test
  void cheapEvictionCanAvoidSummaryEvenAboveEightyFivePercent() {
    var book = append(AgentNotebook.empty(), "inspectFrame", "语义".repeat(1200));
    book = append(book, "readEvidence", "资料".repeat(2400));
    book = append(book, "reviewSection", "复核".repeat(1100));
    var reduced = new AgentCompaction(10000, 0).prepare(book, model);
    assertEquals(List.of(book.recent().getFirst(), book.recent().getLast()), reduced.recent());
    verifyNoInteractions(model);
  }

  @Test
  void semanticSummaryStartsAboveEightyFivePercentAndPreservesStructuredState() throws Exception {
    var first =
        AgentNotebook.empty()
            .remember("末尾更正")
            .update(new AgentNotebook.Task("a", "原理", AgentNotebook.Status.OPEN, ""))
            .edit(new AgentNotebook.Block("intro", "引言", "全文章节", List.of()), false)
            .withReading(AgentReading.empty().record("E1", 1, 80, 0, 80).focus("a"));
    var book = append(first, "inspectFrame", "旧".repeat(3700));
    book = append(book, "reviewSection", "新".repeat(3500)).withDirections("保留单位");
    var size = estimateTokens(AgentWorkingMemory.render(book, 8000));
    assertSame(book, new AgentCompaction(10000, 8500 - size).prepare(book, model));
    verifyNoInteractions(model);
    when(model.compact(book.recent().getFirst())).thenReturn("原始数值见 #1");
    var policy = new AgentCompaction(10000, 8501 - size);
    var reduced = policy.prepare(book, model);
    assertTrue(reduced.summary().contains("原始数值见 #1"));
    assertEquals(List.of(book.recent().getLast()), reduced.recent());
    assertEquals(book.tasks(), reduced.tasks());
    assertEquals(book.blocks(), reduced.blocks());
    assertEquals(book.findings(), reduced.findings());
    assertEquals(book.reading(), reduced.reading());
    assertEquals(book.directions(), reduced.directions());
    assertEquals(book.session(), reduced.session());
    assertEquals(reduced, json.readValue(json.writeValueAsBytes(reduced), AgentNotebook.class));
    assertSame(reduced, policy.prepare(reduced, model));
    verify(model, times(1)).compact(anyString());
  }

  @Test
  void localHistoryIsIsolatedAndRawContentSurvivesTrimming() {
    var session = new AgentSession();
    var first =
        session.recordStep(
            new AgentToolBatch.Step(
                session.restore(), "readEvidence", "完整资料".repeat(3000), "摘要".repeat(3100), true),
            "",
            0,
            0);
    var second =
        session.recordStep(
            new AgentToolBatch.Step(first, "readSection", "新稿", "新".repeat(1100), true), "", 0, 0);
    var current = new AgentCompaction(10000, 0).prepare(second, model);
    assertEquals(1, current.recent().size());
    assertEquals("完整资料".repeat(3000), session.read(current, 1));
    assertEquals("[1]", session.search(current, "完整资料"));
    assertEquals("未找到", session.read(first, 2));
    assertEquals("未找到", new AgentSession().read(current, 1));
  }

  @Test
  void oneDecisionIsRecordedOncePerBatchAndDirectionsSurviveResume() {
    var store = mock(AgentCheckpointService.class);
    var saved = AgentNotebook.empty().withDirections("先看第一章");
    when(store.notebook(1L, "讲义")).thenReturn(saved);
    var session = new AgentSession(1L, "讲义", store);
    var book = session.restore();
    assertTrue(session.steer("补充例题"));
    assertFalse(session.steer("补充例题"));
    assertEquals("先看第一章\n补充例题", session.notes());
    var decision =
        new AgentModel.Action(
            "batch",
            json.createObjectNode(),
            List.of(
                new AgentModel.Action("readEvidence", json.createObjectNode().put("id", "E1")),
                new AgentModel.Action("readEvidence", json.createObjectNode().put("id", "E2"))));
    session.startTurn(decision);
    var one =
        session.recordStep(
            new AgentToolBatch.Step(book, "readEvidence", "原文一", "一", true), "run", 110, 0);
    var two =
        session.recordStep(
            new AgentToolBatch.Step(one, "readEvidence", "原文二", "二", true), "run", 120, 0);
    verify(store)
        .historyStep(
            1L,
            "讲义",
            one,
            "readEvidence",
            "原文一",
            new AgentSession.Turn("讲义", session.notes(), decision));
    verify(store).historyStep(1L, "讲义", two, "readEvidence", "原文二", null);
    when(store.notebook(1L, "讲义")).thenReturn(two);
    var resumed = new AgentSession(1L, "讲义", store);
    assertEquals(two, resumed.restore());
    assertEquals(session.notes(), resumed.notes());
    assertEquals("未找到", resumed.read(two, 3));
    verify(store, never()).readStep(anyLong(), anyString(), anyInt());
  }

  @Test
  void oversizedPinnedContextStopsBeforeAnyModelCall() {
    var policy = new AgentCompaction(10000, 8200);
    assertThrows(
        AgentLoopService.BudgetExceededException.class,
        () -> policy.prepare(AgentNotebook.empty(), model));
    verifyNoInteractions(model);
  }

  @Test
  void promptReservesOutputAndRetainsGoalWithoutLoadingEntireDraft() {
    var ctx =
        new VideoContext(
            "private://video",
            "比较版本",
            List.of(new VideoContext.VideoSegment(0, 1000, "版本", null, null)));
    var session = new AgentSession();
    session.steer("重点看修订");
    var book =
        AgentNotebook.empty()
            .edit(new AgentNotebook.Block("intro", "标题", "完整章节".repeat(10000), List.of()), false);
    book = append(book, "readEvidence", "资料".repeat(10000));
    when(model.systemTokens()).thenReturn(500L);
    var prompt = new AgentPrompt(ctx, "目录", null, 12000).prepare(book, session, List.of(), model);
    assertTrue(prompt.observation().contains("比较版本"));
    assertTrue(prompt.observation().contains("重点看修订"));
    assertTrue(prompt.observation().contains("标题"));
    assertFalse(prompt.observation().contains("完整章节"));
    assertTrue(prompt.observation().contains("readHistory"));
    assertTrue(500 + estimateTokens(prompt.instruction() + prompt.observation() + "[]") <= 10200);
    verify(model, never()).compact(anyString());
  }
}
