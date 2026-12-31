package com.example.server.media.audio;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.service.AgentTelemetry;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AsrConfigurationTest {
  @Test
  void selectsCloudOrLocalPerSegment(@TempDir Path dir) throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var paid = new AtomicInteger();
    var offline = new AtomicInteger();
    server.createContext(
        "/cloud/audio/transcriptions",
        e -> {
          e.getRequestBody().readAllBytes();
          if (!"Bearer cloud-key".equals(e.getRequestHeaders().getFirst("Authorization"))) {
            e.sendResponseHeaders(401, -1);
          } else if (paid.incrementAndGet() == 1) {
            byte[] body =
                "{\"text\":\"paid\",\"segments\":[{\"start\":0.125,\"end\":1.5,\"text\":\"paid\"}]}"
                    .getBytes();
            e.sendResponseHeaders(200, body.length);
            e.getResponseBody().write(body);
          } else e.sendResponseHeaders(429, -1);
          e.close();
        });
    server.createContext(
        "/local",
        e -> {
          offline.incrementAndGet();
          e.getRequestBody().readAllBytes();
          byte[] body = "{\"text\":\"local\"}".getBytes();
          e.sendResponseHeaders(200, body.length);
          e.getResponseBody().write(body);
          e.close();
        });
    server.start();
    try {
      String audio = Files.writeString(dir.resolve("a.mp3"), "sample").toString();
      String base = "http://127.0.0.1:" + server.getAddress().getPort();
      var config = new AsrConfiguration();
      var t = mock(AgentTelemetry.class);
      var model =
          config.speechModel(
              "auto",
              base + "/local",
              "local",
              "asr",
              base + "/cloud/audio/transcriptions",
              "cloud-key",
              "remote",
              2,
              t);
      assertEquals(125, model.transcribe(audio).segments().getFirst().startMs());
      assertEquals("local", model.transcribe(audio).text());
      assertEquals("local", model.transcribe(audio).text());
      assertEquals(2, paid.get());
      assertEquals(2, offline.get());
      assertEquals(
          "local",
          config
              .speechModel("auto", base + "/local", "local", "asr", "", "", "", 2, t)
              .transcribe(audio)
              .text());
      assertEquals(
          "local",
          config
              .speechModel(
                  "local", base + "/local", "local", "asr", base + "/cloud", "key", "model", 2, t)
              .transcribe(audio)
              .text());
      assertThrows(
          IllegalArgumentException.class,
          () -> config.speechModel("cloud", base + "/local", "local", "asr", "", "", "", 2, t));
      var forced =
          config.speechModel(
              "cloud",
              base + "/local",
              "local",
              "asr",
              base + "/cloud/audio/transcriptions",
              "bad",
              "remote",
              2,
              t);
      assertThrows(IllegalArgumentException.class, () -> forced.transcribe(audio));
      assertEquals(4, offline.get());
    } finally {
      server.stop(0);
    }
  }

  @Test
  void cancellationIsNotAnOutage() {
    SpeechModel local = mock(SpeechModel.class);
    var model =
        AsrConfiguration.fallback(
            p -> {
              throw new java.util.concurrent.CancellationException();
            },
            local,
            mock(AgentTelemetry.class));
    assertThrows(java.util.concurrent.CancellationException.class, () -> model.transcribe("a"));
    verifyNoInteractions(local);
  }
}
