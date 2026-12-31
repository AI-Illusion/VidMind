package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.dto.VideoRetrievalIntent;
import com.example.server.service.HybridRanking.ScoredSegment;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import com.example.server.utils.RerankerUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/** 查询感知的视频证据检索：语义召回负责“说了什么”，OCR 通道负责“画面写了什么”。 */
@Service
public class VideoEvidenceRetrievalService {

  private static final int TOP_K = 3;
  private static final int MAX_USER_HITS = 8;
  private static final int MAX_RERANK_CANDIDATES = 16;

  private final DeepSeekUtils deepSeekUtils;
  private final EmbeddingUtils embeddingUtils;
  private final QdrantVectorStore vectorStore;
  private final AgentTelemetry telemetry;
  private final VectorRepair repair;
  private final RerankerUtils rerankerUtils;

  public VideoEvidenceRetrievalService(
      VectorRepair repair,
      DeepSeekUtils deepSeekUtils,
      EmbeddingUtils embeddingUtils,
      QdrantVectorStore vectorStore,
      AgentTelemetry telemetry) {
    this(repair, deepSeekUtils, embeddingUtils, vectorStore, telemetry, null);
  }

  @Autowired
  public VideoEvidenceRetrievalService(
      VectorRepair repair,
      DeepSeekUtils deepSeekUtils,
      EmbeddingUtils embeddingUtils,
      QdrantVectorStore vectorStore,
      AgentTelemetry telemetry,
      RerankerUtils rerankerUtils) {
    this.repair = repair;
    this.deepSeekUtils = deepSeekUtils;
    this.embeddingUtils = embeddingUtils;
    this.vectorStore = vectorStore;
    this.telemetry = telemetry;
    this.rerankerUtils = rerankerUtils;
  }

  public List<VideoEvidenceHit> search(Long mediaId, String query, List<VideoChunk> chunks) {
    return rank(mediaId, query, retrievalIntent(query), chunks).stream()
        .filter(s -> s.score() > 0.05 || s.transcriptScore() > 0 || s.visualScore() > 0)
        .limit(MAX_USER_HITS)
        .map(segment -> segment.hit(""))
        .toList();
  }

  /** Agent 工具直连检索：query 已由主模型生成，跳过二次 LLM 检索规划，直接走向量 + BM25 + OCR 融合排序。 */
  public List<VideoEvidenceHit> searchDirect(Long mediaId, String query, List<VideoChunk> chunks) {
    return rank(mediaId, query, directIntent(query), chunks).stream()
        .filter(s -> s.score() > 0.05 || s.transcriptScore() > 0 || s.visualScore() > 0)
        .map(segment -> segment.hit(query))
        .toList();
  }

  public List<VideoEvidenceHit> coverage(Long id, String query, List<VideoChunk> chunks) {
    return rank(id, query, directIntent(query), chunks, true).stream()
        .map(segment -> segment.hit(query))
        .toList();
  }

  private List<ScoredSegment> rank(
      Long id, String query, VideoRetrievalIntent intent, List<VideoChunk> chunks) {
    return rank(id, query, intent, chunks, false);
  }

  private List<ScoredSegment> rank(
      Long mediaId,
      String rawQuery,
      VideoRetrievalIntent intent,
      List<VideoChunk> chunks,
      boolean wide) {
    List<Double> queryEmbedding = embed(intent.semanticQuery());
    Map<String, Double> vectorScores = vectorScores(mediaId, queryEmbedding);

    var scores =
        HybridRanking.rank(
            chunks,
            c -> c,
            c ->
                HybridRanking.denseScore(
                    vectorScores.get(chunkKey(c)), queryEmbedding, c.embedding()),
            intent);
    List<ScoredChunk> rankedChunks =
        chunks.stream()
            .map(chunk -> new ScoredChunk(chunk, scores.getOrDefault(chunk, 0.0)))
            .sorted(Comparator.comparingDouble(ScoredChunk::score).reversed())
            .limit(
                wide ? chunks.size() : Math.max(TOP_K, (int) Math.ceil(Math.sqrt(chunks.size()))))
            .toList();
    if (!rankedChunks.isEmpty()) {
      telemetry.valueCurrent("retrievalTopScore", rankedChunks.get(0).score());
      telemetry.incrementCurrent("retrievalChunks", rankedChunks.size());
    }
    var seen = new java.util.HashSet<Long>();
    List<ScoredSegment> ranked =
        rankedChunks.stream()
            .flatMap(
                chunk ->
                    chunk.chunk().rawSegments().stream()
                        .map(segment -> HybridRanking.scoreSegment(intent, chunk.score(), segment)))
            .sorted(
                Comparator.comparingDouble(ScoredSegment::score)
                    .reversed()
                    .thenComparingLong(result -> result.segment().startMs()))
            .filter(result -> seen.add(result.segment().startMs()))
            .toList();
    return applyCrossEncoderRerank(rawQuery, ranked);
  }

