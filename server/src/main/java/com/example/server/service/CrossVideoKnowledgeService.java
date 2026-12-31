package com.example.server.service;

import com.example.server.common.ErrorCode;
import com.example.server.dto.CrossVideoHit;
import com.example.server.dto.KnowledgeAskResponse;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoRetrievalIntent;
import com.example.server.entity.MediaFile;
import com.example.server.exception.BusinessException;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import com.example.server.utils.RerankerUtils;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 跨视频知识库检索与问答（Multi-Video RAG）：
 *
 * <p>严格按认证用户的视频归属过滤候选集，通过 Qdrant 多媒体向量过滤（{@code mediaId match.any}） 结合关键词与画面 OCR
 * 文本混合打分，召回跨视频高相关时间戳片段并由 LLM 合成可溯源回答。
 */
@Service
public class CrossVideoKnowledgeService {

  private static final Logger log = LoggerFactory.getLogger(CrossVideoKnowledgeService.class);
  private static final int MAX_VIDEOS_PER_QUERY = 50;
  private static final int MAX_TOP_CHUNKS = 6;
  private static final int MAX_DYNAMIC_CHUNKS = 16;
  private static final int MAX_CHUNKS_PER_VIDEO = 3;
  private static final int MAX_HITS = 8;
  private static final int MAX_DYNAMIC_HITS = 16;
  private static final int MAX_HITS_PER_VIDEO = 4;
  private static final int MAX_QDRANT_HITS = 64;
  private static final int MAX_RERANK_CANDIDATES = 20;
  private static final int MAX_EVIDENCE_CHARS = 12_000;
  private static final long INTERACTIVE_BUDGET_MS = 120_000L;
  private static final double MIN_HIT_SCORE = 0.08;

  private final MediaService mediaService;
  private final AgentCheckpointService checkpointService;
  private final LongVideoContextService longVideoContextService;
  private final QdrantVectorStore vectorStore;
  private final EmbeddingUtils embeddingUtils;
  private final DeepSeekUtils deepSeekUtils;
  private final RerankerUtils rerankerUtils;

  public CrossVideoKnowledgeService(
      MediaService mediaService,
      AgentCheckpointService checkpointService,
      LongVideoContextService longVideoContextService,
      QdrantVectorStore vectorStore,
      EmbeddingUtils embeddingUtils,
      DeepSeekUtils deepSeekUtils) {
    this(
        mediaService,
        checkpointService,
        longVideoContextService,
        vectorStore,
        embeddingUtils,
        deepSeekUtils,
        null);
  }

  @Autowired
  public CrossVideoKnowledgeService(
      MediaService mediaService,
      AgentCheckpointService checkpointService,
      LongVideoContextService longVideoContextService,
      QdrantVectorStore vectorStore,
      EmbeddingUtils embeddingUtils,
      DeepSeekUtils deepSeekUtils,
      RerankerUtils rerankerUtils) {
    this.mediaService = mediaService;
    this.checkpointService = checkpointService;
    this.longVideoContextService = longVideoContextService;
    this.vectorStore = vectorStore;
    this.embeddingUtils = embeddingUtils;
    this.deepSeekUtils = deepSeekUtils;
    this.rerankerUtils = rerankerUtils;
  }

  public List<CrossVideoHit> search(Long userId, String query, List<Long> requestedMediaIds) {
    try (var budget = AgentExecutionBudget.open(INTERACTIVE_BUDGET_MS)) {
      return retrieve(userId, query, requestedMediaIds).hits();
    }
  }

