package com.example.server.utils;

import static org.junit.jupiter.api.Assertions.*;

import com.alibaba.fastjson2.JSON;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class QwenMediaAdaptersTest {
  @Test
  void standardRerankAndGenericVisionUseIndependentSettings() throws Exception {
    var target =
        VisionClient.resolveEndpoint(
            "openai",
            "independent",
            "https://example.org/v1/chat/completions",
            "custom",
            "ds",
            "url",
            "model",
            "q",
            "url",
            "model");
    assertEquals("independent", target.apiKey());
    assertEquals("custom", target.model());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            VisionClient.resolveEndpoint(
                "openai",
                "",
                "https://example.org",
                "m",
                "ds",
                "url",
                "model",
                "q",
                "url",
                "model"));
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var request = new AtomicReference<String>();
    server.createContext(
        "/rerank",
        e -> {
          request.set(new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          byte[] bytes = "{\"results\":[{\"index\":0,\"relevance_score\":0.92}]}".getBytes();
          e.sendResponseHeaders(200, bytes.length);
          e.getResponseBody().write(bytes);
          e.close();
        });
    server.start();
    try {
      var client =
          new RerankerUtils(
              "http://127.0.0.1:" + server.getAddress().getPort() + "/rerank",
              "test-key",
              "m",
              3,
              1,
              null,
              "standard");
      assertEquals(0.92, client.rerank("test", List.of("doc")).get(0), 1e-6);
      var json = JSON.parseObject(request.get());
      assertEquals("test", json.getString("query"));
      assertEquals(1, json.getJSONArray("documents").size());
      assertFalse(json.containsKey("input"));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void transportCircuitDoesNotReopenFromALateSuccess() {
    var guard = new GatewayAvailability();
    guard.finish(guard.enter(), true);
    guard.finish(guard.enter(), false);
    guard.finish(guard.enter(), true);
    guard.finish(guard.enter(), true);
    assertThrows(
        com.example.server.service.InferenceBlocked.class, () -> guard.finish(guard.enter(), true));
    guard.finish(false, false);
    assertThrows(com.example.server.service.InferenceBlocked.class, guard::enter);
  }

  @Test
  void gatewayCircuitSkipsLocalRetry(@TempDir Path temp) throws Exception {
    var attempts = new java.util.concurrent.atomic.AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        e -> {
          attempts.incrementAndGet();
          e.getRequestBody().readAllBytes();
          e.getResponseHeaders().add("X-VidMind-Circuit", "cuda");
          e.sendResponseHeaders(503, -1);
          e.close();
        });
    server.start();
    try {
      var url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
      var asr = new AsrClient("local", url, "test", 2, 0L);
      var audio = Files.write(temp.resolve("fixture.mp3"), new byte[] {1, 2, 3});
      var blocked =
          assertThrows(
              com.example.server.service.InferenceBlocked.class,
              () -> asr.transcribe(audio.toString()).text());
      assertEquals(com.example.server.dto.TaskStage.MODEL_GPU, blocked.stage());
      assertEquals(1, attempts.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void asrSupportsDashScopeChatCompletionsAudioPayloadAndSilentSegments(@TempDir Path temp)
      throws Exception {
    AtomicReference<String> capturedBody = new AtomicReference<>();
    AtomicReference<String> responseText =
        new AtomicReference<>("{\"choices\":[{\"message\":{\"content\":\"测试语音内容\"}}]}");
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/compatible-mode/v1/chat/completions",
        exchange -> {
          capturedBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          byte[] bytes = responseText.get().getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    try {
      Path audio = temp.resolve("audio_000.mp3");
      Files.write(audio, new byte[] {1, 2, 3, 4});
      String url =
          "http://127.0.0.1:"
              + server.getAddress().getPort()
              + "/compatible-mode/v1/chat/completions";
      AsrClient asr = new AsrClient("dummy-test-key", url, "qwen3-asr-flash");

      assertEquals("测试语音内容", asr.transcribe(audio.toString()).text());
      var req = JSON.parseObject(capturedBody.get());
      assertEquals("qwen3-asr-flash", req.getString("model"));
      String dataUri =
          req.getJSONArray("messages")
              .getJSONObject(0)
              .getJSONArray("content")
              .getJSONObject(0)
              .getJSONObject("input_audio")
              .getString("data");
      assertTrue(dataUri.startsWith("data:audio/mp3;base64,"));
      responseText.set(
          "{\"choices\":[{\"message\":{\"content\":\"末句\"}}],\"segments\":[{\"text\":\"末句\",\"startMs\":30000,\"endMs\":36000}]}");
      assertEquals(30000, asr.transcribe(audio.toString()).segments().getFirst().startMs());

      responseText.set("{\"choices\":[{\"message\":{\"content\":\"\"}}]}");
      assertEquals("", asr.transcribe(audio.toString()).text());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void ocrUsesCloudVisionModelAndNormalizesEmptyReply(@TempDir Path temp) throws Exception {
    AtomicReference<String> capturedBody = new AtomicReference<>();
    AtomicReference<String> replyContent = new AtomicReference<>("前序遍历：根 -> 左 -> 右");
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/compatible-mode/v1/chat/completions",
        exchange -> {
          capturedBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          String json =
              "{\"choices\":[{\"message\":{\"content\":\"" + replyContent.get() + "\"}}]}";
          byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    try {
      Path img = temp.resolve("frame_000001.jpg");
      Files.write(img, new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});
      String url =
          "http://127.0.0.1:"
              + server.getAddress().getPort()
              + "/compatible-mode/v1/chat/completions";
      VisionClient ocr = new VisionClient("dummy-test-key", url, "qwen3.7-flash", 3, null);

      assertEquals("前序遍历：根 -> 左 -> 右", ocr.extractText(img.toFile()));
      var req = JSON.parseObject(capturedBody.get());
      assertEquals("qwen3.7-flash", req.getString("model"));
      String imgUri =
          req.getJSONArray("messages")
              .getJSONObject(0)
              .getJSONArray("content")
              .getJSONObject(0)
              .getJSONObject("image_url")
              .getString("url");
      assertTrue(imgUri.startsWith("data:image/jpeg;base64,"));

      assertFalse(req.getBooleanValue("enable_thinking", true));
      assertEquals(2048, req.getIntValue("max_tokens"));
      assertTrue(capturedBody.get().contains("逐行"));
      replyContent.set("节点 A 指向 B");
      assertEquals("节点 A 指向 B", ocr.inspect(img.toFile(), "箭头方向？"));
      var inspection = JSON.parseObject(capturedBody.get());
      assertEquals("qwen3.7-flash", inspection.getString("model"));
      assertFalse(inspection.getBooleanValue("enable_thinking", true));
      assertEquals(1024, inspection.getIntValue("max_tokens"));
      assertTrue(capturedBody.get().contains("箭头方向？"));
      replyContent.set("<NO_TEXT>");
      assertEquals("", ocr.extractText(img.toFile()));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void visionClientSupportsDeepSeekDefaultAndQwenToggle(@TempDir Path temp) throws Exception {
    var dsDefault =
        VisionClient.resolveEndpoint(
            "deepseek",
            "",
            "",
            "",
            "ds-key",
            "https://api.deepseek.com/v1/",
            "deepseek-flash",
            "qwen-key",
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "qwen3.7-flash");
    assertEquals("deepseek", dsDefault.provider());
    assertEquals("ds-key", dsDefault.apiKey());
    assertEquals("https://api.deepseek.com/v1/chat/completions", dsDefault.url());
    assertEquals("deepseek-flash", dsDefault.model());

    var qwenToggle =
        VisionClient.resolveEndpoint(
            "qwen",
            "",
            "",
            "",
            "ds-key",
            "https://api.deepseek.com/v1",
            "deepseek-flash",
            "qwen-key",
            "https://dashscope.aliyuncs.com/compatible-mode/v1/",
            "qwen3.7-flash");
    assertEquals("qwen", qwenToggle.provider());
    assertEquals("qwen-key", qwenToggle.apiKey());
    assertEquals(
        "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions", qwenToggle.url());
    assertEquals("qwen3.7-flash", qwenToggle.model());

    var bailianAlias =
        VisionClient.resolveEndpoint(
            "bailian",
            "custom-key",
            "https://custom.endpoint/v1/chat/completions",
            "qwen-custom",
            "ds-key",
            "https://api.deepseek.com/v1",
            "deepseek-flash",
            "qwen-key",
            "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "qwen3.7-flash");
    assertEquals("qwen", bailianAlias.provider());
    assertEquals("custom-key", bailianAlias.apiKey());
    assertEquals("https://custom.endpoint/v1/chat/completions", bailianAlias.url());
    assertEquals("qwen-custom", bailianAlias.model());

    assertThrows(
        IllegalArgumentException.class,
        () ->
            VisionClient.resolveEndpoint(
                "invalid-provider",
                "",
                "",
                "",
                "ds-key",
                "https://api.deepseek.com/v1",
                "deepseek-flash",
                "qwen-key",
                "https://dashscope.aliyuncs.com/compatible-mode/v1",
                "qwen3.7-flash"));

    AtomicReference<String> capturedBody = new AtomicReference<>();
    AtomicReference<String> replyContent = new AtomicReference<>("def hello(): pass");
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          capturedBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          String json =
              "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\""
                  + replyContent.get()
                  + "\"}}]}";
          byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    try {
      Path img = temp.resolve("frame_ds.jpg");
      Files.write(img, new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});
      String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
      VisionClient dsVision =
          new VisionClient(
              "deepseek",
              "",
              "",
              "",
              "ds-test-key",
              base,
              "deepseek-flash",
              "qwen-test-key",
              "https://dashscope.aliyuncs.com/compatible-mode/v1",
              "qwen3.7-flash",
              false,
              3,
              null);
      VisionClient qwenVision =
          new VisionClient(
              "qwen",
              "",
              "",
              "",
              "ds-test-key",
              base,
              "deepseek-flash",
              "qwen-test-key",
              "https://dashscope.aliyuncs.com/compatible-mode/v1",
              "qwen3.7-flash",
              false,
              3,
              null);
      assertNotEquals(dsVision.schemaKey(), qwenVision.schemaKey());
      var gateway =
          new VisionClient(
              "openai",
              "test-key",
              base + "/chat/completions",
              "gateway/flash",
              "",
              "",
              "",
              "",
              "",
              "",
              true,
              3,
              null);
      gateway.extractText(img.toFile());
      var gatewayPayload = JSON.parseObject(capturedBody.get());
      assertEquals("disabled", gatewayPayload.getJSONObject("thinking").getString("type"));
      assertNull(gatewayPayload.get("reasoning_effort"));
      gateway.inspect(img.toFile(), "描述画面");
      assertEquals(
          "disabled",
          JSON.parseObject(capturedBody.get()).getJSONObject("thinking").getString("type"));

      assertEquals("def hello(): pass", dsVision.extractText(img.toFile()));
      var ocrReq = JSON.parseObject(capturedBody.get());
      assertEquals("deepseek-flash", ocrReq.getString("model"));
      assertNull(ocrReq.get("enable_thinking"));
      assertEquals("disabled", ocrReq.getJSONObject("thinking").getString("type"));
      assertEquals(2048, ocrReq.getIntValue("max_tokens"));

      replyContent.set("这是一个函数定义");
      assertEquals("这是一个函数定义", dsVision.inspect(img.toFile(), "代码写了什么？"));
      var inspectReq = JSON.parseObject(capturedBody.get());
      assertEquals("deepseek-flash", inspectReq.getString("model"));
      assertNull(inspectReq.get("enable_thinking"));
      assertEquals("disabled", inspectReq.getJSONObject("thinking").getString("type"));
      assertEquals(1024, inspectReq.getIntValue("max_tokens"));

      replyContent.set("<NO_TEXT>");
      assertEquals("", dsVision.extractText(img.toFile()));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void visionClientRetriesOnLengthTruncationWithHigherTemperature(@TempDir Path temp)
      throws Exception {
    var attempts = new java.util.concurrent.atomic.AtomicInteger();
    var capturedTemps = new java.util.ArrayList<Double>();
    var limits = new java.util.ArrayList<Integer>();
    var capturedPrompts = new java.util.ArrayList<String>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          var body =
              JSON.parseObject(
                  new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          capturedTemps.add(body.getDoubleValue("temperature"));
          limits.add(body.getIntValue("max_tokens"));
          capturedPrompts.add(
              body.getJSONArray("messages")
                  .getJSONObject(0)
                  .getJSONArray("content")
                  .getJSONObject(1)
                  .getString("text"));
          int call = attempts.incrementAndGet();
          String json =
              call == 1
                  ? "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"重复重复重复\"}}]}"
                  : "{\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"真实画面文字\"}}]}";
          byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    try {
      Path img = temp.resolve("frame_loop.jpg");
      Files.write(img, new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF});
      String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
      VisionClient client = new VisionClient("ds-key", url, "deepseek-flash", 3, null);
      assertEquals("真实画面文字", client.extractText(img.toFile()));
      assertEquals(2, attempts.get());
      assertEquals(0.1, capturedTemps.get(0), 1e-6);
      assertEquals(0.3, capturedTemps.get(1), 1e-6);
      assertTrue(capturedPrompts.get(1).contains("不要重复输出"));
      assertFalse(capturedPrompts.get(0).contains("日志只取"));
      assertTrue(capturedPrompts.get(1).contains("日志只取"));
      assertEquals("真实画面文字", client.recoverFrame(img.toFile()));
      assertEquals(capturedPrompts.get(1), capturedPrompts.get(2));
      assertEquals(java.util.List.of(2048, 4096, 4096), limits);
    } finally {
      server.stop(0);
    }
  }

  @Test
  void bailianReportsVisionAndRerankUsageSeparately() {
    var telemetry = org.mockito.Mockito.mock(com.example.server.service.AgentTelemetry.class);
    BailianUsage.record(
        telemetry,
        "inspect",
        "qwen3.7-flash",
        JSON.parseObject("{'prompt_tokens':1000,'completion_tokens':500}"));
    BailianUsage.record(
        telemetry, "rerank", "qwen3.7-text-rerank", JSON.parseObject("{'total_tokens':12000}"));
    org.mockito.Mockito.verify(telemetry).incrementCurrent("inspectEstimatedNanoCny", 600000L);
    org.mockito.Mockito.verify(telemetry).incrementCurrent("rerankEstimatedNanoCny", 6000000L);
    assertEquals(32769L * 600L, BailianUsage.estimateNanoYuan("qwen3.7-flash", 32769, 0));
    assertEquals(-1L, BailianUsage.estimateNanoYuan("unknown", 1000, 50));
  }

  @Test
  void embeddingUsesDedicatedProviderEndpoint() throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/compatible-mode/v1/embeddings",
        exchange -> {
          byte[] bytes =
              "{\"data\":[{\"embedding\":[0.25,0.75]}]}".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    try {
      String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/compatible-mode/v1";
      EmbeddingUtils emb = new EmbeddingUtils("dummy-test-key", base, "text-embedding-v4");
      assertEquals(List.of(0.25, 0.75), emb.embed("二叉树遍历"));
    } finally {
      server.stop(0);
    }
  }

  @Test
  void asrRetriesOn429WithRetryAfterAndBoundsGlobalConcurrency(@TempDir Path temp)
      throws Exception {
    var attempts = new java.util.concurrent.atomic.AtomicInteger();
    var active = new java.util.concurrent.atomic.AtomicInteger();
    var maxActive = new java.util.concurrent.atomic.AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/retry/chat/completions",
        exchange -> {
          int call = attempts.incrementAndGet();
          if (call <= 2) {
            exchange.getResponseHeaders().add("Retry-After", "0");
            exchange.sendResponseHeaders(429, -1);
            exchange.close();
            return;
          }
          byte[] bytes =
              "{\"choices\":[{\"message\":{\"content\":\"限流恢复成功\"}}]}"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.createContext(
        "/slow/chat/completions",
        exchange -> {
          int cur = active.incrementAndGet();
          maxActive.accumulateAndGet(cur, Math::max);
          try {
            Thread.sleep(70);
          } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
          } finally {
            active.decrementAndGet();
          }
          byte[] bytes =
              "{\"choices\":[{\"message\":{\"content\":\"ok\"}}] }"
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
    server.start();
    try {
      Path audio = temp.resolve("audio_001.mp3");
      Files.write(audio, new byte[] {1, 2, 3});
      String retryUrl =
          "http://127.0.0.1:" + server.getAddress().getPort() + "/retry/chat/completions";
      AsrClient retryAsr = new AsrClient("k", retryUrl, "qwen3-asr-flash", 2, 0L);
      assertEquals("限流恢复成功", retryAsr.transcribe(audio.toString()).text());
      assertEquals(3, attempts.get());
      assertEquals(2000L, GatewayAvailability.retryAfterMillis("2"));
      assertEquals(0L, GatewayAvailability.retryAfterMillis("not-a-date"));

      String slowUrl =
          "http://127.0.0.1:" + server.getAddress().getPort() + "/slow/chat/completions";
      AsrClient boundedAsr = new AsrClient("k", slowUrl, "qwen3-asr-flash", 2, 0L);
      try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
        var futures = new java.util.ArrayList<java.util.concurrent.Future<String>>();
        for (int i = 0; i < 6; i++) {
          futures.add(pool.submit(() -> boundedAsr.transcribe(audio.toString()).text()));
        }
        for (var f : futures) assertEquals("ok", f.get());
      }
      assertTrue(maxActive.get() <= 2, "global ASR semaphore exceeded cap: " + maxActive.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void embeddingRetriesTransient429AndFailsFastOn400() throws IOException {
    var retryAttempts = new java.util.concurrent.atomic.AtomicInteger();
    var badRequestAttempts = new java.util.concurrent.atomic.AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/retry/embeddings",
        exchange -> {
          int call = retryAttempts.incrementAndGet();
          if (call <= 2) {
            exchange.getResponseHeaders().add("Retry-After", "0");
            exchange.sendResponseHeaders(429, -1);
            exchange.close();
            return;
          }
          byte[] bytes = "{\"data\":[{\"embedding\":[0.5,0.5]}]}".getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.createContext(
        "/bad/embeddings",
        exchange -> {
          badRequestAttempts.incrementAndGet();
          exchange.sendResponseHeaders(400, -1);
          exchange.close();
        });
    server.start();
    try {
      String retryBase = "http://127.0.0.1:" + server.getAddress().getPort() + "/retry";
      EmbeddingUtils retryEmb = new EmbeddingUtils("k", retryBase, "text-embedding-v4", 2, 0L);
      assertEquals(List.of(0.5, 0.5), retryEmb.embed("测试重试"));
      assertEquals(3, retryAttempts.get());

      String badBase = "http://127.0.0.1:" + server.getAddress().getPort() + "/bad";
      EmbeddingUtils badEmb = new EmbeddingUtils("k", badBase, "text-embedding-v4", 2, 0L);
      assertThrows(IllegalArgumentException.class, () -> badEmb.embed("非法参数"));
      assertEquals(1, badRequestAttempts.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void rerankerParsesScoresAndFallsBackGracefullyWhenDisabledOrUnavailable() throws IOException {
    AtomicReference<String> capturedBody = new AtomicReference<>();
    AtomicReference<String> capturedAuth = new AtomicReference<>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/api/v1/services/rerank/text-rerank/text-rerank",
        exchange -> {
          capturedBody.set(
              new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
          byte[] bytes =
              """
              {"usage":{"total_tokens":34},"output":{"results":[
                {"index":1,"relevance_score":0.9994},
                {"index":0,"relevance_score":0.0003}
              ]}}
              """
                  .getBytes(StandardCharsets.UTF_8);
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    var failureCount = new java.util.concurrent.atomic.AtomicInteger();
    server.createContext(
        "/api/v1/services/rerank/text-rerank/text-rerank-fail",
        exchange -> {
          failureCount.incrementAndGet();
          exchange.getRequestBody().readAllBytes();
          exchange.sendResponseHeaders(503, -1);
          exchange.close();
        });
    server.start();
    try {
      RerankerUtils disabled = new RerankerUtils("", "", "qwen3.7-text-rerank");
      assertFalse(disabled.isEnabled());
      assertTrue(disabled.rerank("query", List.of("a", "b")).isEmpty());

      String okUrl =
          "http://127.0.0.1:"
              + server.getAddress().getPort()
              + "/api/v1/services/rerank/text-rerank/text-rerank";
      RerankerUtils reranker = new RerankerUtils(okUrl, "fixture", "qwen3.7-text-rerank");
      assertTrue(reranker.isEnabled());
      var scores =
          reranker.rerank(
              "为什么要除以根号 dk？", List.of("变形金刚电影", "sqrt(d_k) prevents vanishing gradients"));
      assertEquals(0.0003, scores.get(0), 1e-6);
      assertEquals(0.9994, scores.get(1), 1e-6);
      assertEquals("Bearer fixture", capturedAuth.get());
      var req = JSON.parseObject(capturedBody.get());
      assertEquals("qwen3.7-text-rerank", req.getString("model"));
      assertEquals(2, req.getJSONObject("input").getJSONArray("documents").size());
      assertEquals(2, req.getJSONObject("parameters").getIntValue("top_n"));
      assertFalse(req.getJSONObject("parameters").getBooleanValue("return_documents", true));

      String failUrl =
          "http://127.0.0.1:"
              + server.getAddress().getPort()
              + "/api/v1/services/rerank/text-rerank/text-rerank-fail";
      RerankerUtils failing = new RerankerUtils(failUrl, "tok", "qwen3.7-text-rerank");
      for (int i = 0; i < 5; i++) assertTrue(failing.rerank("query", List.of("a", "b")).isEmpty());
      assertEquals(3, failureCount.get());
    } finally {
      server.stop(0);
    }
  }
}