  private List<ScoredSegment> applyCrossEncoderRerank(String query, List<ScoredSegment> ranked) {
    if (rerankerUtils == null
        || !rerankerUtils.isEnabled()
        || ranked.size() <= 1
        || query == null
        || query.isBlank()) {
      return ranked;
    }
    int count = Math.min(MAX_RERANK_CANDIDATES, ranked.size());
    List<ScoredSegment> head = ranked.subList(0, count);
    List<String> docs = new ArrayList<>(count);
    for (ScoredSegment s : head) {
      StringBuilder sb = new StringBuilder();
      String transcript = s.segment().transcript();
      if (transcript != null && !transcript.isBlank()) {
        sb.append(transcript.length() <= 900 ? transcript : transcript.substring(0, 900));
      }
      List<String> ocr = HybridRanking.normalizedOcrTexts(s.segment());
      if (!ocr.isEmpty()) {
        String ocrJoined = String.join(" | ", ocr);
        if (!sb.isEmpty()) sb.append('\n');
        sb.append(ocrJoined.length() <= 500 ? ocrJoined : ocrJoined.substring(0, 500));
      }
      docs.add(sb.toString());
    }
    Map<Integer, Double> scores = rerankerUtils.rerank(query, docs);
    if (scores.isEmpty()) return ranked;
    telemetry.incrementCurrent("rerankCalls", 1);
    List<ScoredSegment> rescored = new ArrayList<>(ranked.size());
    for (int i = 0; i < count; i++) {
      ScoredSegment s = head.get(i);
      double blended = HybridRanking.blend(s.score(), scores.get(i));
      rescored.add(new ScoredSegment(s.segment(), blended, s.transcriptScore(), s.visualScore()));
    }
    rescored.sort(
        Comparator.comparingDouble(ScoredSegment::score)
            .reversed()
            .thenComparingLong(result -> result.segment().startMs()));
    if (count < ranked.size()) {
      rescored.addAll(ranked.subList(count, ranked.size()));
    }
    return rescored;
  }

  void invalidateIndex(Long mediaId) {
    try {
      vectorStore.deleteMedia(mediaId);
    } catch (RuntimeException unavailable) {
      AgentExecutionBudget.propagateCancellation(unavailable);
      telemetry.incrementCurrent("vectorStoreFallbacks", 1);
    }
  }

  public void index(Long mediaId, List<VideoChunk> chunks) {
    try {
      int written = vectorStore.upsert(mediaId, chunks);
      if (written > 0) repair.complete(mediaId);
      telemetry.incrementCurrent("vectorStoreWrites", written);
      telemetry.incrementCurrent("vectorStoreSkipped", chunks.size() - written);
    } catch (RuntimeException e) {

      AgentExecutionBudget.propagateCancellation(e);
      // 向量库挂了仍可走内存向量和关键词，别让检索基础设施拖垮分析主链路。
      telemetry.incrementCurrent("vectorStoreFallbacks", 1);
    }
  }

  private Map<String, Double> vectorScores(Long mediaId, List<Double> queryEmbedding) {
    Map<String, Double> scores = new LinkedHashMap<>();
    if (mediaId == null || queryEmbedding.isEmpty()) return scores;
    try {
      vectorStore
          .search(mediaId, queryEmbedding, TOP_K * 2)
          .forEach(hit -> scores.put(hit.startMs() + ":" + hit.endMs(), hit.score()));
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      telemetry.incrementCurrent("vectorStoreFallbacks", 1);
    }
    return scores;
  }

  private VideoRetrievalIntent directIntent(String query) {
    List<String> terms = HybridRanking.fallbackTerms(query);
    return new VideoRetrievalIntent(query, terms, terms);
  }

  private VideoRetrievalIntent retrievalIntent(String goal) {
    try {
      VideoRetrievalIntent intent = deepSeekUtils.planRetrieval(goal);
      if (!intent.semanticQuery().isBlank()) return intent;
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      telemetry.incrementCurrent("retrievalIntentFallbacks", 1);
    }
    return directIntent(goal);
  }

  private List<Double> embed(String text) {
    try {
      return embeddingUtils.embed(text);
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      telemetry.incrementCurrent("embeddingFallbacks", 1);
      return List.of();
    }
  }

  private String chunkKey(VideoChunk chunk) {
    return chunk.startTime() + ":" + chunk.endTime();
  }

  private record ScoredChunk(VideoChunk chunk, double score) {}
}