  public KnowledgeAskResponse ask(Long userId, String question, List<Long> requestedMediaIds) {
    long started = System.nanoTime();
    try (var budget = AgentExecutionBudget.open(INTERACTIVE_BUDGET_MS)) {
      RetrievalOutcome retrieval = retrieve(userId, question, requestedMediaIds);
      var combined = new ArrayList<CrossVideoHit>();
      String answer;
      {
        String formattedEvidence =
            retrieval.hits().isEmpty()
                ? "首次未命中，尝试改写检索词或按子问题补查"
                : formatEvidence(retrieval.hits(), combined);
        var scope = List.copyOf(requestedMediaIds == null ? List.<Long>of() : requestedMediaIds);
        answer =
            deepSeekUtils.answerCrossVideo(
                question,
                formattedEvidence,
                query -> {
                  var extra = retrieve(userId, query, scope).hits();
                  return extra.isEmpty() ? "未找到补充证据" : formatEvidence(extra, combined);
                });
      }
      answer = combined.isEmpty() ? "在当前授权视频中未找到可核验的相关证据。" : resolveEvidence(answer, combined);
      long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
      log.info(
          "cross_video_kb_ask userId={} searchedVideos={} indexedVideos={} qdrantHits={} returnedHits={} durationMs={}",
          userId,
          retrieval.searchedVideos(),
          retrieval.indexedVideos(),
          retrieval.qdrantHits(),
          combined.size(),
          durationMs);
      return new KnowledgeAskResponse(
          answer,
          List.copyOf(combined),
          retrieval.searchedVideos(),
          retrieval.indexedVideos(),
          retrieval.qdrantHits(),
          durationMs);
    }
  }

