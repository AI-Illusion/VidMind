package com.example.server.utils;

import static org.junit.jupiter.api.Assertions.*;

import com.example.server.dto.TaskStage;
import com.example.server.service.AgentTelemetry;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.NonRetriableException;
import dev.langchain4j.exception.UnresolvedModelServerException;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class DeepSeekUtilsTest {
  @Test
  void distinguishesWrappedProviderAuthorizationFromQuotaAndInputErrors() {
    assertEquals(
        TaskStage.MODEL_AUTH,
        DeepSeekUtils.providerBlock(new RuntimeException(new HttpException(401, "private"))));
    assertEquals(
        TaskStage.MODEL_AUTH, DeepSeekUtils.providerBlock(new HttpException(403, "denied")));
    assertEquals(
        TaskStage.MODEL_AUTH,
        DeepSeekUtils.providerBlock(
            new dev.langchain4j.exception.AuthenticationException("expired")));
    assertEquals(
        TaskStage.MODEL_QUOTA, DeepSeekUtils.providerBlock(new HttpException(402, "balance")));
    var quota = new HttpException(429, "{\"error\":{\"code\":\"insufficient_quota\"}}");
    assertEquals(TaskStage.MODEL_QUOTA, DeepSeekUtils.providerBlock(new RuntimeException(quota)));
    assertNull(
        DeepSeekUtils.providerBlock(
            new HttpException(429, "{\"error\":{\"code\":\"rate_limit_exceeded\"}}")));
    assertNull(DeepSeekUtils.providerBlock(new HttpException(429, "rate limited")));
    assertNull(DeepSeekUtils.providerBlock(new HttpException(400, "input")));
  }

  @Test
  void eofAndIoExceptionsAreRetriableWhileClientErrorsFailFast() {
    Throwable wrappedEof =
        new RuntimeException(new IOException(new EOFException("EOF reached while reading")));
    assertTrue(DeepSeekUtils.isRetriableModelFailure(wrappedEof));
    assertTrue(DeepSeekUtils.isRetriableModelFailure(new RuntimeException(new TimeoutException())));
    assertTrue(DeepSeekUtils.isRetriableModelFailure(new HttpException(429, "rate limit")));
    assertTrue(DeepSeekUtils.isRetriableModelFailure(new HttpException(502, "bad gateway")));
    assertTrue(
        DeepSeekUtils.isRetriableModelFailure(
            new UnresolvedModelServerException(new UnresolvedAddressException())));
    assertTrue(
        DeepSeekUtils.isRetriableModelFailure(
            new RuntimeException(new UnknownHostException("api.deepseek.com"))));
    assertFalse(DeepSeekUtils.isRetriableModelFailure(new HttpException(400, "bad request")));
    assertFalse(DeepSeekUtils.isRetriableModelFailure(new NonRetriableException("invalid key")));
  }

  @Test
  void streamingChatReassemblesChunksAndRetriesAfterMidStreamEof() throws Exception {
    ObjectMapper json = new ObjectMapper();
    AtomicInteger attempts = new AtomicInteger();
    AtomicBoolean sawStreamFlag = new AtomicBoolean();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          String body =
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          if (json.readTree(body).path("stream").asBoolean(false)) {
            sawStreamFlag.set(true);
          }
          if (attempts.incrementAndGet() == 1) {
            // 模拟上游网关在读响应中途直接掐断连接，触发 EOFException。
            exchange.close();
            return;
          }
          String sse =
              "data: {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"跨视频\"}}]}\n\n"
                  + "data: {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"回答成功\"}}]}\n\n"
                  + "data: {\"id\":\"chatcmpl-1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                  + "data: [DONE]\n\n";
          byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();

    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    executor.setCorePoolSize(2);
    executor.setMaxPoolSize(2);
    executor.initialize();
    try {
      AgentTelemetry telemetry = new AgentTelemetry(null, json);
      String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
      DeepSeekUtils utils =
          new DeepSeekUtils(
              "test-key", baseUrl, "deepseek-flash", 10, 0, 0, 0, 50000, telemetry, json, executor);

      String answer = utils.answerCrossVideo("测试问题", "测试证据", q -> "");
      assertEquals("跨视频回答成功", answer);
      assertEquals(2, attempts.get());
      assertTrue(sawStreamFlag.get(), "请求体必须启用 stream=true");
    } finally {
      executor.shutdown();
      server.stop(0);
    }
  }

  @Test
  void incompleteFollowUpStreamNeverRetriesOrPublishesPartialText() throws Exception {
    var attempts = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          attempts.incrementAndGet();
          exchange.getRequestBody().readAllBytes();
          byte[] text =
              "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"半句\"}}]}\n\n"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, text.length);
          try (var out = exchange.getResponseBody()) {
            out.write(text);
          } finally {
            exchange.close();
          }
        });
    server.start();
    var executor = new ThreadPoolTaskExecutor();
    executor.initialize();
    try {
      var json = new ObjectMapper();
      var client =
          new DeepSeekUtils(
              "test",
              "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
              "deepseek-flash",
              5,
              0,
              0,
              0,
              50000,
              new AgentTelemetry(null, json),
              json,
              executor);
      var parts = new StringBuilder();
      assertThrows(
          RuntimeException.class,
          () -> client.streamDecision("回答", "问", java.util.List.of(), parts::append));
      assertEquals("半句", parts.toString());
      assertEquals(1, attempts.get());
    } finally {
      executor.shutdown();
      server.stop(0);
    }
  }

  @Test
  void readsNativeStreamingToolNameAndArguments() throws Exception {
    var json = new ObjectMapper();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          var request = json.readTree(exchange.getRequestBody());
          assertEquals("readTimeline", request.at("/tools/0/function/name").asText());
          assertEquals("disabled", request.at("/thinking/type").asText());
          assertFalse(request.has("reasoning_effort"));
          String sse =
              "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call1\",\"type\":\"function\",\"function\":{\"name\":\"readTimeline\",\"arguments\":\"{\\\"at\\\":\\\"60000\\\"}\"}}]}}]}\n\n"
                  + "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n";
          if (request.path("messages").toString().contains("hidden-tool-test"))
            sse = sse.replace("readTimeline", "readFile");
          var bytes = sse.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    var pool = new ThreadPoolTaskExecutor();
    pool.initialize();
    try {
      var client =
          new DeepSeekUtils(
              "test-key",
              "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
              "test",
              5,
              0,
              0,
              0,
              50000,
              32768,
              "high",
              true,
              new AgentTelemetry(null, json),
              json,
              pool);
      var spec =
          dev.langchain4j.agent.tool.ToolSpecification.builder()
              .name("readTimeline")
              .description("读取")
              .parameters(
                  dev.langchain4j.model.chat.request.json.JsonObjectSchema.builder()
                      .addStringProperty("at")
                      .build())
              .build();
      var decision = client.decide("选择工具", "时间轴", java.util.List.of(spec));
      assertEquals("readTimeline", decision.name());
      assertEquals("60000", decision.arguments().path("at").asText());
      var text = new StringBuilder();
      var streamed = client.streamDecision("选择工具", "时间轴", java.util.List.of(spec), text::append);
      assertEquals(decision, streamed);
      assertTrue(text.isEmpty(), "工具参数不能当作回答展示");
      var invalid = client.decide("hidden-tool-test", "时间轴", java.util.List.of(spec));
      assertEquals("invalid", invalid.name());
      assertEquals(0, invalid.arguments().size());
    } finally {
      pool.shutdown();
      server.stop(0);
    }
  }

  @Test
  void respectsRetryAfterSecondsAndIgnoresMalformedHeaders() {
    assertEquals(3000, GatewayAvailability.retryAfterMillis("3"));
    assertEquals(0, GatewayAvailability.retryAfterMillis("invalid"));
    assertEquals(0, GatewayAvailability.retryAfterMillis("-1"));
  }
}
