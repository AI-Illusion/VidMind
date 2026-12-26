package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.dto.CrossVideoHit;
import com.example.server.dto.KnowledgeAskResponse;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoRetrievalIntent;
import com.example.server.entity.MediaFile;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class CrossVideoKnowledgeServiceTest {

  @Test
  void retrievesAcrossMultipleOwnedVideosUsingQdrantAndSynthesizesCitedAnswer() {
    MediaService mediaService = mock(MediaService.class);
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    LongVideoContextService longVideo = mock(LongVideoContextService.class);
    QdrantVectorStore qdrant = mock(QdrantVectorStore.class);
    EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
    DeepSeekUtils llm = mock(DeepSeekUtils.class);

    MediaFile v1 = media(10L, "Attention_EN.mp4");
    MediaFile v2 = media(20L, "Transformer_ZH.mp4");
    when(mediaService.listByUser(5L)).thenReturn(List.of(v1, v2));

    VideoContext.VideoSegment s1 =
        new VideoContext.VideoSegment(
            60_000L,
            120_000L,
            "Scaled dot-product attention divides by sqrt(d_k).",
            List.of("Attention(Q,K,V) = softmax(QK^T / sqrt(d_k))V"),
            List.of());
    VideoContext.VideoSegment s2 =
        new VideoContext.VideoSegment(
            180_000L,
            240_000L,
            "多头注意力把维度拆分到八个头，最后拼接并做线性投影。",
            List.of("MultiHead(Q,K,V) = Concat(head_1..head_8)W^O"),
            List.of());

    when(checkpoints.loadChunks(10L))
        .thenReturn(
            List.of(
                new VideoChunk(
                    0,
                    300_000L,
                    "Scaled dot-product attention",
                    List.of("softmax", "d_k"),
                    List.of(s1),
                    List.of(0.9, 0.1))));
    when(checkpoints.loadChunks(20L))
        .thenReturn(
            List.of(
                new VideoChunk(
                    0,
                    300_000L,
                    "多头注意力机制详解",
                    List.of("多头注意力", "Concat"),
                    List.of(s2),
                    List.of(0.85, 0.15))));

    when(llm.planRetrieval("对比两个视频里的注意力机制公式"))
        .thenReturn(
            new VideoRetrievalIntent(
                "attention mechanism formula multi-head",
                List.of("attention", "多头注意力", "softmax"),
                List.of("Attention", "MultiHead")));
    when(embeddings.embed("attention mechanism formula multi-head")).thenReturn(List.of(0.9, 0.1));
    when(qdrant.searchAcrossMedia(eq(List.of(10L, 20L)), eq(List.of(0.9, 0.1)), anyInt()))
        .thenReturn(
            List.of(
                new QdrantVectorStore.MultiMediaVectorHit(10L, 0, 300_000L, 0.91),
                new QdrantVectorStore.MultiMediaVectorHit(20L, 0, 300_000L, 0.88)));
    when(llm.answerCrossVideo(eq("对比两个视频里的注意力机制公式"), anyString(), any()))
        .thenReturn("综合对比结果：[Attention_EN.mp4 · 01:00] 与 [Transformer_ZH.mp4 · 03:00]。");

    var service =
        new CrossVideoKnowledgeService(
            mediaService, checkpoints, longVideo, qdrant, embeddings, llm);
    KnowledgeAskResponse response = service.ask(5L, "对比两个视频里的注意力机制公式", null);

    assertEquals(2, response.searchedVideos());
    assertEquals(2, response.indexedVideos());
    assertEquals(2, response.qdrantHits());
    assertEquals(2, response.hits().size());
    assertTrue(
        response.hits().stream()
            .map(CrossVideoHit::mediaId)
            .toList()
            .containsAll(List.of(10L, 20L)));
    assertTrue(response.answer().contains("Attention_EN.mp4"));

    ArgumentCaptor<String> evidenceCaptor = ArgumentCaptor.forClass(String.class);
    verify(llm).answerCrossVideo(eq("对比两个视频里的注意力机制公式"), evidenceCaptor.capture(), any());
    assertTrue(evidenceCaptor.getValue().contains("Attention_EN.mp4 | 01:00-02:00"));
    assertTrue(evidenceCaptor.getValue().contains("Transformer_ZH.mp4 | 03:00-04:00"));
  }

  @Test
  void rejectsUnownedMediaIdsBeforeTouchingVectorStoreOrModel() {
    MediaService mediaService = mock(MediaService.class);
    QdrantVectorStore qdrant = mock(QdrantVectorStore.class);
    EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
    DeepSeekUtils llm = mock(DeepSeekUtils.class);
    when(mediaService.requireOwnedMetadata(99L, 5L)).thenThrow(new SecurityException("无权访问该文件"));

    var service =
        new CrossVideoKnowledgeService(
            mediaService,
            mock(AgentCheckpointService.class),
            mock(LongVideoContextService.class),
            qdrant,
            embeddings,
            llm);

    assertThrows(SecurityException.class, () -> service.ask(5L, "任意问题", List.of(99L)));
    verifyNoInteractions(qdrant, embeddings, llm);
  }

  @Test
  void fallsBackToLocalCosineAndBuildsMissingChunksForShortVideosWhenQdrantFails() {
    MediaService mediaService = mock(MediaService.class);
    AgentCheckpointService checkpoints = mock(AgentCheckpointService.class);
    LongVideoContextService longVideo = mock(LongVideoContextService.class);
    QdrantVectorStore qdrant = mock(QdrantVectorStore.class);
    EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
    DeepSeekUtils llm = mock(DeepSeekUtils.class);

    MediaFile shortVideo = media(3L, "ShortClip.mp4");
    when(mediaService.requireOwnedMetadata(3L, 5L)).thenReturn(shortVideo);
    VideoContext.VideoSegment seg =
        new VideoContext.VideoSegment(0, 60_000L, "Redis 令牌桶限流保护后端接口", List.of(), List.of());
    VideoContext ctx = new VideoContext("short.mp4", "", List.of(seg));
    when(checkpoints.loadChunks(3L)).thenReturn(null);
    when(checkpoints.loadContext(3L)).thenReturn(ctx);
    when(longVideo.ensureChunks(3L, ctx))
        .thenReturn(
            List.of(
                new VideoChunk(
                    0,
                    300_000L,
                    "Redis 限流",
                    List.of("Redis", "令牌桶"),
                    List.of(seg),
                    List.of(1.0, 0.0))));
    when(llm.planRetrieval("Redis 令牌桶")).thenThrow(new IllegalStateException("intent offline"));
    when(embeddings.embed("Redis 令牌桶")).thenReturn(List.of(1.0, 0.0));
    when(qdrant.searchAcrossMedia(anyList(), anyList(), anyInt()))
        .thenThrow(new IllegalStateException("qdrant down"));

    var service =
        new CrossVideoKnowledgeService(
            mediaService, checkpoints, longVideo, qdrant, embeddings, llm);
    List<CrossVideoHit> hits = service.search(5L, "Redis 令牌桶", List.of(3L));

    assertEquals(1, hits.size());
    assertEquals(3L, hits.get(0).mediaId());
    assertEquals("ShortClip.mp4", hits.get(0).filename());
    assertTrue(hits.get(0).score() > 0.5);
    verify(longVideo).ensureChunks(3L, ctx);
  }

  @Test
  void qdrantSearchAcrossMediaSendsMatchAnyFilterAndParsesMediaIdPayload() throws Exception {
    AtomicReference<String> capturedQueryBody = new AtomicReference<>();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/collections/video_chunks",
        exchange -> {
          String path = exchange.getRequestURI().getPath();
          byte[] response;
          if ("GET".equals(exchange.getRequestMethod())
              && path.equals("/collections/video_chunks")) {
            response =
                "{\"result\":{\"config\":{\"params\":{\"vectors\":{\"size\":2,\"distance\":\"Cosine\"}}}}}"
                    .getBytes(StandardCharsets.UTF_8);
          } else if ("POST".equals(exchange.getRequestMethod())
              && path.equals("/collections/video_chunks/points/query")) {
            capturedQueryBody.set(
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            response =
                """
                {"result":{"points":[
                  {"id":"1","score":0.93,"payload":{"mediaId":10,"startMs":0,"endMs":300000}},
                  {"id":"2","score":0.84,"payload":{"mediaId":20,"startMs":300000,"endMs":600000}}
                ]}}
                """
                    .getBytes(StandardCharsets.UTF_8);
          } else {
            response = "{}".getBytes(StandardCharsets.UTF_8);
          }
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(200, response.length);
          exchange.getResponseBody().write(response);
          exchange.close();
        });
    server.start();
    try {
      String url = "http://127.0.0.1:" + server.getAddress().getPort();
      QdrantVectorStore store = new QdrantVectorStore(true, url, "test-key", "video_chunks");
      List<QdrantVectorStore.MultiMediaVectorHit> hits =
          store.searchAcrossMedia(List.of(10L, 20L, 10L), List.of(0.6, 0.8), 5);

      assertEquals(2, hits.size());
      assertEquals(10L, hits.get(0).mediaId());
      assertEquals(0.93, hits.get(0).score(), 1e-6);
      assertEquals(20L, hits.get(1).mediaId());
      assertEquals(300_000L, hits.get(1).startMs());

      JSONObject sent = JSON.parseObject(capturedQueryBody.get());
      JSONObject cond = sent.getJSONObject("filter").getJSONArray("must").getJSONObject(0);
      assertEquals("mediaId", cond.getString("key"));
      assertEquals(List.of(10, 20), cond.getJSONObject("match").getList("any", Integer.class));
    } finally {
      server.stop(0);
    }
  }

  private MediaFile media(Long id, String filename) {
    MediaFile file = new MediaFile();
    file.setId(id);
    file.setFilename(filename);
    file.setUserId(5L);
    return file;
  }
}