  private RetrievalOutcome retrieve(Long userId, String query, List<Long> requestedMediaIds) {
    List<MediaFile> ownedCandidates = resolveOwnedVideos(userId, requestedMediaIds);
    if (ownedCandidates.isEmpty()) {
      throw new BusinessException(ErrorCode.INVALID_ARGUMENT, "当前账号下还没有可供检索的视频，请先上传并分析视频");
    }

    Map<Long, IndexedVideo> indexed = new LinkedHashMap<>();
    for (MediaFile media : ownedCandidates) {
      Long mediaId = media.getId();
      if (mediaId == null) continue;
      List<VideoChunk> chunks = checkpointService.loadChunks(mediaId);
      if (chunks == null || chunks.isEmpty()) {
        VideoContext context = checkpointService.loadContext(mediaId);
        if (context == null || context.segments().isEmpty()) continue;
        chunks = longVideoContextService.ensureChunks(mediaId, context);
      }
      if (chunks != null && !chunks.isEmpty()) {
        indexed.put(mediaId, new IndexedVideo(media, chunks));
      }
    }

    if (indexed.isEmpty()) {
      throw new BusinessException(
          ErrorCode.INVALID_ARGUMENT, "所选视频尚未完成多模态解析，请先对至少一个视频执行 AI 分析后再进行跨视频问答");
    }

    VideoRetrievalIntent intent = retrievalIntent(query);
    List<Double> queryEmbedding = embed(intent.semanticQuery());
    List<Long> indexedIds = List.copyOf(indexed.keySet());
    int videoCount = indexed.size();
    int chunkLimit =
        videoCount >= 2
            ? Math.max(MAX_TOP_CHUNKS, Math.min(videoCount * 2, MAX_DYNAMIC_CHUNKS))
            : MAX_TOP_CHUNKS;
    int hitLimit =
        videoCount >= 2 ? Math.max(MAX_HITS, Math.min(videoCount * 2, MAX_DYNAMIC_HITS)) : MAX_HITS;
    int qdrantLimit = Math.min(MAX_QDRANT_HITS, Math.max(chunkLimit * 4, videoCount * 6));
    Map<String, Double> qdrantScores =
        queryQdrantAcrossMedia(indexedIds, queryEmbedding, qdrantLimit);

    record Candidate(MediaFile media, VideoChunk chunk, double dense) {}
    var pool = new ArrayList<Candidate>();
    for (var video : indexed.values()) {
      for (var chunk : video.chunks()) {
        var key = chunkKey(video.media().getId(), chunk.startTime(), chunk.endTime());
        double dense =
            HybridRanking.denseScore(qdrantScores.get(key), queryEmbedding, chunk.embedding());
        pool.add(new Candidate(video.media(), chunk, dense));
      }
    }
    var scores = HybridRanking.rank(pool, Candidate::chunk, Candidate::dense, intent);
    boolean survey =
        Pattern.compile(
                "分别|各自|对比|比较|概览|概括|综述|总结|每个视频|各视频|compare|overview", Pattern.CASE_INSENSITIVE)
            .matcher(query)
            .find();
    List<ScoredVideoChunk> allScoredChunks = new ArrayList<>();
    for (var c : pool) {
      double rrf = scores.getOrDefault(c, 0.0);
      if (rrf <= 0) continue;
      double relevance = 0.72 * rrf + 0.28 * Math.clamp(c.dense(), 0, 1);
      allScoredChunks.add(new ScoredVideoChunk(c.media(), c.chunk(), relevance));
    }
    allScoredChunks.sort(Comparator.comparingDouble(ScoredVideoChunk::score).reversed());

    List<ScoredVideoChunk> topChunks =
        selectDiverseChunks(
            allScoredChunks, chunkLimit, videoCount >= 2 ? MAX_CHUNKS_PER_VIDEO : chunkLimit);

    Map<String, ScoredCrossSegment> dedupedSegments = new LinkedHashMap<>();
    for (ScoredVideoChunk scoredChunk : topChunks) {
      Long mediaId = scoredChunk.media().getId();
      for (VideoContext.VideoSegment segment : scoredChunk.chunk().rawSegments()) {
        ScoredCrossSegment candidate =
            scoreSegment(scoredChunk.media(), scoredChunk.score(), intent, segment);
        String key = mediaId + ":" + segment.startMs();
        dedupedSegments.merge(
            key,
            candidate,
            (existing, replacement) ->
                replacement.score() > existing.score() ? replacement : existing);
      }
    }

    List<ScoredCrossSegment> rankedSegments =
        dedupedSegments.values().stream()
            .filter(
                s -> s.score() >= MIN_HIT_SCORE || s.transcriptScore() > 0 || s.visualScore() > 0)
            .sorted(
                Comparator.comparingDouble(ScoredCrossSegment::score)
                    .reversed()
                    .thenComparingLong(s -> s.segment().startMs()))
            .toList();

    List<ScoredCrossSegment> scoredSegments = applyCrossEncoderRerank(query, rankedSegments);
    var reranked = rerank(scoredSegments, survey, hitLimit, videoCount);
    List<CrossVideoHit> hits = reranked.stream().map(this::toHit).toList();

    return new RetrievalOutcome(hits, ownedCandidates.size(), indexed.size(), qdrantScores.size());
  }

  private List<MediaFile> resolveOwnedVideos(Long userId, List<Long> requestedMediaIds) {
    if (requestedMediaIds != null && !requestedMediaIds.isEmpty()) {
      List<Long> uniqueIds =
          requestedMediaIds.stream()
              .filter(Objects::nonNull)
              .distinct()
              .limit(MAX_VIDEOS_PER_QUERY)
              .toList();
      List<MediaFile> owned = new ArrayList<>(uniqueIds.size());
      for (Long mediaId : uniqueIds) {
        owned.add(mediaService.requireOwnedMetadata(mediaId, userId));
      }
      return owned;
    }
    List<MediaFile> all = mediaService.listByUser(userId);
    if (all == null || all.isEmpty()) return List.of();
    return all.stream().limit(MAX_VIDEOS_PER_QUERY).toList();
  }

  private Map<String, Double> queryQdrantAcrossMedia(
      List<Long> mediaIds, List<Double> queryEmbedding, int limit) {
    Map<String, Double> scores = new LinkedHashMap<>();
    if (mediaIds.isEmpty() || queryEmbedding.isEmpty()) return scores;
    try {
      vectorStore
          .searchAcrossMedia(mediaIds, queryEmbedding, limit)
          .forEach(
              hit ->
                  scores.merge(
                      chunkKey(hit.mediaId(), hit.startMs(), hit.endMs()), hit.score(), Math::max));
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      log.warn("cross_video_qdrant_fallback mediaCount={}", mediaIds.size(), e);
    }
    return scores;
  }

