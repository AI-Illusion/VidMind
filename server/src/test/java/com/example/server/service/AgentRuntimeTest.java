package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.media.vision.FrameInspector;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentRuntimeTest {
  @Test
  void preciseIdentifiersSurviveStorageAndCannotSwapQuotesWithinSameMinute() throws Exception {
    var v =
        new VideoContext.VideoSegment(
            0,
            60000,
            "甲。乙。\n丙。",
            List.of("投影片"),
            List.of("0|blank", "42300|slide"),
            List.of(
                new TranscriptSegment(0, 30000, "甲。乙。"), new TranscriptSegment(30000, 60000, "丙。")),
            List.of(42300L),
            List.of());
    var restored = json.readValue(json.writeValueAsString(v), VideoContext.VideoSegment.class);
    var tools =
        new AgentTools(
            1L,
            new VideoContext("source", "学习", List.of(restored)),
            model,
            retrieval,
            frames,
            List.of(),
            new AgentSession());
    var read =
        tools.invoke(
            AgentNotebook.empty(), "readEvidence", json.createObjectNode().put("id", "E1"));
    assertTrue(read.message().contains("E1-S3 30000ms ASR 丙。"));
    assertTrue(read.message().contains("E1-F1 42300ms OCR 投影片"));
    var specific = action("readEvidence", "id", "E1-F1");
    var raw = tools.invoke(read.book(), specific.name(), specific.arguments()).message();
    assertEquals("E1-F1 42300ms OCR 投影片", raw);
    var coverage = tools.index.coverage(AgentReading.empty(), specific, 1, 500, raw);
    assertFalse(coverage.sources().get("E1").complete());
    assertEquals(1, coverage.sources().size());
    var args =
        json.createObjectNode()
            .put("id", "c")
            .put("heading", "小节")
            .put("body", "内容 [E1-S3] [E1-F1]")
            .put(
                "citations",
                "[{\"id\":\"E1-S3\",\"claim\":\"第三句\"},{\"id\":\"E1-F1\",\"claim\":\"屏幕内容\"}]");
    var automatic = args.deepCopy();
    automatic.remove("citations");
    var inline =
        tools.invoke(read.book(), "writeSection", automatic.put("body", "论点[E1-S3][E1-F1]"));
    assertTrue(inline.success(), inline.message());
    var block = inline.book().section("c");
    assertEquals("论点[00:30][00:42]", block.body());
    assertEquals("丙。", block.evidence().getFirst().content());
    assertEquals("论点", block.evidence().getLast().claim());
    assertEquals("OCR", block.evidence().getLast().source());
    assertFalse(
        tools.invoke(read.book(), "writeSection", automatic.put("body", "错误[E1-S99]")).success());
    var partial = args.deepCopy().put("body", "第一句[E1-S1]。内容[E1-S3][E1-F1]");
    var mixed = tools.invoke(read.book(), "writeSection", partial);
    assertTrue(mixed.success(), mixed.message());
    assertEquals(3, mixed.book().section("c").evidence().size());
    var written = tools.invoke(read.book(), "writeSection", args);
    assertTrue(written.success(), written.message());
    var book = json.readValue(json.writeValueAsString(written.book()), AgentNotebook.class);
    assertEquals("内容 [00:30] [00:42]", book.section("c").body());
    assertEquals("投影片", book.section("c").evidence().getLast().content());
    assertTrue(EvidenceIndex.summary(book, 300).contains("E1-F1 OCR 屏幕内容"));
    assertFalse(tools.invoke(book, "reviseSection", args.put("body", "[E1-S1]")).success());
    assertFalse(
        tools
            .invoke(
                book,
                "reviseSection",
                args.put("body", "[E1-S3]")
                    .put("citations", "[{\"id\":\"E1-S3\",\"claim\":\"错误\",\"quote\":\"乙。\"}]"))
            .success());
    when(model.review(contains("屏幕内容"))).thenReturn("有待核实");
    assertEquals(
        "有待核实", tools.invoke(book, "reviewConsistency", json.createObjectNode()).message());
    assertTrue(
        tools
            .invoke(book, "lookupClaims", json.createObjectNode().put("query", "屏幕"))
            .message()
            .contains("投影片"));
    var revised =
        tools.invoke(
            book,
            "reviseSection",
            args.put("body", "修订 [E1-S1]")
                .put("citations", "[{\"id\":\"E1-S1\",\"claim\":\"第一句\"}]"));
    assertTrue(revised.success());
    assertEquals(
        "未找到",
        tools
            .invoke(revised.book(), "lookupClaims", json.createObjectNode().put("query", "屏幕"))
            .message());
  }

  @Test
  void oldSegmentsNeverAssociateOcrTextWithAnUnverifiedFrame() {
    var unit =
        new EvidenceIndex(
                new VideoContext(
                    "s",
                    "g",
                    List.of(
                        new VideoContext.VideoSegment(
                            60000, 120000, "", List.of("文字"), List.of("61000|a", "79000|b")))))
            .require("E1-F1");
    assertEquals(60000, unit.at());
  }

  @Test
  void denseSingleSegmentOverviewIncludesCorrectionsAtEnd() {
    var ctx =
        new VideoContext(
            "test",
            "笔记",
            List.of(
                new VideoContext.VideoSegment(
                    0, 55000, "甲".repeat(8000) + "片尾更正", List.of("最后一页"), List.of())));
    var overview =
        AgentPrompt.overview(ctx, List.of(new DirectoryEntry(0, 55000, "开头", List.of(), 0)), 3000);
    assertTrue(overview.contains("片尾更正"));
    assertTrue(overview.contains("最后一页"));
    assertTrue(overview.contains("readEvidence"));
  }

  private final ObjectMapper json = new ObjectMapper();
  private final AgentModel model = mock(AgentModel.class);
  private final AgentCheckpointService store = mock(AgentCheckpointService.class);
  private final LongVideoContextService retrieval = mock(LongVideoContextService.class);
  private final TaskEventService events = mock(TaskEventService.class);
  private final FrameInspector frames = mock(FrameInspector.class);
  private final AgentLoopService loop =
      new AgentLoopService(
          model,
          retrieval,
          store,
          new AgentTelemetry(null, json),
          frames,
          events,
          65536,
          30000,
          50000,
          0);
  private final VideoContext context =
      new VideoContext(
          "private://source",
          "比较两个实现",
          List.of(
              new VideoContext.VideoSegment(0, 60000, "旧版用平台线程", null, null),
              new VideoContext.VideoSegment(360000, 420000, "新版本可使用虚拟线程", null, null)));

  private AgentModel.Action action(String name, String... args) {
    var node = json.createObjectNode();
    for (int i = 0; i < args.length; i += 2) node.put(args[i], args[i + 1]);
    return new AgentModel.Action(name, node);
  }

  private AgentModel.Action write(String tool, String content) {
    return action(
        tool,
        "id",
        "jvm",
        "heading",
        "线程",
        "body",
        content,
        "citations",
        "[{\"id\":\"E1\",\"claim\":\"旧版\",\"quote\":\"平台线程\",\"source\":\"ASR\"},{\"id\":\"E2\",\"claim\":\"新版\",\"quote\":\"新版本可使用虚拟线程\",\"source\":\"ASR\"}]");
  }

  @Test
  void appendixItemsStayOutOfChaptersSurviveStorageAndRenderOnce() throws Exception {
    var args = json.createObjectNode().put("title", "线程");
    args.putArray("supplements").add("相关概念").add("  相关概念  ").add("版本存疑").add(" ");
    args.putArray("uncertainty").add("版本存疑").add("未给出吞吐量");
    String body = "该结论仅针对演示版本。\n\n|版本|结果|\n|---|---|\n|A|可用|";
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(write("writeSection", body), new AgentModel.Action("finish", args));
    var state = loop.run(1L, context);
    var restored = json.readValue(json.writeValueAsBytes(state), AgentState.class);
    assertEquals(List.of("相关概念"), restored.result().supplements());
    assertEquals("版本存疑\n未给出吞吐量", restored.uncertainty());
    assertFalse(restored.result().guide().contains("相关概念"));
    String note = TaskStatus.completed(restored).result();
    int extra = note.indexOf("<details>\n<summary>补充拓展（1 项）</summary>");
    int review = note.indexOf("<details>\n<summary>待核实内容（2 项）</summary>");
    assertTrue(note.substring(0, extra).contains(body));
    assertTrue(extra < review && review < note.indexOf("视频时间线与原始证据"));
    assertEquals(note.indexOf("版本存疑"), note.lastIndexOf("版本存疑"));
    assertEquals(3, note.split("</details>", -1).length - 1);
  }

  @Test
  void noEmptyFoldsForSimpleAnswersAndOldCheckpoints() throws Exception {
    var book =
        AgentNotebook.empty().edit(new AgentNotebook.Block("a", "主题", "原文", List.of()), false);
    var args = json.createObjectNode().put("title", "报告");
    args.putArray("supplements").add("  ");
    args.putArray("uncertainty");
    var state =
        AgentPublication.prepare(book, new AgentModel.Action("finish", args), context).state();
    assertFalse(TaskStatus.completed(state).result().contains("<details>"));
    var legacy = json.valueToTree(state);
    ((com.fasterxml.jackson.databind.node.ObjectNode) legacy.get("result")).remove("supplements");
    assertEquals(state, json.treeToValue(legacy, AgentState.class));
    args.putArray("supplements").addObject().put("bad", "value");
    assertThrows(
        IllegalArgumentException.class,
        () -> AgentPublication.prepare(book, new AgentModel.Action("finish", args), context));
  }

  @Test
  void semanticReviewCanRequestMoreEvidenceAndReviseOnlyTheDraft() {
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            write("writeSection", "草稿"),
            action("reviewSection", "id", "jvm"),
            action("readTimeline", "at", "360010"),
            write("reviseSection", "完整对比"),
            action("finish", "title", "JVM", "uncertainty", "未给出吞吐量"));
    when(model.review(anyString())).thenReturn("请补查第二个实现");
    var state = loop.run(1L, context);
    assertEquals(5, state.round());
    assertEquals(2, state.result().evidence().size());
    assertTrue(state.result().guide().contains("完整对比"));
    assertFalse(state.result().guide().contains("草稿"));
    assertEquals("未给出吞吐量", state.uncertainty());
    verify(model).review(contains("新版本可使用虚拟线程"));
    verify(model, never()).decide(anyString(), contains("private://"), anyList());
    verify(store, times(4))
        .historyStep(eq(1L), anyString(), any(), anyString(), anyString(), any());
    verify(store).publish(eq(1L), eq(state), any());
  }

  @Test
  void resumeDoesNotRewriteFinishedSections() throws Exception {
    var saved =
        AgentNotebook.empty()
            .edit(new AgentNotebook.Block("intro", "引言", "原文", List.of()), false)
            .observe("saved", "", "", 0, 0);
    when(store.notebook(anyLong(), anyString()))
        .thenReturn(json.readValue(json.writeValueAsString(saved), AgentNotebook.class));
    when(model.decide(anyString(), contains("intro"), anyList()))
        .thenReturn(write("writeSection", "续写"), action("finish", "title", "两章"));
    var state = loop.run(1L, context);
    assertEquals(3, state.round());
    assertEquals("原文", state.result().sections().getFirst().items().getFirst());
    assertEquals(2, state.result().sections().size());
  }

  @Test
  void scopedRevisionCannotOverwriteOtherSectionsOrAppend() {
    var a = new AgentNotebook.Block("intro", "引言", "原文", List.of());
    var b = new AgentNotebook.Block("jvm", "正文", "旧版", List.of());
    var scoped = AgentNotebook.revision(List.of(a, b), "jvm");
    assertThrows(IllegalArgumentException.class, () -> scoped.edit(a, true));
    assertThrows(IllegalArgumentException.class, () -> scoped.edit(b, false));
    when(store.notebook(anyLong(), anyString())).thenReturn(scoped);
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(write("reviseSection", "新版"), action("finish", "title", "报告"));
    var state = loop.run(1L, context);
    assertEquals("原文", state.result().sections().getFirst().items().getFirst());
    assertEquals("新版", state.result().sections().getLast().items().getFirst());
  }

  @Test
  void repeatedRequestsStopWithoutPublishing() {
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(action("readTimeline", "at", "0"));
    assertThrows(AgentLoopService.BudgetExceededException.class, () -> loop.run(1L, context));
    verify(store, never()).publish(anyLong(), any(), any());
  }

  @Test
  void directAnswerDoesNotPersistFollowUpOrCallOtherModels() {
    when(model.streamDecision(anyString(), anyString(), anyList(), any()))
        .thenReturn(action("answer", "body", "可以使用虚拟线程"));
    assertTrue(loop.followUp(1L, context, ignored -> {}, ignored -> {}).contains("虚拟线程"));
    verifyNoInteractions(retrieval);
    verifyNoInteractions(store, frames, events);
    verify(model, never()).review(anyString());
  }

  @Test
  void untrustedToolsCannotChooseSourcesOrInventCitations() {
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            action("readFile", "path", "fake"),
            action(
                "writeSection",
                "id",
                "x",
                "citations",
                "[{\"id\":\"E55\"}]",
                "body",
                "伪造",
                "heading",
                "错"),
            action("answer", "body", "无法证实"));
    var state = loop.run(1L, context);
    assertFalse(state.result().guide().contains("伪造"));
    verifyNoInteractions(frames);
    verify(model).decide(anyString(), contains("证据编号不存在"), anyList());
  }

  @Test
  void independentVisualAndLexicalRanksCanOutvoteDenseNoise() {
    var right =
        new VideoChunk(
            0,
            1,
            "java",
            List.of(),
            List.of(new VideoContext.VideoSegment(0, 1, "java", List.of("JVM"), null)),
            List.of());
    var noise = new VideoChunk(1, 2, "football", List.of(), List.of(), List.of());
    var ranks =
        HybridRanking.rank(
            List.of(right, noise),
            x -> x,
            x -> x == noise ? 0.95 : 0,
            new VideoRetrievalIntent("java", List.of("java"), List.of("JVM")));
    assertTrue(ranks.get(right) > ranks.get(noise));
  }

  @Test
  void validProgressCanContinuePastSixtyActions() {
    var i = new java.util.concurrent.atomic.AtomicInteger();
    when(model.decide(anyString(), anyString(), anyList()))
        .thenAnswer(
            inv -> {
              int k = i.incrementAndGet();
              assertFalse(inv.<String>getArgument(1).contains("剩余行动"));
              if (k <= 73) return action("saveFinding", "note", "证据" + k);
              if (k == 74) return write("writeSection", "收尾");
              return action("finish", "title", "不丢失尾部");
            });
    assertEquals(75, loop.run(1L, context).round());
  }

  @Test
  void replayClosingTaskAfterRestoreWithoutReopeningOrLosingDraft() throws Exception {
    var original =
        AgentNotebook.empty()
            .edit(new AgentNotebook.Block("first", "前文", "已有内容", List.of()), false)
            .update(new AgentNotebook.Task("t5", "片尾", AgentNotebook.Status.OPEN, "核实片尾"))
            .observe("#1 updateTasks t5", "", "", 0, 0);
    var restored = json.readValue(json.writeValueAsString(original), AgentNotebook.class);
    when(store.notebook(eq(45L), anyString())).thenReturn(restored);
    var open =
        action("updateTasks", "id", "t5", "title", "片尾", "status", "OPEN", "reason", "准备写收尾");
    var done = action("updateTasks", "id", "t5", "title", "片尾", "status", "DONE", "reason", "已覆盖");
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            open,
            done,
            action("updateTasks", "id", "t5", "title", "片尾", "status", "DONE", "reason", "已核实"),
            open,
            write("writeSection", "补充说明"),
            action("finish", "title", "完整笔记"));
    var result = loop.run(45L, context);
    assertEquals("完整笔记", result.result().title());
    assertEquals(2, result.result().sections().size());
    verify(store)
        .historyStep(
            eq(45L),
            anyString(),
            argThat(
                b ->
                    b.steps() == 5
                        && b.openTask().isEmpty()
                        && b.tasks().get("t5").reason().equals("已覆盖")
                        && b.reading().focus().isEmpty()),
            eq("updateTasks"),
            contains("不能重开"),
            any());
    verify(model, atLeastOnce())
        .decide(
            anyString(),
            contains("当前无待办"),
            argThat(
                specs ->
                    specs.stream()
                            .noneMatch(
                                s ->
                                    s.name().equals("updateTasks")
                                        || s.name().equals("readEvidence"))
                        && specs.stream().anyMatch(s -> s.name().equals("finish"))));
  }

  @Test
  void repeatedOpenChangesNeitherFocusNorProgressEvenWithDifferentReasons() {
    var i = new java.util.concurrent.atomic.AtomicInteger();
    when(model.decide(anyString(), anyString(), anyList()))
        .thenAnswer(
            inv -> {
              int turn = i.incrementAndGet();
              if (turn == 1) return write("writeSection", "前文");
              if (turn == 2)
                return action("updateTasks", "id", "a", "title", "原理", "status", "OPEN");
              if (turn == 3)
                return action("updateTasks", "id", "b", "title", "演示", "status", "OPEN");
              if (turn > 11) fail("改写任务说明不应重置停滞计数");
              return action(
                  "updateTasks",
                  "id",
                  "a",
                  "title",
                  "重复" + turn,
                  "status",
                  "OPEN",
                  "reason",
                  "准备写" + turn);
            });
    var stop =
        assertThrows(AgentLoopService.BudgetExceededException.class, () -> loop.run(1L, context));
    assertTrue(stop.getMessage().contains("8 轮"));
    assertTrue(stop.getMessage().contains("已保存 1 章草稿"));
    assertTrue(stop.getMessage().contains("演示"));
    verify(model, atLeastOnce()).decide(anyString(), contains("待办 b 已写完"), anyList());
    assertEquals(11, i.get());
    verify(store, times(8))
        .historyStep(
            eq(1L),
            anyString(),
            argThat(
                b ->
                    b.steps() > 3
                        && b.reading().focus().equals("b")
                        && b.tasks().get("a").title().equals("原理")),
            eq("updateTasks"),
            contains("仍为 OPEN"),
            any());
    verify(store, never()).publish(anyLong(), any(), any());
  }

  @Test
  void taskClosureSurvivesCompactionAndGenuineNewTopicsAreAllowed() throws Exception {
    for (var status :
        List.of(
            AgentNotebook.Status.DONE,
            AgentNotebook.Status.EXCLUDED,
            AgentNotebook.Status.UNRESOLVED)) {
      var closed =
          AgentNotebook.empty()
              .update(new AgentNotebook.Task("a", "片尾", status, "原始结论"))
              .compact("摘要", List.of());
      var b = json.readValue(json.writeValueAsString(closed), AgentNotebook.class);
      for (var next : AgentNotebook.Status.values()) {
        if (next != AgentNotebook.Status.DONE || status == AgentNotebook.Status.DONE)
          assertSame(b, b.update(new AgentNotebook.Task("a", "新标题", next, "新说明")));
      }
      assertThrows(
          IllegalArgumentException.class,
          () -> b.update(new AgentNotebook.Task("b", "片尾", AgentNotebook.Status.OPEN, "")));
      assertTrue(
          b.update(new AgentNotebook.Task("b", "新问题", AgentNotebook.Status.OPEN, ""))
              .openTask()
              .isPresent());
      if (status != AgentNotebook.Status.DONE) {
        assertThrows(
            IllegalArgumentException.class,
            () -> b.update(new AgentNotebook.Task("a", "片尾", AgentNotebook.Status.DONE, "")));
        var resolved =
            b.update(new AgentNotebook.Task("a", "片尾", AgentNotebook.Status.DONE, "新证据 E1-S1"));
        assertEquals(AgentNotebook.Status.DONE, resolved.tasks().get("a").status());
      }
    }
  }

  @Test
  void redundantCitationIdsMustBeRealInlineReferencesWithClaims() {
    var tools =
        new AgentTools(1L, context, model, retrieval, frames, List.of(), new AgentSession());
    var args =
        json.createObjectNode()
            .put("id", "last")
            .put("heading", "片尾")
            .put("body", "原理[E1-S1]。实现[E2-S1]")
            .put("citations", "[\"E1-S1\",\"E2-S1\"]");
    var b = AgentNotebook.empty();
    var saved = tools.invoke(b, "writeSection", args);
    assertTrue(saved.success(), saved.message());
    assertEquals(2, saved.book().section("last").evidence().size());
    assertEquals("原理", saved.book().section("last").evidence().getFirst().claim());
    assertFalse(tools.invoke(b, "writeSection", args.put("body", "原理[E1-S1]")).success());
    assertFalse(tools.invoke(b, "writeSection", args.put("body", "[E1-S1][E2-S1]")).success());
    args.putArray("citations").add("E1-S99");
    assertFalse(tools.invoke(b, "writeSection", args.put("body", "虚构[E1-S99]")).success());
  }

  @Test
  void openTaskCannotBeSilentlyDropped() {
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            action("updateTasks", "id", "4", "title", "第四家", "status", "OPEN"),
            write("writeSection", "正文"),
            action("finish", "title", "未完成"),
            action(
                "updateTasks", "id", "4", "title", "第四家", "status", "UNRESOLVED", "reason", "没有画面"),
            action("finish", "title", "交付"));
    var out = loop.run(1L, context);
    assertEquals("交付", out.result().title());
    assertTrue(out.uncertainty().contains("第四家"));
  }

  @Test
  void directEvidenceSearchSkipsNestedLlmRetrievalPlanning() {
    var deepSeek = mock(DeepSeekUtils.class);
    var embedding = mock(com.example.server.utils.EmbeddingUtils.class);
    var qdrant = mock(QdrantVectorStore.class);
    var repair = mock(VectorRepair.class);
    when(embedding.embed(anyString())).thenReturn(List.of(1.0, 0.0));
    when(qdrant.search(anyLong(), anyList(), anyInt())).thenReturn(List.of());
    var service =
        new VideoEvidenceRetrievalService(
            repair, deepSeek, embedding, qdrant, new AgentTelemetry(null, json));
    var chunk =
        new VideoChunk(
            0,
            60_000,
            "CPU 安装与对齐三角标记",
            List.of("CPU", "三角标记"),
            List.of(new VideoContext.VideoSegment(0, 60_000, "对齐三角标记放下 CPU", List.of("CPU"), null)),
            List.of(1.0, 0.0));

    var hits = service.searchDirect(23L, "CPU 对齐三角标记", List.of(chunk));

    assertEquals(1, hits.size());
    assertTrue(hits.getFirst().snippet().contains("CPU"));
    verify(deepSeek, never()).planRetrieval(anyString());
  }

  @Test
  void duplicateReadReusesValueButDoesNotDisableTool() {
    when(frames.inspect(any(), anyLong(), anyString())).thenReturn("画面");
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            action("inspectFrame", "at", "0", "question", "文字"),
                action("inspectFrame", "at", "0", "question", "文字"),
            action("inspectFrame", "at", "360000", "question", "文字"),
                action("answer", "body", "读完"));
    loop.run(1L, context);
    verify(frames, times(1)).inspect(context, 0, "文字");
    verify(frames, times(1)).inspect(context, 360000, "文字");
  }

  @Test
  void pagingPreservesTailAndInvalidQuoteRejected() {
    var args = json.createObjectNode().put("offset", "7500");
    assertTrue(ToolArguments.page("文".repeat(7999) + "尾", args, 1000).endsWith("尾"));
    var tools =
        new AgentTools(1L, context, model, retrieval, frames, List.of(), new AgentSession());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new SectionEditor(tools.index)
                .citations(
                    json.createObjectNode()
                        .put(
                            "citations",
                            "[{\"id\":\"E1\",\"source\":\"ASR\",\"claim\":\"假\",\"quote\":\"虚拟线程\"}]")));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            EvidenceIndex.linkedTime(new AgentNotebook.Block("a", "标题", "[E1]", List.of()), "E1"));
  }

  @Test
  void batchReadsReturnBothResultsAndKeepOrder() {
    var calls = List.of(action("readEvidence", "id", "E1"), action("readEvidence", "id", "E2"));
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            new AgentModel.Action("batch", json.createObjectNode(), calls),
            action("answer", "body", "结论"));
    var state = loop.run(7L, context);
    assertEquals(3, state.round());
    verify(model)
        .decide(
            anyString(),
            argThat(
                v ->
                    v.contains("#1 readEvidence")
                        && v.contains("#2 readEvidence")
                        && v.indexOf("#1 readEvidence") < v.indexOf("#2 readEvidence")
                        && v.contains("旧版用平台线程")
                        && v.contains("新版本可使用虚拟线程")),
            anyList());
  }

  @Test
  void denseShortInputCompactsWithoutDroppingTaskAndHistory() {
    var small =
        new AgentLoopService(
            model,
            retrieval,
            store,
            new AgentTelemetry(null, json),
            frames,
            events,
            12000,
            30000,
            80000,
            0);
    when(model.compact(anyString())).thenReturn("保留首个知识点 #1");
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            action("saveFinding", "note", "甲".repeat(3500)),
                action("saveFinding", "note", "乙".repeat(3500)),
            action("saveFinding", "note", "丙".repeat(3500)), action("answer", "body", "完成"));
    small.run(7L, context);
    verify(model, atLeastOnce()).compact(anyString());
    verify(store, times(3))
        .historyStep(eq(7L), anyString(), any(), anyString(), anyString(), any());
  }

  @Test
  void extensionRespectsToolAllowlistAndKeepsTheCurrentPlan() {
    var extension = mock(AgentExtension.class);
    when(extension.specification())
        .thenReturn(
            dev.langchain4j.agent.tool.ToolSpecification.builder()
                .name("inspectDraft")
                .description("检查草稿")
                .build());
    when(extension.execute(any(), any())).thenReturn("草稿检查完成");
    loop.register(List.of(extension));
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            action("saveFinding", "note", "读取开篇"),
            action("inspectDraft"),
            write("writeSection", "跨章总结"),
            action("finish", "title", "汇总"));
    loop.run(1L, context);
    verify(extension).execute(any(), any());
    verify(model, atLeastOnce()).decide(anyString(), contains("草稿检查完成"), anyList());
    var book = AgentNotebook.empty();
    for (int i = 0; i < 50; i++) book = book.remember("事实" + i);
    assertEquals(50, book.findings().size());
  }

  @Test
  void dynamicBudgetScalesWithVideoDurationAndDensityAndOverridesTelemetryLimit() {
    var realTelemetry = new AgentTelemetry(null, new ObjectMapper());
    var budgetLoop =
        new AgentLoopService(
            model,
            retrieval,
            store,
            realTelemetry,
            frames,
            events,
            65536,
            1_800_000L,
            1_000_000L,
            2.0);
    var shortVideo =
        new VideoContext(
            "short.mp4",
            "总结",
            List.of(new VideoContext.VideoSegment(0, 600_000L, "短内容", List.of(), List.of())));
    var shortBudget = budgetLoop.dynamicBudget(shortVideo, true, false);
    assertEquals(1_000_000L, shortBudget.tokens());
    assertEquals(2.0, shortBudget.cost(), 1e-6);

    var longDenseVideo =
        new VideoContext(
            "long.mp4",
            "深度精讲",
            List.of(
                new VideoContext.VideoSegment(
                    0, 4_500_000L, "装".repeat(28_000), List.of("板".repeat(7_000)), List.of())));
    var longBudget = budgetLoop.dynamicBudget(longDenseVideo, true, false);
    assertTrue(longBudget.tokens() >= 3_000_000L && longBudget.tokens() <= 3_300_000L);
    assertEquals(2.0 * longBudget.scale(), longBudget.cost(), 1e-6);
    // 追问与单章修订不放大基线预算
    assertEquals(1_000_000L, budgetLoop.dynamicBudget(longDenseVideo, false, false).tokens());
    assertEquals(1_000_000L, budgetLoop.dynamicBudget(longDenseVideo, true, true).tokens());

    var extremeVideo =
        new VideoContext(
            "extreme.mp4",
            "全片分析",
            List.of(
                new VideoContext.VideoSegment(
                    0, 18_000_000L, "课".repeat(120_000), List.of(), List.of())));
    var capped = budgetLoop.dynamicBudget(extremeVideo, true, false);
    assertEquals(4_000_000L, capped.tokens());
    assertEquals(8.0, capped.cost(), 1e-6);

    // 验证 AgentTelemetry.outputLimit 读取同一份动态上限而非静态基线
    realTelemetry.start(23L, "深度精讲");
    realTelemetry.setBudgetOverride(longBudget.tokens(), longBudget.cost());
    realTelemetry.incrementCurrent("budgetTokens", 950_000L);
    int allowed = realTelemetry.outputLimit("测试提示词", 1_000_000L, 0.0, 0.0, 0.0, 32768);
    assertEquals(32768, allowed);
    realTelemetry.clear();

    // 验证高画面密度短视频也会获得视觉密度倍率加成
    var framesList =
        java.util.stream.IntStream.range(0, 150).mapToObj(i -> "f" + i + ".jpg").toList();
    var denseVisualShort =
        new VideoContext(
            "kimi.mp4",
            "精讲",
            List.of(
                new VideoContext.VideoSegment(
                    0, 1_020_000L, "短转写".repeat(500), List.of("图表"), framesList)));
    var visualBudget = budgetLoop.dynamicBudget(denseVisualShort, true, false);
    assertTrue(
        visualBudget.scale() > 1.5, "expected visual scale > 1.5, got " + visualBudget.scale());
  }

  @Test
  void repeatedBatchSurvivesCompactionButDoesNotResetStallCounter() throws Exception {
    var original = AgentNotebook.empty().remember("课尾纠正单位");
    var book = original.withReading(original.reading().record("E1", 1, 120, 0, 120));
    var session = new AgentSession();
    session.observeSuccess(original, book, "readEvidence", "E1 原文", true);
    assertFalse(session.finishTurn(book));
    for (int i = 0; i < 52; i++) session.observeSuccess(book, book, "readEvidence", "E1 原文", true);
    assertTrue(session.finishTurn(book));
    for (int i = 0; i < 5; i++) {
      book = book.compact("摘要" + i, List.of());
      assertTrue(book.findings().contains("课尾纠正单位"));
    }
    var restored = json.readValue(json.writeValueAsString(book), AgentNotebook.class);
    assertTrue(restored.reading().sources().get("E1").complete());
    assertTrue(session.hint(restored, context, 1000).contains("已重整"));
    var newer = restored.withReading(restored.reading().record("E2", 2, 250, 0, 250));
    session.observeSuccess(restored, newer, "readEvidence", "E2 原文", true);
    assertFalse(session.finishTurn(newer));
    assertFalse(session.hint(newer, context, 1000).contains("已重整"));
  }

  @Test
  void searchHitsErrorsAndOverlappingPagesAreNotFullReads() {
    var tools =
        new AgentTools(1L, context, model, retrieval, frames, List.of(), new AgentSession());
    var book = AgentNotebook.empty();
    var raw =
        tools
            .invoke(
                book,
                "readTimeline",
                action("readTimeline", "at", "0", "end", "420000").arguments())
            .message();
    var hit =
        tools.index.coverage(
            book.reading(), action("searchEvidence", "query", "线程"), 1, 100, "E1 0ms 片段");
    assertTrue(hit.sources().isEmpty());
    var first =
        tools.index.coverage(
            hit,
            action("readTimeline", "at", "0", "end", "420000"),
            2,
            raw.indexOf("E2 ") + 3,
            raw);
    assertTrue(first.sources().get("E1").complete());
    assertEquals(3, first.sources().get("E2").nextOffset());
    var page = raw.substring(raw.indexOf("E2 ")).stripTrailing();
    var tail =
        tools.index.coverage(
            first, action("readEvidence", "id", "E2", "offset", "5"), 3, 100, page);
    assertFalse(tail.sources().get("E2").complete());
    var full =
        tools.index.coverage(tail, action("readEvidence", "id", "E2", "offset", "2"), 4, 4, page);
    assertTrue(full.sources().get("E2").complete());
    assertSame(full, tools.index.coverage(full, action("readEvidence", "id", "E2"), 5, 100, page));
    var invalid =
        tools.invoke(book, "readEvidence", action("readEvidence", "id", "E15").arguments());
    assertFalse(invalid.success());
    assertTrue(new AgentSession().hint(invalid.book(), context, 1000).contains("已调取 0"));
  }

  @Test
  void mixedReadsAndUpdatesPersistInOrderAndPublicationRemainsSeparate() {
    var batch =
        List.of(
            action("readEvidence", "id", "E1"),
            action("readEvidence", "id", "E2"),
            action("updateTasks", "id", "a", "title", "线程", "status", "OPEN"),
            write("writeSection", "正文 [E1]"),
            action("readSection", "id", "jvm"),
            action("updateTasks", "id", "a", "title", "线程", "status", "DONE"),
            action("finish", "title", "提前提交"));
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            new AgentModel.Action("batch", json.createObjectNode(), batch),
            action("finish", "title", "正式发布"));
    var result = loop.run(6L, context);
    assertEquals("正式发布", result.result().title());
    verify(model)
        .decide(
            anyString(),
            argThat(
                prompt -> prompt.contains("#1 readEvidence") && prompt.contains("#2 readEvidence")),
            anyList());
    assertEquals(8, result.round());
    verify(store, times(7))
        .historyStep(eq(6L), anyString(), any(), anyString(), anyString(), any());
    verify(store)
        .historyStep(
            eq(6L),
            anyString(),
            argThat(
                b -> b.steps() == 5 && b.blocks().size() == 1 && b.reading().sources().size() == 2),
            eq("readSection"),
            contains("正文"),
            any());
    verify(store).publish(eq(6L), eq(result), any());
  }

  @Test
  void failedWriteDoesNotMarkTaskDoneAndIndependentReadsSurvive() {
    var calls =
        List.of(
            action("updateTasks", "id", "a", "title", "课题", "status", "OPEN"),
            action("writeSection", "id", "bad"),
            action("updateTasks", "id", "a", "title", "课题", "status", "DONE"),
            action("readEvidence", "id", "E2"));
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            new AgentModel.Action("batch", json.createObjectNode(), calls),
            write("writeSection", "改正"),
            action("updateTasks", "id", "a", "title", "课题", "status", "DONE"),
            action("finish", "title", "完成"));
    loop.run(1L, context);
    verify(store)
        .historyStep(
            anyLong(),
            anyString(),
            argThat(
                b -> b.steps() == 4 && b.tasks().get("a").status() == AgentNotebook.Status.OPEN),
            eq("readEvidence"),
            contains("新版本"),
            any());
  }

  @Test
  void resumeDraftWithPartialCoverageAndFirstChapter() throws Exception {
    var original =
        AgentNotebook.empty()
            .edit(new AgentNotebook.Block("first", "第一章", "已写内容", List.of()), false);
    var draft =
        original
            .withReading(
                AgentReading.empty().record("E1", 1, 80, 0, 80).record("E2", 2, 100, 0, 42))
            .observe("#1 readEvidence E1", "", "", 0, 0)
            .observe("#2 readEvidence E2", "", "", 0, 0);
    var restored = json.readValue(json.writeValueAsBytes(draft), AgentNotebook.class);
    when(store.notebook(38L, context.userGoal())).thenReturn(restored);
    when(model.decide(anyString(), anyString(), anyList()))
        .thenAnswer(
            call -> {
              String prompt = call.getArgument(1);
              if (prompt.contains("已完成工具数 2")) {
                assertTrue(prompt.contains("E2#2(offset=42)"));
                assertTrue(prompt.contains("未引用原文摘录 E2 ASR 新版本可使用虚拟线程"));
                assertTrue(prompt.contains("原文完整读取 1/2"));
                return write("writeSection", "第二章");
              }
              return action("finish", "title", "两章");
            });
    var result = loop.run(38L, context);
    assertEquals(2, result.result().sections().size());
    assertTrue(result.result().guide().contains("已写内容"));
    verify(model, never()).compact(anyString());
  }

  @Test
  void sourceOnlyHistoryCanExceed18kWithoutAskingModelToSummarize() {
    var b = AgentNotebook.empty();
    for (int i = 0; i < 12; i++)
      b = b.observe("#" + i + " readEvidence E" + i + " " + "文".repeat(2000), "", "", 0, 0);
    assertSame(b, new AgentCompaction(40000, 0).prepare(b, model));
    var trimmed = new AgentCompaction(10000, 0).prepare(b, model);
    assertTrue(AgentTelemetry.estimateTokens(AgentWorkingMemory.render(trimmed, 10000)) <= 10000);
    assertTrue(trimmed.recent().getLast().contains("E11"));
    verifyNoInteractions(model);
  }

  @Test
  void summaryFailureFallsBackToLocalWorkingSetButCancellationPropagates() {
    var b = AgentNotebook.empty();
    for (int i = 0; i < 7; i++)
      b = b.observe("#" + i + " inspectFrame " + i + "ms " + "图".repeat(1600), "", "", 0, 0);
    var previous = b;
    when(model.compact(anyString()))
        .thenThrow(new IllegalStateException("unavailable"))
        .thenThrow(new java.util.concurrent.CancellationException());
    var compacted = new AgentCompaction(8000, 0).prepare(previous, model);
    assertTrue(AgentTelemetry.estimateTokens(AgentWorkingMemory.render(compacted, 8000)) <= 8000);
    assertThrows(
        java.util.concurrent.CancellationException.class,
        () -> new AgentCompaction(8000, 0).prepare(previous, model));
  }

  @Test
  void sameResultOnlyAppearsOnceInWorkingMemory() {
    var b = AgentNotebook.empty();
    for (int i = 1; i <= 8; i++)
      b = b.observe("#" + i + " inspectFrame " + "画".repeat(1500), "", "", 0, 0);
    assertEquals(1, b.recent().size());
    assertTrue(b.recent().getFirst().startsWith("#8 "));
    assertSame(b, new AgentCompaction(8000, 0).prepare(b, model));
    verifyNoInteractions(model);
  }

  @Test
  void repeatedBatchTriggersRecoveryWithAnchorsThenDrafts() {
    var read1 = action("readEvidence", "id", "E1");
    var read2 = action("readEvidence", "id", "E2");
    var batch = new AgentModel.Action("batch", json.createObjectNode(), List.of(read1, read2));
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(batch, batch, write("writeSection", "对比"), action("finish", "title", "完成"));
    assertEquals("完成", loop.run(6L, context).result().title());
    verify(model).decide(anyString(), contains("已重整工作区"), anyList());
    verify(events).agent(eq(6L), anyString(), eq("context.recovery"), anyString());
    verify(model, never()).compact(anyString());
  }

  @Test
  void noGrowthFromUnhelpfulSummary() {
    var b = AgentNotebook.empty();
    for (int i = 0; i < 8; i++)
      b = b.observe("#" + i + " inspectFrame " + i + "ms " + "画".repeat(1500), "", "", 0, 0);
    when(model.compact(anyString())).thenReturn("超长".repeat(6000));
    var reduced = new AgentCompaction(8000, 0).prepare(b, model);
    assertTrue(reduced.summary().isBlank());
    assertSame(reduced, new AgentCompaction(8000, 0).prepare(reduced, model));
    verify(model, times(1)).compact(anyString());
  }

  @Test
  void toolTimeParserAcceptsClockStringsAndQuoteMatchToleratesPunctuationOnly() {
    assertEquals(
        20_000L, ToolArguments.parseMillis(json.createObjectNode().put("at", "20000"), "at"));
    assertEquals(
        20_000L, ToolArguments.parseMillis(json.createObjectNode().put("at", "00:20"), "at"));
    assertEquals(
        20_000L, ToolArguments.parseMillis(json.createObjectNode().put("at", "00:00:20"), "at"));
    assertEquals(
        3_723_000L, ToolArguments.parseMillis(json.createObjectNode().put("at", "01:02:03"), "at"));
    assertThrows(
        IllegalArgumentException.class,
        () -> ToolArguments.parseMillis(json.createObjectNode().put("at", "abc"), "at"));

    assertTrue(
        EvidenceIndex.containsQuote(
            "他说：“终于混到DeepSeek版本，愿意带我们做对比。”", "他说:\"终于混到DeepSeek版本,愿意带我们做对比.\""));
    assertFalse(EvidenceIndex.containsQuote("旧版用平台线程", "虚拟线程"));
  }

  @Test
  void sameReadAfterAWriteInOneBatchSeesTheUpdatedSection() {
    var read = action("readSection", "id", "jvm");
    var create = write("writeSection", "初稿");
    var calls = List.of(create, create, read, read, write("reviseSection", "新稿"), read);
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            new AgentModel.Action("batch", json.createObjectNode(), calls),
            action("finish", "title", "对比"));
    assertEquals(5, loop.run(1L, context).round());
    var order = inOrder(store);
    order
        .verify(store)
        .historyStep(eq(1L), anyString(), any(), eq("readSection"), contains("初稿"), any());
    order
        .verify(store)
        .historyStep(eq(1L), anyString(), any(), eq("readSection"), contains("新稿"), any());
  }

  @Test
  void draftReadsDoNotConfuseEqualHashCodes() {
    var tools =
        new AgentTools(1L, context, model, retrieval, frames, List.of(), new AgentSession());
    var first =
        AgentNotebook.empty().edit(new AgentNotebook.Block("a", "题", "Aa", List.of()), false);
    var next = first.edit(new AgentNotebook.Block("a", "题", "BB", List.of()), true);
    assertEquals(first.blocks().hashCode(), next.blocks().hashCode());
    var args = action("readSection", "id", "a").arguments();
    assertTrue(tools.invoke(first, "readSection", args).message().startsWith("Aa"));
    assertTrue(tools.invoke(next, "readSection", args).message().startsWith("BB"));
  }

  @Test
  void extensionsCannotShadowBuiltInToolsOrControlMessages() {
    var extension = mock(AgentExtension.class);
    for (String reserved : List.of("readEvidence", "finish", "answer", "invalid", "batch")) {
      when(extension.specification())
          .thenReturn(
              dev.langchain4j.agent.tool.ToolSpecification.builder()
                  .name(reserved)
                  .description("测试")
                  .build());
      assertThrows(
          IllegalStateException.class,
          () ->
              new AgentTools(
                  1L, context, model, retrieval, frames, List.of(extension), new AgentSession()));
    }
  }

  @Test
  void steeringDuringPublicationReturnsToTheLoopWithoutLosingDraft() {
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            write("writeSection", "初稿"),
            action("finish", "title", "尝试"),
            write("reviseSection", "调整后"),
            action("finish", "title", "终稿"));
    doThrow(new AnalysisRuns.DirectionChanged())
        .doNothing()
        .when(store)
        .publish(eq(1L), any(), any());
    var state = loop.run(1L, context);
    assertEquals("终稿", state.result().title());
    assertTrue(state.result().guide().contains("调整后"));
    verify(model, atLeastOnce()).decide(anyString(), contains("收到新要求"), anyList());
    verify(store).publish(eq(1L), eq(state), any());
  }

  @Test
  void patchRequiresCurrentCitationsAndUniqueText() {
    var tools =
        new AgentTools(1L, context, model, retrieval, frames, List.of(), new AgentSession());
    var initial = write("writeSection", "旧版说明。说明");
    var book = tools.invoke(AgentNotebook.empty(), initial.name(), initial.arguments()).book();
    var args = json.createObjectNode().put("id", "jvm").put("before", "旧版").put("after", "新版");
    assertFalse(tools.invoke(book, "patchSection", args).success());
    args.set("citations", initial.arguments().get("citations"));
    var saved = tools.invoke(book, "patchSection", args);
    assertTrue(saved.success());
    assertEquals("新版说明。说明", saved.book().section("jvm").body());
    assertFalse(tools.invoke(book, "patchSection", args.put("before", "说明")).success());
  }
}
