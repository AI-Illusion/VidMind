package com.example.server.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.example.server.dto.VideoContext;
import com.example.server.service.*;
import com.example.server.utils.DeepSeekUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class FollowUpStreamTest {
  private final AiService ai = mock(AiService.class);
  private final MediaService media = mock(MediaService.class);
  private final AgentCheckpointService store = mock(AgentCheckpointService.class);
  private final AnalysisDispatchService dispatch = mock(AnalysisDispatchService.class);
  private final VideoContext context = new VideoContext("example.mp4", "问", List.of());

  private AnalysisController controller() {
    return new AnalysisController(
        ai,
        dispatch,
        store,
        mock(AgentEvaluationService.class),
        mock(AgentTelemetry.class),
        media,
        mock(TaskEventService.class),
        new AnalysisStatusService(store, dispatch),
        Thread::startVirtualThread);
  }

  private MvcResult open() throws Exception {
    when(store.loadContext(7L)).thenReturn(context);
    var mvc = MockMvcBuilders.standaloneSetup(controller()).build();
    return mvc.perform(
            post("/analysis/follow-up/stream")
                .requestAttr(AuthService.REQUEST_USER_ID, 3L)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
                .content("{\"id\":7,\"question\":\"问\",\"goal\":\"目标\"}"))
        .andExpect(request().asyncStarted())
        .andReturn();
  }

  @Test
  void permissionChecksPrecedeStreaming() {
    when(media.requireOwnedMetadata(7L, 3L)).thenThrow(new SecurityException());
    assertThrows(
        SecurityException.class,
        () -> controller().streamFollowUp(new AnalysisController.Question(7L, "问", "目标"), 3L));
    verifyNoInteractions(store, dispatch, ai);
  }

  @Test
  void forwardsRealProviderDeltaBeforeTheAnswerIsFinished() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var release = new CountDownLatch(1);
    var sent = new CountDownLatch(1);
    var requests = new AtomicInteger();
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          requests.incrementAndGet();
          exchange.getRequestBody().readAllBytes();
          exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, 0);
          try (var out = exchange.getResponseBody()) {
            out.write(
                ("data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"上半\"}}]}\n\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            sent.countDown();
            try {
              release.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            out.write(
                ("data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"下半\"}}]}\n\n"
                        + "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
                    .getBytes(StandardCharsets.UTF_8));
          } finally {
            exchange.close();
          }
        });
    var pool = new ThreadPoolTaskExecutor();
    pool.initialize();
    server.start();
    try {
      var json = new ObjectMapper();
      var client =
          new DeepSeekUtils(
              "test",
              "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
              "test",
              12,
              0,
              0,
              0,
              50000,
              new AgentTelemetry(null, json),
              json,
              pool);
      when(ai.followUp(eq(7L), same(context), eq("目标"), eq("问"), any(), any()))
          .thenAnswer(
              inv -> {
                inv.<Consumer<String>>getArgument(4).accept("查阅笔记");
                return client
                    .streamDecision("回答", "问", List.of(), inv.getArgument(5))
                    .arguments()
                    .path("body")
                    .asText();
              });
      var result = open();
      verify(dispatch).requireAiQuota(3L);
      verify(store, times(1)).loadContext(7L);
      assertTrue(sent.await(5, TimeUnit.SECONDS));
      var response = result.getResponse();
      long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
      while (!response.getContentAsString(StandardCharsets.UTF_8).contains("上半")
          && System.nanoTime() < end) Thread.sleep(10);
      String first = response.getContentAsString(StandardCharsets.UTF_8);
      assertTrue(first.contains("查阅笔记") && first.contains("\"delta\":\"上半\""), first);
      assertFalse(first.contains("COMPLETED"));
      release.countDown();
      result.getAsyncResult(5000);
      String body = response.getContentAsString(StandardCharsets.UTF_8);
      assertTrue(body.contains("\"delta\":\"下半\""), body);
      assertTrue(body.contains("\"result\":\"上半下半\""), body);
      assertTrue(body.indexOf("下半") < body.indexOf("COMPLETED"));
      assertEquals(1, requests.get());
    } finally {
      release.countDown();
      pool.shutdown();
      server.stop(0);
    }
  }

  @Test
  void providerErrorEndsTheStreamWithoutInternalDetails() throws Exception {
    when(ai.followUp(eq(7L), same(context), anyString(), anyString(), any(), any()))
        .thenThrow(new IllegalStateException("internal detail"));
    var result = open();
    result.getAsyncResult(5000);
    String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    assertTrue(body.contains("FAILED"), body);
    assertFalse(body.contains("internal detail"));
    assertFalse(body.contains("COMPLETED"));
  }

  @Test
  void disconnectedClientInterruptsTheAgent() throws Exception {
    var started = new CountDownLatch(1);
    var cancelled = new CountDownLatch(1);
    when(ai.followUp(eq(7L), same(context), anyString(), anyString(), any(), any()))
        .thenAnswer(
            inv -> {
              started.countDown();
              try {
                Thread.sleep(15000);
              } catch (InterruptedException e) {
                cancelled.countDown();
                throw e;
              }
              return "late result";
            });
    var result = open();
    assertTrue(started.await(2, TimeUnit.SECONDS));
    var async =
        (org.springframework.mock.web.MockAsyncContext) result.getRequest().getAsyncContext();
    for (var listener : async.getListeners())
      listener.onComplete(new jakarta.servlet.AsyncEvent(async));
    assertTrue(cancelled.await(2, TimeUnit.SECONDS));
    assertFalse(result.getResponse().getContentAsString().contains("COMPLETED"));
  }
}