  private List<ScoredVideoChunk> selectDiverseChunks(
      List<ScoredVideoChunk> sorted, int totalLimit, int perVideoCap) {
    List<ScoredVideoChunk> selected = new ArrayList<>(totalLimit);
    Map<Long, Integer> perVideoCount = new LinkedHashMap<>();
    Set<ScoredVideoChunk> chosen = Collections.newSetFromMap(new IdentityHashMap<>());
    // 第一轮：按分数降序为每个有正向命中的视频保底 1 个最高分分块，避免前 1-2 个视频占满配额。
    for (ScoredVideoChunk candidate : sorted) {
      if (selected.size() >= totalLimit) break;
      if (candidate.score() <= 0) continue;
      Long mediaId = candidate.media().getId();
      if (perVideoCount.containsKey(mediaId)) continue;
      perVideoCount.put(mediaId, 1);
      selected.add(candidate);
      chosen.add(candidate);
    }
    // 第二轮：按全局相关度降序补足剩余槽位，单视频不超过 perVideoCap。
    for (ScoredVideoChunk candidate : sorted) {
      if (selected.size() >= totalLimit) break;
      if (chosen.contains(candidate)) continue;
      Long mediaId = candidate.media().getId();
      int count = perVideoCount.getOrDefault(mediaId, 0);
      if (count >= perVideoCap) continue;
      perVideoCount.put(mediaId, count + 1);
      selected.add(candidate);
      chosen.add(candidate);
    }
    return selected;
  }

  private List<ScoredCrossSegment> applyCrossEncoderRerank(
      String query, List<ScoredCrossSegment> rankedSegments) {
    if (rerankerUtils == null || !rerankerUtils.isEnabled() || rankedSegments.size() <= 1) {
      return rankedSegments;
    }
    List<ScoredCrossSegment> pool =
        selectDiverseHits(rankedSegments, MAX_RERANK_CANDIDATES, MAX_RERANK_CANDIDATES);
    List<String> docs = new ArrayList<>(pool.size());
    for (ScoredCrossSegment candidate : pool) {
      docs.add(buildRerankDocument(candidate));
    }
    Map<Integer, Double> scores = rerankerUtils.rerank(query, docs);
    if (scores.isEmpty()) return rankedSegments;
    List<ScoredCrossSegment> rescored = new ArrayList<>(pool.size());
    for (int i = 0; i < pool.size(); i++) {
      ScoredCrossSegment c = pool.get(i);
      double blended = HybridRanking.blend(c.score(), scores.get(i));
      rescored.add(
          new ScoredCrossSegment(
              c.media(), c.segment(), blended, c.transcriptScore(), c.visualScore()));
    }
    rescored.sort(
        Comparator.comparingDouble(ScoredCrossSegment::score)
            .reversed()
            .thenComparingLong(s -> s.segment().startMs()));
    return rescored;
  }

  private String buildRerankDocument(ScoredCrossSegment candidate) {
    StringBuilder sb = new StringBuilder();
    String filename = candidate.media().getFilename();
    if (filename != null && !filename.isBlank()) {
      sb.append(filename).append('\n');
    }
    String transcript = candidate.segment().transcript();
    if (transcript != null && !transcript.isBlank()) {
      sb.append(clip(transcript.trim(), 900));
    }
    List<String> ocr = HybridRanking.normalizedOcrTexts(candidate.segment());
    if (!ocr.isEmpty()) {
      if (!sb.isEmpty()) sb.append('\n');
      sb.append(clip(String.join(" | ", ocr), 500));
    }
    return sb.toString();
  }

