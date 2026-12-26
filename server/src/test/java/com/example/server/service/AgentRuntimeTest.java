package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class AgentRuntimeTest {
  private final ObjectMapper json = new ObjectMapper();
  private final DeepSeekUtils model = mock(DeepSeekUtils.class);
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
          10,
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

  private DeepSeekUtils.Action action(String name, String... args) {
    var node = json.createObjectNode();
    for (int i = 0; i < args.length; i += 2) node.put(args[i], args[i + 1]);
    return new DeepSeekUtils.Action(name, node);
  }

  private DeepSeekUtils.Action write(String tool, String content) {
    return action(tool, "id", "jvm", "heading", "线程", "body", content, "starts", "0,360000");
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
    var state = loop.run(1L, context, null);
    assertEquals(5, state.round());
    assertEquals(2, state.result().evidence().size());
    assertTrue(state.result().guide().contains("完整对比"));
    assertFalse(state.result().guide().contains("草稿"));
    assertEquals("未给出吞吐量", state.uncertainty());
    verify(model).review(contains("新版本可使用虚拟线程"));
    verify(model, never()).decide(anyString(), contains("private://"), anyList());
    verify(store, times(4)).saveNotebook(eq(1L), anyString(), any(), any());
    verify(store).publish(eq(1L), eq(state), eq(AnalysisMode.GENERAL), any());
  }

  @Test
  void resumeDoesNotRewriteFinishedSections() throws Exception {
    var saved =
        AgentNotebook.empty()
            .edit(new AgentNotebook.Block("intro", "引言", "原文", List.of(0L)), false)
            .observe("saved", false);
    when(store.notebook(anyLong(), anyString(), any()))
        .thenReturn(json.readValue(json.writeValueAsString(saved), AgentNotebook.class));
    when(model.decide(anyString(), contains("intro"), anyList()))
        .thenReturn(write("writeSection", "续写"), action("finish", "title", "两章"));
    var state = loop.run(1L, context, null);
    assertEquals(3, state.round());
    assertEquals("原文", state.result().sections().getFirst().items().getFirst());
    assertEquals(2, state.result().sections().size());
  }

  @Test
  void scopedRevisionCannotOverwriteOtherSectionsOrAppend() {
    var a = new AgentNotebook.Block("intro", "引言", "原文", List.of(0L));
    var b = new AgentNotebook.Block("jvm", "正文", "旧版", List.of(360000L));
    var scoped = new AgentNotebook(List.of(a, b), List.of(), List.of(), 0, "jvm");
    assertThrows(IllegalArgumentException.class, () -> scoped.edit(a, true));
    assertThrows(IllegalArgumentException.class, () -> scoped.edit(b, false));
    when(store.notebook(anyLong(), anyString(), any())).thenReturn(scoped);
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(write("reviseSection", "新版"), action("finish", "title", "报告"));
    var state = loop.run(1L, context, null);
    assertEquals("原文", state.result().sections().getFirst().items().getFirst());
    assertEquals("新版", state.result().sections().getLast().items().getFirst());
  }

  @Test
  void repeatedRequestsStopWithoutPublishing() {
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(action("readTimeline", "at", "0"));
    assertThrows(AgentLoopService.BudgetExceededException.class, () -> loop.run(1L, context, null));
    verify(store, never()).publish(anyLong(), any(), any(), any());
  }

  @Test
  void directAnswerDoesNotPersistFollowUpOrCallOtherModels() {
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(action("answer", "body", "可以使用虚拟线程"));
    assertTrue(loop.followUp(1L, context, null).result().guide().contains("虚拟线程"));
    verifyNoInteractions(store, frames, events);
    verify(model, never()).review(anyString());
  }

  @Test
  void untrustedToolsCannotChooseSourcesOrInventCitations() {
    when(model.decide(anyString(), anyString(), anyList()))
        .thenReturn(
            action("readFile", "path", "fake"),
            action("writeSection", "id", "x", "starts", "55", "body", "伪造", "heading", "错"),
            action("answer", "body", "无法证实"));
    var state = loop.run(1L, context, null);
    assertFalse(state.result().guide().contains("伪造"));
    verifyNoInteractions(frames);
    verify(model).decide(anyString(), contains("引用必须使用真实片段"), anyList());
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
  void adaptiveActionBudgetScalesWithDurationDensityAndTaskType() {
    var adaptiveLoop =
        new AgentLoopService(
            model,
            retrieval,
            store,
            new AgentTelemetry(null, json),
            frames,
            events,
            60,
            30000,
            50000,
            0);
    var shortVideo =
        new VideoContext(
            "private://short",
            "总结",
            List.of(new VideoContext.VideoSegment(0, 180_000, "短片", null, null)));
    var mediumVideo =
        new VideoContext(
            "private://medium",
            "精讲",
            List.of(new VideoContext.VideoSegment(0, 1_140_000, "19分钟视频", null, null)));
    var longVideo =
        new VideoContext(
            "private://long",
            "长课",
            List.of(new VideoContext.VideoSegment(0, 5_400_000, "90分钟课程", null, null)));

    assertEquals(19, adaptiveLoop.actionBudget(shortVideo, 1, AnalysisMode.LEARNING, true, false));
    assertEquals(15, adaptiveLoop.actionBudget(shortVideo, 1, AnalysisMode.GENERAL, true, false));
    assertEquals(34, adaptiveLoop.actionBudget(mediumVideo, 6, AnalysisMode.LEARNING, true, false));
    assertEquals(60, adaptiveLoop.actionBudget(longVideo, 20, AnalysisMode.LEARNING, true, false));
    assertEquals(12, adaptiveLoop.actionBudget(longVideo, 20, AnalysisMode.LEARNING, false, false));
    assertEquals(16, adaptiveLoop.actionBudget(longVideo, 20, AnalysisMode.LEARNING, true, true));
  }

  @Test
  void retryAfterBudgetExhaustionGetsFreshRunBudgetAndPublishesExistingSections() {
    var exhausted =
        new AgentNotebook(
            List.of(new AgentNotebook.Block("intro", "引言", "已写正文", List.of(0L))),
            List.of(),
            List.of("writeSection 已保存 intro"),
            24,
            null);
    when(store.notebook(anyLong(), anyString(), any())).thenReturn(exhausted);
    when(model.decide(anyString(), contains("intro"), anyList()))
        .thenReturn(action("finish", "title", "恢复发布", "uncertainty", ""));

    var state = loop.run(1L, context, null);

    assertEquals("恢复发布", state.result().title());
    assertEquals(25, state.round());
    verify(store).publish(eq(1L), eq(state), eq(AnalysisMode.GENERAL), any());
  }

  @Test
  void compactDirectoryHidesGetVideoOverviewWhenFullyIncludedAndNotebookKeepsSixRecentEntries() {
    var segments = new java.util.ArrayList<VideoContext.VideoSegment>();
    var directory = new java.util.ArrayList<DirectoryEntry>();
    for (int i = 0; i < 12; i++) {
      long start = i * 360_000L;
      segments.add(
          new VideoContext.VideoSegment(start, start + 60_000L, "第" + i + "段", null, null));
      directory.add(
          new DirectoryEntry(start, start + 360_000L, "主题" + (i + 1), List.of("关键词" + i), 2));
    }
    var longContext = new VideoContext("private://pc", "装机教程", segments);
    when(retrieval.buildDirectory(eq(1L), any())).thenReturn(directory);
    when(retrieval.searchEvidenceDirect(eq(1L), any()))
        .thenReturn(List.of(new VideoEvidenceHit(0, 60_000, "ASR", "主板安装", "主板安装", List.of())));
    var toolsSeen = new java.util.ArrayList<List<dev.langchain4j.agent.tool.ToolSpecification>>();
    when(model.decide(anyString(), anyString(), anyList()))
        .thenAnswer(
            invocation -> {
              toolsSeen.add(invocation.getArgument(2));
              return toolsSeen.size() == 1
                  ? action("searchEvidence", "query", "主板安装")
                  : action("answer", "body", "已完成");
            });

    var state = loop.run(1L, longContext, null);

    assertTrue(state.result().guide().contains("已完成"));
    assertFalse(
        toolsSeen.getFirst().stream().anyMatch(t -> "getVideoOverview".equals(t.name())),
        "12-entry directory fits in overview so getVideoOverview should be hidden");
    verify(retrieval).searchEvidenceDirect(eq(1L), any());
    verify(retrieval, never()).searchEvidence(anyLong(), any());

    var book = AgentNotebook.empty();
    for (int i = 1; i <= 8; i++) book = book.observe("step-" + i, false);
    assertEquals(
        List.of("step-3", "step-4", "step-5", "step-6", "step-7", "step-8"), book.recent());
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
  void finalStepWithWrittenSectionsRestrictsToolsToFinishAndAddsWrapUpNotice() {
    var tightLoop =
        new AgentLoopService(
            model,
            retrieval,
            store,
            new AgentTelemetry(null, json),
            frames,
            events,
            4,
            30000,
            50000,
            0);
    var observations = new java.util.ArrayList<String>();
    var toolNamesPerStep = new java.util.ArrayList<List<String>>();
    when(model.decide(anyString(), anyString(), anyList()))
        .thenAnswer(
            invocation -> {
              observations.add(invocation.getArgument(1));
              @SuppressWarnings("unchecked")
              List<dev.langchain4j.agent.tool.ToolSpecification> tools = invocation.getArgument(2);
              toolNamesPerStep.add(tools.stream().map(t -> t.name()).toList());
              return switch (observations.size()) {
                case 1 -> write("writeSection", "第一章正文");
                case 2 -> action("readTimeline", "at", "0");
                case 3 -> action("saveFinding", "note", "记录要点");
                default -> action("finish", "title", "末步顺利发布", "uncertainty", "");
              };
            });

    var state = tightLoop.run(1L, context, null);

    assertEquals("末步顺利发布", state.result().title());
    assertEquals(4, observations.size());
    assertFalse(observations.get(0).contains("即将达到步数上限"));
    assertTrue(observations.get(1).contains("【即将达到步数上限】"));
    assertTrue(observations.get(2).contains("【即将达到步数上限】"));
    assertTrue(observations.get(3).contains("【最后一步】"));
    assertEquals(List.of("finish"), toolNamesPerStep.get(3));
    assertTrue(toolNamesPerStep.get(1).size() > 1);
  }
}
