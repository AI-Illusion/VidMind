package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.service.AgentModel.Topic;
import com.example.server.service.AgentNotebook.Block;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class NoteOutlineTest {
  final ObjectMapper json = new ObjectMapper();
  final AgentTelemetry telemetry = new AgentTelemetry(null, json);
  final AgentModel model = mock(AgentModel.class);
  final Block meaning = section("meaning", "一、定义", "过去的动作");
  final Block form = section("form", "二、构成", "was/were doing");
  final Block second = section("u2", "三、用法（2）：时间状语从句", "例句[03:04]\n\n[[frame:184800ms|例句]]");
  final Block first = section("u1", "四、用法（1）：过去某一时刻", "跳舞[03:58]");
  final List<Block> draft = List.of(meaning, form, second, first);

  Block section(String id, String title, String text) {
    return new Block(id, title, text, List.of());
  }

  Topic topic(String id, String... parents) {
    return new Topic(List.of(id), List.of(parents));
  }

  @Test
  void changingIdOrDisplayNumberCannotCreateAnotherCopyOfAnExistingChapter() {
    var b = AgentNotebook.empty().edit(section("a", "一、A* 搜索", "原文"), false);
    var failure =
        assertThrows(
            IllegalArgumentException.class, () -> b.edit(section("a-v2", "2. A*搜索", "改写"), false));
    assertTrue(failure.getMessage().contains("原ID"));
    assertEquals("修订", b.edit(section("a", "A* 搜索", "修订"), true).section("a").body());
    assertEquals(
        List.of("A* 搜索"),
        NoteOutline.apply(List.of(form), new Topic[] {topic("form", "A* 搜索")})
            .getFirst()
            .parents());
    assertEquals(2, AgentNotebook.empty().edit(first, false).edit(second, false).blocks().size());
  }

  @Test
  void fourReadingTurnsWithoutAnyDraftForceAWriteOrAnExplicitGap() {
    var session = new AgentSession();
    var context = new VideoContext("demo", "根据全片实际内容和知识密度生成完整图文笔记。", List.of());
    var tools = new AgentTools(56L, context, model, null, null, List.of(), session);
    var b =
        AgentNotebook.empty()
            .update(new AgentNotebook.Task("a", "搜索", AgentNotebook.Status.OPEN, ""));
    var done = json.createObjectNode().put("id", "a").put("title", "搜索").put("status", "DONE");
    assertFalse(tools.invoke(b, "updateTasks", done).success());
    for (int i = 1; i <= 4; i++) {
      var after = b.withReading(b.reading().record("E" + i, i, 10, 0, 10));
      session.observeSuccess(b, after, "readEvidence", "原文" + i, true);
      session.finishTurn(after);
      b = after;
    }
    assertTrue(session.focusOnDraft());
    var visible = tools.visible(b).stream().map(t -> t.name()).toList();
    assertTrue(visible.containsAll(List.of("writeSection", "saveFinding")));
    assertFalse(visible.contains("updateTasks") || visible.contains("readHistory"));
    var written = b.edit(meaning, false);
    session.observeSuccess(b, written, "writeSection", "已写入", false);
    session.finishTurn(written);
    assertFalse(session.focusOnDraft());
    assertTrue(tools.invoke(written, "updateTasks", done).success());
  }

  @Test
  void repeatedFullSectionRevisionsEndWithPublicationUnlessUserSteers() {
    var session = new AgentSession();
    var context = new VideoContext("demo", "笔记", List.of());
    var tools = new AgentTools(56L, context, model, null, null, List.of(), session);
    var b = AgentNotebook.revision(List.of(meaning, form), "form");
    for (int i = 1; i <= 2; i++) {
      var next = b.edit(section("form", "构成", "修订" + i), true);
      session.observeSuccess(b, next, "reviseSection", "已修订", false);
      session.finishTurn(next);
      b = next;
    }
    assertEquals(List.of("finish"), tools.visible(b).stream().map(t -> t.name()).toList());
    session.steer("请补充另一个例子");
    assertFalse(session.readyToPublishRevision(b));
    assertTrue(tools.visible(b).size() > 1);
    var topics = new Topic[] {topic("form", "语法", "构成")};
    assertEquals(List.of("语法"), NoteOutline.apply(List.of(form), topics).getFirst().parents());
  }

  @Test
  void legacyGuideChangesOnlyWhenMachineGenerated() {
    var sections =
        draft.stream()
            .map(b -> new AnalysisResult.Section(b.id(), b.heading(), List.of(b.body())))
            .toList();
    var guide =
        draft.stream()
            .map(b -> "## " + b.heading() + "\n\n" + b.body())
            .collect(java.util.stream.Collectors.joining("\n\n"));
    var evidence = List.of(new AnalysisResult.Evidence(184800, "OCR", "例句", "语法"));
    var old =
        new AgentState(
            "英语",
            null,
            new AnalysisResult("语法", List.of(), evidence, List.of(), sections, guide),
            "待核实",
            4);
    var updated = NoteOutline.forDisplay(old);
    String md = updated.result().toMarkdown();
    assertTrue(md.startsWith("# 语法\n\n## 一、定义"), md);
    assertTrue(md.contains("## 三、用法\n\n### 3.1 过去某一时刻"), md);
    assertTrue(md.indexOf("跳舞[03:58]") < md.indexOf("### 3.2 时间状语从句"));
    assertEquals(md.indexOf("例句[03:04]"), md.lastIndexOf("例句[03:04]"));
    assertTrue(md.contains("[[frame:184800ms|例句]]"));
    assertEquals(old.uncertainty(), updated.uncertainty());
    assertEquals(evidence, updated.result().evidence());
    assertSame(updated, NoteOutline.forDisplay(updated));
    var edited =
        new AgentState(
            "英语",
            null,
            new AnalysisResult("语法", List.of(), evidence, List.of(), sections, guide + " 手工补充"),
            "",
            1);
    assertSame(edited, NoteOutline.forDisplay(edited));
  }

  @Test
  void publishOrdersSourceLabelsDespiteInterleavingAndEarlierExamples() throws Exception {
    when(model.outline(anyString(), anyList()))
        .thenReturn(
            new Topic[] {
              topic("meaning", "基础"), topic("u2", "用法"), topic("form", "基础"), topic("u1", "用法")
            });
    var book = AgentNotebook.empty().arranged(draft);
    var action = new AgentModel.Action("finish", json.createObjectNode().put("title", "过去进行时"));
    var ctx = new VideoContext("英语", "学习", List.of());
    var done =
        AgentPublication.prepare(
            book, action, ctx, rows -> NoteOutline.arrange(rows, "学习", model, telemetry));
    var md = done.state().result().toMarkdown();
    assertTrue(md.contains("## 一、基础\n\n### 1.1 定义"), md);
    assertTrue(md.contains("### 1.2 构成"), md);
    assertTrue(md.contains("## 二、用法\n\n### 2.1 过去某一时刻"), md);
    assertTrue(md.contains("### 2.2 时间状语从句"));
    assertEquals(
        List.of("meaning", "form", "u1", "u2"),
        done.notebook().blocks().stream().map(Block::id).toList());
    var stored = json.readValue(json.writeValueAsBytes(done.notebook()), AgentNotebook.class);
    var scoped =
        AgentNotebook.revision(stored.blocks(), "form").edit(section("form", "构成", "新内容"), true);
    var revised =
        AgentPublication.prepare(
            scoped,
            action,
            ctx,
            rows -> {
              throw new AssertionError();
            });
    assertEquals(md.replace("was/were doing", "新内容"), revised.state().result().toMarkdown());
    verify(model, times(1)).outline(anyString(), anyList());
  }

  @Test
  void invalidPlansCannotDropOrInventBlocks() {
    for (Topic[] invalid :
        List.of(
            new Topic[] {topic("form")},
            new Topic[] {topic("meaning"), topic("meaning"), topic("form")},
            new Topic[] {topic("invented"), topic("form")},
            new Topic[] {topic("meaning", "A", "B", "C"), topic("form")},
            new Topic[] {topic("meaning", "标题\n## 注入"), topic("form")})) {
      when(model.outline(anyString(), anyList())).thenReturn(invalid);
      var input = List.of(meaning, form);
      assertEquals(input, NoteOutline.arrange(input, "目标", model, telemetry));
    }
    assertThrows(
        IllegalArgumentException.class,
        () ->
            NoteOutline.apply(
                List.of(first, second), new Topic[] {new Topic(List.of("u1", "u2"), List.of())}));
  }

  @Test
  void duplicateTopicsKeepDistinctParagraphsAndSources() {
    var ev1 = new AnalysisResult.Evidence(10, "ASR", "甲", "原理");
    var ev2 = new AnalysisResult.Evidence(20, "OCR", "乙", "例子");
    var a = new Block("a", "原理", "相同段落\n\n解释", List.of(ev1));
    var b = new Block("b", "补述原理", "相同段落\n\n独特例子", List.of(ev1, ev2));
    var merged =
        NoteOutline.apply(List.of(a, b), new Topic[] {new Topic(List.of("a", "b"), List.of("示例"))})
            .getFirst();
    assertEquals("相同段落\n\n解释\n\n独特例子", merged.body());
    assertEquals(List.of(ev1, ev2), merged.evidence());
  }

  @Test
  void thirdLevelAndCodeSurviveMarkdown() {
    var a =
        section("x", "1.3 算法", "## 算法\n\n~~~python\n# comment\n~~~\n\n## 不再增加一级\n正文")
            .under(List.of("搜索", "策略"));
    String md = NoteRenderer.render(List.of(a), "人工智能", List.of(), false).toMarkdown();
    assertTrue(md.contains("## 一、搜索\n\n### 1.1 策略\n\n#### 1.1.1 算法"), md);
    assertTrue(md.contains("~~~python\n# comment\n~~~"));
    assertTrue(md.contains("**不再增加一级**"));
    assertEquals(md.indexOf("正文"), md.lastIndexOf("正文"));
  }

  @Test
  void optionalCallMayFailButNeverSwallowsCancellation() {
    when(model.outline(anyString(), anyList()))
        .thenThrow(
            new AgentExecutionBudget.DeadlineExceededException("慢"), new CancellationException());
    try (var ignored = AgentExecutionBudget.open(5000)) {
      assertEquals(NoteOutline.local(draft), NoteOutline.arrange(draft, "目标", model, telemetry));
      verifyNoInteractions(model);
    }
    assertEquals(NoteOutline.local(draft), NoteOutline.arrange(draft, "目标", model, telemetry));
    assertThrows(
        CancellationException.class, () -> NoteOutline.arrange(draft, "目标", model, telemetry));
    verify(model, times(2)).outline(anyString(), anyList());
  }
}