  private List<ScoredCrossSegment> rerank(
      List<ScoredCrossSegment> candidates, boolean survey, int limit, int videos) {
    if (candidates.isEmpty()) return List.of();
    if (survey)
      return selectDiverseHits(candidates, limit, videos >= 2 ? MAX_HITS_PER_VIDEO : limit);
    // A narrow query should not promote a weak hit just to represent a different video.
    double best = candidates.getFirst().score();
    boolean lexical =
        candidates.stream().anyMatch(c -> c.transcriptScore() > 0 || c.visualScore() > 0);
    return candidates.stream()
        .filter(c -> c.score() >= best * 0.48)
        .filter(
            c ->
                !lexical
                    || c.transcriptScore() > 0
                    || c.visualScore() > 0
                    || c.score() >= best * 0.85)
        .limit(limit)
        .toList();
  }

  private List<ScoredCrossSegment> selectDiverseHits(
      List<ScoredCrossSegment> sorted, int totalLimit, int perVideoCap) {
    List<ScoredCrossSegment> selected = new ArrayList<>(totalLimit);
    Map<Long, Integer> perVideoCount = new LinkedHashMap<>();
    Set<ScoredCrossSegment> chosen = Collections.newSetFromMap(new IdentityHashMap<>());
    // 第一轮：保证每个命中的视频至少保留 1 条最高分证据，且排在前面避免被上下文长度截断。
    for (ScoredCrossSegment candidate : sorted) {
      if (selected.size() >= totalLimit) break;
      Long mediaId = candidate.media().getId();
      if (perVideoCount.containsKey(mediaId)) continue;
      perVideoCount.put(mediaId, 1);
      selected.add(candidate);
      chosen.add(candidate);
    }
    // 第二轮：按相关度降序补足剩余槽位，单视频不超过 perVideoCap。
    for (ScoredCrossSegment candidate : sorted) {
      if (selected.size() >= totalLimit) break;
      if (chosen.contains(candidate)) continue;
      Long mediaId = candidate.media().getId();
      int count = perVideoCount.getOrDefault(mediaId, 0);
      if (count >= perVideoCap) continue;
      perVideoCount.put(mediaId, count + 1);
      selected.add(candidate);
      chosen.add(candidate);
    }
    return selected;
  }

  private ScoredCrossSegment scoreSegment(
      MediaFile media,
      double chunkScore,
      VideoRetrievalIntent intent,
      VideoContext.VideoSegment segment) {
    var scored = HybridRanking.scoreSegment(intent, chunkScore, segment);
    return new ScoredCrossSegment(
        media, segment, scored.score(), scored.transcriptScore(), scored.visualScore());
  }

  private CrossVideoHit toHit(ScoredCrossSegment result) {
    var hit =
        HybridRanking.hit(result.segment(), result.visualScore() > result.transcriptScore(), "");
    return new CrossVideoHit(
        result.media().getId(),
        result.media().getFilename(),
        hit.startMs(),
        hit.endMs(),
        Math.round(result.score() * 1000.0) / 1000.0,
        hit.source(),
        hit.snippet(),
        hit.transcript(),
        hit.ocrTexts());
  }

