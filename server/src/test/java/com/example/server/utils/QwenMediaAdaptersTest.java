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
}
