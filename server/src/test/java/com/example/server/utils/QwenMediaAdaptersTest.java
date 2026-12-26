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
      AliyunAsrUtils asr = new AliyunAsrUtils("dummy-test-key", url, "qwen3-asr-flash");

      assertEquals("测试语音内容", asr.audioToText(audio.toString()));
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

      responseText.set("{\"choices\":[{\"message\":{\"content\":\"\"}}]}");
      assertEquals("", asr.audioToText(audio.toString()));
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
      OcrUtils ocr = new OcrUtils("tesseract", "dummy-test-key", url, "qwen-vl-ocr", null);

      assertEquals("前序遍历：根 -> 左 -> 右", ocr.recognize(img.toFile()));
      var req = JSON.parseObject(capturedBody.get());
      assertEquals("qwen-vl-ocr", req.getString("model"));
      String imgUri =
          req.getJSONArray("messages")
              .getJSONObject(0)
              .getJSONArray("content")
              .getJSONObject(0)
              .getJSONObject("image_url")
              .getString("url");
      assertTrue(imgUri.startsWith("data:image/jpeg;base64,"));

      replyContent.set("EMPTY");
      assertEquals("", ocr.recognize(img.toFile()));
    } finally {
      server.stop(0);
    }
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
      AliyunAsrUtils retryAsr = new AliyunAsrUtils("k", retryUrl, "qwen3-asr-flash", 2, 0L);
      assertEquals("限流恢复成功", retryAsr.audioToText(audio.toString()));
      assertEquals(3, attempts.get());
      assertEquals(2000L, AliyunAsrUtils.retryAfterMillis("2"));
      assertEquals(0L, AliyunAsrUtils.retryAfterMillis("not-a-date"));

      String slowUrl =
          "http://127.0.0.1:" + server.getAddress().getPort() + "/slow/chat/completions";
      AliyunAsrUtils boundedAsr = new AliyunAsrUtils("k", slowUrl, "qwen3-asr-flash", 2, 0L);
      try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
        var futures = new java.util.ArrayList<java.util.concurrent.Future<String>>();
        for (int i = 0; i < 6; i++) {
          futures.add(pool.submit(() -> boundedAsr.audioToText(audio.toString())));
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
}