  String formatEvidence(List<CrossVideoHit> hits, List<CrossVideoHit> issued) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < hits.size(); i++) {
      CrossVideoHit hit = hits.get(i);
      int number = 0;
      for (int j = 0; j < issued.size(); j++) {
        var previous = issued.get(j);
        if (previous.mediaId().equals(hit.mediaId()) && previous.startMs() == hit.startMs()) {
          number = j + 1;
          break;
        }
      }
      boolean fresh = number == 0;
      if (fresh) number = issued.size() + 1;
      StringBuilder entry = new StringBuilder();
      entry
          .append("[E")
          .append(number)
          .append("] [")
          .append(hit.filename())
          .append(" | ")
          .append(formatTimestamp(hit.startMs()))
          .append("-")
          .append(formatTimestamp(hit.endMs()))
          .append(" | 来源:")
          .append(hit.source())
          .append("]\n");
      if (hit.transcript() != null && !hit.transcript().isBlank()) {
        entry.append("语音：").append(clip(hit.transcript(), 900)).append("\n");
      }
      if (hit.ocrTexts() != null && !hit.ocrTexts().isEmpty()) {
        entry.append("画面 OCR：").append(clip(String.join(" | ", hit.ocrTexts()), 500)).append("\n");
      }
      entry.append("\n");
      if (sb.length() + entry.length() > MAX_EVIDENCE_CHARS && !sb.isEmpty()) break;
      if (fresh) issued.add(hit);
      sb.append(entry);
    }
    return sb.toString();
  }

  private static final Pattern REFERENCE =
      Pattern.compile("\\[E(\\d+)\\]", Pattern.CASE_INSENSITIVE);

  String resolveEvidence(String answer, List<CrossVideoHit> issued) {
    if (issued.isEmpty()) return answer;
    var matcher =
        REFERENCE.matcher(
            answer.replaceAll("\\[[^\\]\\n]{0,180}\\d+:\\d\\d(?::\\d\\d)?\\]", "（未验证时间）"));
    boolean valid = false;
    var output = new StringBuilder();
    while (matcher.find()) {
      int index = matcher.group(1).length() > 5 ? -1 : Integer.parseInt(matcher.group(1)) - 1;
      String label = "（无效证据编号）";
      if (index >= 0 && index < issued.size()) {
        var hit = issued.get(index);
        String filename = hit.filename().replaceAll("[\\[\\]<>\\r\\n]", "_");
        label =
            "[E" + (index + 1) + " · " + filename + " · " + formatTimestamp(hit.startMs()) + "]";
        valid = true;
      }
      matcher.appendReplacement(output, java.util.regex.Matcher.quoteReplacement(label));
    }
    matcher.appendTail(output);
    return valid ? output.toString() : "未获得有效的证据引用，请核对下方检索片段。";
  }

  private VideoRetrievalIntent retrievalIntent(String query) {
    try {
      VideoRetrievalIntent intent = deepSeekUtils.planRetrieval(query);
      if (intent != null && !intent.semanticQuery().isBlank()) return intent;
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      log.debug("cross_video_retrieval_intent_fallback", e);
    }
    List<String> terms = HybridRanking.fallbackTerms(query);
    return new VideoRetrievalIntent(query, terms, terms);
  }

  private List<Double> embed(String text) {
    try {
      return embeddingUtils.embed(text);
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      log.warn("cross_video_embedding_fallback", e);
      return List.of();
    }
  }

  private String clip(String text, int max) {
    if (text == null) return "";
    return text.length() <= max ? text : text.substring(0, max) + "...";
  }

  private String chunkKey(Long mediaId, long startMs, long endMs) {
    return mediaId + ":" + startMs + ":" + endMs;
  }

  private String formatTimestamp(long ms) {
    long totalSeconds = Math.max(0L, ms / 1000L);
    long hours = totalSeconds / 3600L;
    long minutes = (totalSeconds % 3600L) / 60L;
    long seconds = totalSeconds % 60L;
    if (hours > 0) {
      return String.format("%02d:%02d:%02d", hours, minutes, seconds);
    }
    return String.format("%02d:%02d", minutes, seconds);
  }

  private record IndexedVideo(MediaFile media, List<VideoChunk> chunks) {}

  private record ScoredVideoChunk(MediaFile media, VideoChunk chunk, double score) {}

  private record ScoredCrossSegment(
      MediaFile media,
      VideoContext.VideoSegment segment,
      double score,
      double transcriptScore,
      double visualScore) {}

  private record RetrievalOutcome(
      List<CrossVideoHit> hits, int searchedVideos, int indexedVideos, int qdrantHits) {}
}
