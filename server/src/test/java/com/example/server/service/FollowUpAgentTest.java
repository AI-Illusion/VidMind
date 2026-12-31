package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.*;
import com.example.server.media.vision.FrameInspector;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class FollowUpAgentTest {
  private final ObjectMapper json = new ObjectMapper();
  private final AgentModel model = mock(AgentModel.class);
  private final FrameInspector frames = mock(FrameInspector.class);
  private final AgentTelemetry telemetry = new AgentTelemetry(null, json);
  private final LongVideoContextService retrieval = mock(LongVideoContextService.class);
  private final FollowUpAgent qa = new FollowUpAgent(model, retrieval, frames, telemetry);
  private final VideoContext context =
      new VideoContext(
          "private://video",
          "问交点",
          List.of(
              new VideoContext.VideoSegment(
                  60000, 120000, "交点是(1,2)。", List.of("行图像"), List.of())));
  private final List<VideoEvidenceHit> hits =
      List.of(new VideoEvidenceHit(60000, 120000, "ASR", "讲师介绍交点", "", List.of()));

  private AgentModel.Action action(String name, String... entries) {
    var args = json.createObjectNode();
    for (int i = 0; i < entries.length; i += 2) args.put(entries[i], entries[i + 1]);
    return new AgentModel.Action(name, args);
  }

  @Test
  void notesAndRecentHistoryComeFirstAndNoVideoWorkOrPublishingOccurs() {
    var store = mock(AgentCheckpointService.class);
    var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
    var loop =
        new AgentLoopService(
            model,
            retrieval,
            store,
            telemetry,
            frames,
            mock(TaskEventService.class),
            65536,
            1800000,
            2500000,
            0);
    var ai = new AiService(null, null, retrieval, loop, store, telemetry, null, null, null, redis);
    var report =
        new AnalysisResult(
            "讲义", List.of(), List.of(), List.of(), List.of(), "开场" + "中".repeat(10000) + "尾部结论");
    when(store.loadResult(54L, "目标")).thenReturn(new AgentState("目标", null, report, "存疑点", 1));
    when(redis.opsForList().range(anyString(), eq(0L), eq(9L)))
        .thenReturn(List.of("最早对话", "二", "三", "四", "五", "最新对话"));
    var parts = new ArrayList<String>();
    when(model.streamDecision(anyString(), anyString(), anyList(), any()))
        .thenAnswer(
            inv -> {
              String input = inv.getArgument(1);
              assertTrue(
                  input.contains("开场")
                      && input.contains("尾部结论")
                      && input.contains("最新对话")
                      && input.contains("存疑点"));
              assertTrue(input.endsWith("怎么理解？"));
              assertFalse(input.contains("最早对话") || input.contains("private://video"));
              assertTrue(AgentExecutionBudget.remainingMillis() <= 60000);
              inv.<Consumer<String>>getArgument(3).accept("答案");
              return action("answer", "body", "答案");
            });
    assertEquals("答案", ai.followUp(54L, context, "目标", "怎么理解？", p -> {}, parts::add));
    assertEquals(List.of("答案"), parts);
    verify(redis.opsForList()).rightPush(anyString(), contains("答：答案"));
    verify(store, never()).publish(anyLong(), any(), any());
    verifyNoInteractions(retrieval, frames);
    assertNull(AgentExecutionBudget.captureDeadlineNanos());
  }

  @Test
  void failedStreamAndInvalidAnswerAreNeverAddedToConversation() {
    var store = mock(AgentCheckpointService.class);
    var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
    var loop =
        new AgentLoopService(
            model,
            retrieval,
            store,
            telemetry,
            frames,
            mock(TaskEventService.class),
            65536,
            1800000,
            2500000,
            0);
    var ai = new AiService(null, null, retrieval, loop, store, telemetry, null, null, null, redis);
    when(model.streamDecision(anyString(), anyString(), anyList(), any()))
        .thenAnswer(
            inv -> {
              inv.<Consumer<String>>getArgument(3).accept("未完成");
              throw new IllegalStateException("连接断开");
            })
        .thenReturn(action("answer", "body", "[E404]"));
    var parts = new ArrayList<String>();
    for (int i = 0; i < 2; i++)
      assertThrows(
          IllegalStateException.class,
          () -> ai.followUp(54L, context, "目标", "问", p -> {}, parts::add));
    assertEquals(List.of("未完成"), parts);
    verify(redis.opsForList(), never()).rightPush(anyString(), anyString());
    verifyNoInteractions(retrieval, frames);
    assertNull(AgentExecutionBudget.captureDeadlineNanos());
  }

  @Test
  void fourTurnsAtMostWithOneSearchOneReadAndOneFrame() {
    when(retrieval.searchForFollowUp(eq(54L), any())).thenReturn(hits);
    when(frames.inspect(context, 65000, "看图")).thenReturn("图上有两条直线");
    var count = new AtomicInteger();
    when(model.streamDecision(anyString(), anyString(), anyList(), any()))
        .thenAnswer(
            inv -> {
              var names =
                  inv.<List<ToolSpecification>>getArgument(2).stream()
                      .map(ToolSpecification::name)
                      .toList();
              String input = inv.getArgument(1);
              return switch (count.incrementAndGet()) {
                case 1 -> {
                  assertEquals(List.of("searchEvidence"), names);
                  yield action("searchEvidence", "query", "两条直线");
                }
                case 2 -> {
                  assertEquals(List.of("readEvidence", "inspectFrame"), names);
                  assertTrue(input.contains("讲师介绍交点"));
                  yield action("readEvidence", "id", "E1");
                }
                case 3 -> {
                  assertEquals(List.of("inspectFrame"), names);
                  assertTrue(input.contains("交点是(1,2)"));
                  yield action("inspectFrame", "at", "01:05", "question", "看图");
                }
                case 4 -> {
                  assertTrue(names.isEmpty());
                  assertTrue(input.contains("图上有两条直线"));
                  yield action("answer", "body", "交点[E1-S1]，见图[E1][E8]");
                }
                default -> throw new AssertionError("超过四轮");
              };
            });
    var phases = new ArrayList<String>();
    assertEquals("交点[01:00]，见图[01:00]", qa.answer(54L, context, phases::add, t -> {}));
    assertEquals(4, count.get());
    assertTrue(phases.containsAll(List.of("检索视频证据", "核对片段原文", "查看关键画面")));
    verify(retrieval).searchForFollowUp(eq(54L), argThat(c -> c.userGoal().equals("两条直线")));
    verify(frames).inspect(context, 65000, "看图");
    verifyNoMoreInteractions(retrieval, frames);
  }

  @Test
  void repeatedAndBatchedFrameRequestsCannotStartAVisualLoop() {
    var inspect = action("inspectFrame", "at", "65000", "question", "图");
    var batch =
        new AgentModel.Action("batch", json.createObjectNode(), Collections.nCopies(272, inspect));
    when(retrieval.searchForFollowUp(eq(54L), any())).thenReturn(hits);
    when(frames.inspect(context, 65000, "图")).thenReturn("图");
    when(model.streamDecision(anyString(), anyString(), anyList(), any()))
        .thenReturn(
            action("searchEvidence", "query", "图"), batch, batch, action("answer", "body", "无法确认"));
    assertEquals("无法确认", qa.answer(54L, context, p -> {}, t -> {}));
    verify(frames, times(1)).inspect(any(), anyLong(), anyString());
    verify(model, times(4)).streamDecision(anyString(), anyString(), anyList(), any());
    verifyNoMoreInteractions(frames);
  }

  @Test
  void cannotBypassNotesOrEnterNotebookTools() {
    when(model.streamDecision(anyString(), anyString(), anyList(), any()))
        .thenReturn(action("writeSection", "id", "bad"), action("answer", "body", "已有材料不足"));
    assertEquals("已有材料不足", qa.answer(54L, context, p -> {}, t -> {}));
    verify(model).streamDecision(anyString(), anyString(), argThat(List::isEmpty), any());
    verifyNoInteractions(frames, retrieval);
  }

  @Test
  void parentDeadlineWinsAndShortBudgetReservesFinalAnswer() {
    when(model.streamDecision(anyString(), anyString(), anyList(), any()))
        .thenReturn(action("answer", "body", "答"));
    try (var scope = AgentExecutionBudget.open(5000)) {
      assertEquals("答", qa.answer(54L, context, p -> {}, t -> {}));
      verify(model).streamDecision(anyString(), anyString(), argThat(List::isEmpty), any());
    }
    try (var scope = AgentExecutionBudget.inherit(System.nanoTime() - 1)) {
      assertThrows(
          AgentExecutionBudget.DeadlineExceededException.class,
          () -> qa.answer(54L, context, p -> {}, t -> {}));
    }
    verifyNoMoreInteractions(model);
    verifyNoInteractions(frames, retrieval);
  }

  @Test
  void missingIndexNeverBuildsSummariesOrWritesToStorage() {
    var store = mock(AgentCheckpointService.class);
    var chunks = mock(VideoChunkingService.class);
    var search = mock(VideoEvidenceRetrievalService.class);
    var service = new LongVideoContextService(telemetry, store, chunks, search, null);
    when(search.searchDirect(eq(54L), eq("问交点"), anyList())).thenReturn(hits);
    assertEquals(hits, service.searchForFollowUp(54L, context));
    verify(store).loadChunks(54L);
    verify(search)
        .searchDirect(
            eq(54L),
            eq("问交点"),
            argThat(
                list ->
                    list.size() == 1 && list.getFirst().rawSegments().equals(context.segments())));
    verifyNoMoreInteractions(store, search);
    verifyNoInteractions(chunks);
  }
}
