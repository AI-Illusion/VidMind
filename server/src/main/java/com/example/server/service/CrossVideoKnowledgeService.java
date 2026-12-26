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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
  private static final int MAX_SNIPPET_LENGTH = 180;
  private static final int MAX_EVIDENCE_CHARS = 12_000;
  private static final long INTERACTIVE_BUDGET_MS = 120_000L;
  private static final double MIN_HIT_SCORE = 0.08;

  private final MediaService mediaService;
  private final AgentCheckpointService checkpointService;
  private final LongVideoContextService longVideoContextService;
  private final QdrantVectorStore vectorStore;
  private final EmbeddingUtils embeddingUtils;
  private final DeepSeekUtils deepSeekUtils;

  public CrossVideoKnowledgeService(
      MediaService mediaService,
      AgentCheckpointService checkpointService,
      LongVideoContextService longVideoContextService,
      QdrantVectorStore vectorStore,
      EmbeddingUtils embeddingUtils,
      DeepSeekUtils deepSeekUtils) {
    this.mediaService = mediaService;
    this.checkpointService = checkpointService;
    this.longVideoContextService = longVideoContextService;
    this.vectorStore = vectorStore;
    this.embeddingUtils = embeddingUtils;
    this.deepSeekUtils = deepSeekUtils;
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
      var combined = new java.util.LinkedHashSet<>(retrieval.hits());
      String answer;
      if (retrieval.hits().isEmpty()) {
        answer = "在当前所选视频知识库中未检索到与该问题直接相关的语音或画面证据，请尝试更换关键词或选择更多已解析视频。";
      } else {
        String formattedEvidence = formatEvidence(retrieval.hits());
        var scope = List.copyOf(requestedMediaIds == null ? List.<Long>of() : requestedMediaIds);
        answer =
            deepSeekUtils.answerCrossVideo(
                question,
                formattedEvidence,
                query -> {
                  var extra = retrieve(userId, query, scope).hits();
                  combined.addAll(extra);
                  return extra.isEmpty() ? "未找到补充证据" : formatEvidence(extra);
                });
      }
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

    record Candidate(MediaFile media, VideoChunk chunk) {}
    var pool =
        indexed.values().stream()
            .flatMap(v -> v.chunks().stream().map(c -> new Candidate(v.media(), c)))
            .toList();
    var scores =
        HybridRanking.rank(
            pool,
            Candidate::chunk,
            c ->
                qdrantScores.getOrDefault(
                    chunkKey(c.media().getId(), c.chunk().startMs(), c.chunk().endMs()),
                    cosine(queryEmbedding, c.chunk().embedding())),
            intent);
    List<ScoredVideoChunk> allScoredChunks = new ArrayList<>();
    for (var c : pool)
      allScoredChunks.add(new ScoredVideoChunk(c.media(), c.chunk(), scores.getOrDefault(c, 0.0)));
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

    List<CrossVideoHit> hits =
        selectDiverseHits(rankedSegments, hitLimit, videoCount >= 2 ? MAX_HITS_PER_VIDEO : hitLimit)
            .stream()
            .map(this::toHit)
            .toList();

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
    double transcriptScore = termScore(intent.keywords(), segment.transcript());
    double visualScore =
        termScore(intent.visualKeywords(), String.join(" ", normalizedOcrTexts(segment)));
    double combined = chunkScore * 0.55 + transcriptScore * 0.25 + visualScore * 0.20;
    return new ScoredCrossSegment(media, segment, combined, transcriptScore, visualScore);
  }

  private CrossVideoHit toHit(ScoredCrossSegment result) {
    VideoContext.VideoSegment segment = result.segment();
    List<String> ocrTexts = normalizedOcrTexts(segment);
    boolean hasTranscript = !segment.transcript().isBlank();
    boolean hasOcr = !ocrTexts.isEmpty();
    String source =
        hasTranscript && hasOcr ? "ASR+OCR" : hasOcr ? "OCR" : hasTranscript ? "ASR" : "时间片段";
    String ocrText = String.join(" ", ocrTexts);
    String preferred =
        result.visualScore() > result.transcriptScore() ? ocrText : segment.transcript();
    if (preferred.isBlank()) preferred = hasOcr ? ocrText : segment.transcript();
    if (preferred.isBlank()) preferred = "该时间段暂无可展示文本";
    double roundedScore = Math.round(result.score() * 1000.0) / 1000.0;
    return new CrossVideoHit(
        result.media().getId(),
        result.media().getFilename(),
        segment.startMs(),
        segment.endMs(),
        roundedScore,
        source,
        abbreviate(preferred),
        segment.transcript(),
        ocrTexts);
  }

  private String formatEvidence(List<CrossVideoHit> hits) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < hits.size(); i++) {
      CrossVideoHit hit = hits.get(i);
      StringBuilder entry = new StringBuilder();
      entry
          .append(i + 1)
          .append(". [")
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
      sb.append(entry);
    }
    return sb.toString();
  }

  private VideoRetrievalIntent retrievalIntent(String query) {
    try {
      VideoRetrievalIntent intent = deepSeekUtils.planRetrieval(query);
      if (intent != null && !intent.semanticQuery().isBlank()) return intent;
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      log.debug("cross_video_retrieval_intent_fallback", e);
    }
    List<String> terms = fallbackTerms(query);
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

  private List<String> normalizedOcrTexts(VideoContext.VideoSegment segment) {
    return segment.ocrTexts().stream()
        .filter(Objects::nonNull)
        .map(String::trim)
        .filter(text -> !text.isBlank())
        .distinct()
        .toList();
  }

  private double termScore(List<String> terms, String content) {
    String normalizedContent = normalize(content);
    List<String> normalizedTerms =
        terms.stream().map(this::normalize).filter(term -> !term.isBlank()).distinct().toList();
    long matched = normalizedTerms.stream().filter(normalizedContent::contains).count();
    return normalizedTerms.isEmpty() ? 0 : (double) matched / normalizedTerms.size();
  }

  private double cosine(List<Double> left, List<Double> right) {
    if (left == null || right == null || left.size() != right.size() || left.isEmpty()) return 0;
    double dot = 0;
    double leftLength = 0;
    double rightLength = 0;
    for (int i = 0; i < left.size(); i++) {
      dot += left.get(i) * right.get(i);
      leftLength += left.get(i) * left.get(i);
      rightLength += right.get(i) * right.get(i);
    }
    if (leftLength == 0 || rightLength == 0) return 0;
    return dot / (Math.sqrt(leftLength) * Math.sqrt(rightLength));
  }

  private List<String> fallbackTerms(String query) {
    if (query == null || query.isBlank()) return List.of();
    List<String> terms =
        Arrays.stream(query.trim().split("[\\s，。！？、,.;:：；!?]+"))
            .map(String::trim)
            .filter(term -> term.length() >= 2)
            .distinct()
            .limit(8)
            .toList();
    var words = new LinkedHashSet<String>(terms);
    var matcher = Pattern.compile("[\\p{IsHan}]{2,}").matcher(query);
    while (matcher.find() && words.size() < 16) {
      String phrase = matcher.group();
      for (int i = 0; i + 2 <= phrase.length() && words.size() < 16; i++) {
        words.add(phrase.substring(i, i + 2));
      }
    }
    return words.isEmpty() ? List.of(query.trim()) : List.copyOf(words);
  }

  private String normalize(String value) {
    return value == null ? "" : value.toLowerCase().replaceAll("\\s+", "");
  }

  private String abbreviate(String value) {
    String normalized = value == null ? "" : value.replaceAll("\\s+", " ").trim();
    return normalized.length() <= MAX_SNIPPET_LENGTH
        ? normalized
        : normalized.substring(0, MAX_SNIPPET_LENGTH) + "...";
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
