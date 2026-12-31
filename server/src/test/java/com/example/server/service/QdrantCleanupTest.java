package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class QdrantCleanupTest {
  @Test
  void cleanupOnlyIgnoresTheAbsentTargetCollection() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var code = new AtomicInteger(404);
    server.createContext(
        "/collections/qa/points/delete",
        exchange -> {
          byte[] body =
              "Not found: Collection `qa` doesn't exist!".getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(code.get(), body.length);
          try (var out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    server.start();
    try {
      String url = "http://127.0.0.1:" + server.getAddress().getPort();
      var store = new QdrantVectorStore(true, url, "", "qa");
      assertDoesNotThrow(() -> store.deleteMedia(1L));
      assertThrows(
          IllegalStateException.class,
          () -> new QdrantVectorStore(true, url, "", "other").deleteMedia(1L));
      code.set(503);
      assertThrows(IllegalStateException.class, () -> store.deleteMedia(1L));
    } finally {
      server.stop(0);
    }
  }
}
