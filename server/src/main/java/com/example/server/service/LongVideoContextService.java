package com.example.server.service;

import com.example.server.dto.AgentState;
import com.example.server.dto.DocumentAgentDtos;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class LongVideoContextService {

  private static final long CHUNK_MS = 5 * 60 * 1000L;
  private static final int DEFAULT_MAX_CONTEXT_CHARS = 24_000;

  private final AgentTelemetry telemetry;
  private final AgentCheckpointService checkpointService;
  private final VideoChunkingService chunkingService;
  private final VideoEvidenceRetrievalService retrievalService;
  private final RedissonClient redissonClient;
  private final int maxContextChars;

  public LongVideoContextService(
      AgentTelemetry telemetry,
      AgentCheckpointService checkpointService,
      VideoChunkingService chunkingService,
      VideoEvidenceRetrievalService retrievalService,
      RedissonClient redissonClient) {
    this(
        telemetry,
        checkpointService,
        chunkingService,
        retrievalService,
        redissonClient,
        DEFAULT_MAX_CONTEXT_CHARS);
  }

  @Autowired
  public LongVideoContextService(
      AgentTelemetry telemetry,
      AgentCheckpointService checkpointService,
      VideoChunkingService chunkingService,
      VideoEvidenceRetrievalService retrievalService,
      RedissonClient redissonClient,
      @Value("${agent.context.max-chars:80000}") int maxContextChars) {
    this.telemetry = telemetry;
    this.checkpointService = checkpointService;
    this.chunkingService = chunkingService;
    this.retrievalService = retrievalService;
    this.redissonClient = redissonClient;
    this.maxContextChars = Math.max(4_000, maxContextChars);
  }

  public VideoContext selectRelevant(VideoContext context) {
    return selectRelevant(null, context);
  }

  public VideoContext selectRelevant(Long mediaId, VideoContext context) {
    if (context.segments().isEmpty()
        || context.segments().get(context.segments().size() - 1).endMs() <= CHUNK_MS) {
      return withinBudget(context, context.segments());
    }

    List<VideoChunk> chunks = resolveChunks(mediaId, context.segments());
    List<VideoContext.VideoSegment> selectedSegments =
        retrievalService.retrieve(mediaId, context.userGoal(), chunks);
    return withinBudget(context, selectedSegments);
  }

  public List<VideoEvidenceHit> searchEvidence(Long mediaId, VideoContext context) {
    if (context.segments().isEmpty()) return List.of();
    List<VideoChunk> chunks = resolveChunks(mediaId, context.segments());
    return retrievalService.search(mediaId, context.userGoal(), chunks);
  }

  /**
   * Ensure durable 5-minute chunks and Qdrant vectors exist for a parsed video (including videos
   * shorter than 5 minutes that bypassed chunking during single-video analysis).
   */
  /** 为 Planner 构建低 Token 全片 5 分钟分层目录：短视频直接由原始分段生成摘要条目，长视频复用/构建 5 分钟 VideoChunk。 */
  public List<DocumentAgentDtos.DirectoryEntry> buildDirectory(Long mediaId, VideoContext context) {
    if (context == null || context.segments().isEmpty()) return List.of();
    List<VideoContext.VideoSegment> segments = context.segments();
    long totalEndMs = segments.get(segments.size() - 1).endMs();
    if (totalEndMs <= CHUNK_MS || chunkingService == null) {
      return buildDirectoryFromSegments(segments);
    }
    List<VideoChunk> chunks = resolveChunks(mediaId, segments);
    if (chunks == null || chunks.isEmpty()) {
      return buildDirectoryFromSegments(segments);
    }
    return chunks.stream()
        .map(
            chunk ->
                new DocumentAgentDtos.DirectoryEntry(
                    chunk.startMs(),
                    chunk.endMs(),
                    chunk.segmentSummary(),
                    chunk.keywords(),
                    chunk.rawSegments().stream().mapToInt(s -> s.evidenceFrames().size()).sum()))
        .toList();
  }

  /** 按 Planner 蓝图中的单个章节时间窗与可选检索词精准装载 60 秒原始证据分段。 */
  public VideoContext selectChapterContext(
      Long mediaId,
      VideoContext fullContext,
      AgentState.ChapterPlan chapter,
      String scopeStrategy) {
    if (fullContext == null || fullContext.segments().isEmpty()) return fullContext;
    Map<String, VideoContext.VideoSegment> selected = new LinkedHashMap<>();
    long start = chapter.startMs();
    long end = chapter.endMs();
    for (VideoContext.VideoSegment seg : fullContext.segments()) {
      boolean overlaps =
          end <= start
              ? (start >= seg.startMs() && start < seg.endMs())
              : (seg.endMs() > start && seg.startMs() < end);
      if (overlaps) selected.put(segmentKey(seg), seg);
    }
    if ("FOCUSED_QUERY".equalsIgnoreCase(scopeStrategy)
        && !chapter.retrievalQueries().isEmpty()
        && retrievalService != null
        && chunkingService != null
        && fullContext.segments().get(fullContext.segments().size() - 1).endMs() > CHUNK_MS) {
      List<VideoChunk> chunks = resolveChunks(mediaId, fullContext.segments());
      String query = String.join(" ", chapter.retrievalQueries());
      retrievalService
          .retrieve(mediaId, query, chunks)
          .forEach(seg -> selected.putIfAbsent(segmentKey(seg), seg));
    }
    if (selected.isEmpty()) {
      // 若章节时间窗未命中任何分段，兜底回落至距离起点最近的分段，防止空上下文。
      fullContext.segments().stream()
          .min(Comparator.comparingLong(s -> Math.abs(s.startMs() - start)))
          .ifPresent(seg -> selected.put(segmentKey(seg), seg));
    }
    return withinBudget(fullContext, new ArrayList<>(selected.values()));
  }

  /** 为三级漏斗 Critic 的高危疑似句做零 LLM 快速补证：补捞相邻 60 秒段及全片中命中未匹配词/数字的分段。 */
  public VideoContext supplementForSuspects(
      VideoContext fullContext, VideoContext chapterContext, List<String> unmatchedTokens) {
    if (fullContext == null || fullContext.segments().isEmpty()) return chapterContext;
    Map<String, VideoContext.VideoSegment> merged = new LinkedHashMap<>();
    if (chapterContext != null) {
      chapterContext.segments().forEach(s -> merged.put(segmentKey(s), s));
    }
    // 补捞当前章节首尾紧邻的 ±60s 相邻段，处理跨分钟边界说话场景。
    if (chapterContext != null && !chapterContext.segments().isEmpty()) {
      long firstStart = chapterContext.segments().get(0).startMs();
      long lastEnd = chapterContext.segments().get(chapterContext.segments().size() - 1).endMs();
      for (VideoContext.VideoSegment seg : fullContext.segments()) {
        if (seg.endMs() == firstStart || seg.startMs() == lastEnd) {
          merged.putIfAbsent(segmentKey(seg), seg);
        }
      }
    }
    if (unmatchedTokens != null && !unmatchedTokens.isEmpty()) {
      int added = 0;
      for (VideoContext.VideoSegment seg : fullContext.segments()) {
        if (merged.containsKey(segmentKey(seg))) continue;
        String haystack =
            (seg.transcript() + " " + String.join(" ", seg.ocrTexts()))
                .toLowerCase(java.util.Locale.ROOT);
        boolean hit =
            unmatchedTokens.stream()
                .filter(t -> t != null && !t.isBlank())
                .anyMatch(t -> haystack.contains(t.toLowerCase(java.util.Locale.ROOT)));
        if (hit) {
          merged.put(segmentKey(seg), seg);
          if (++added >= 4) break;
        }
      }
    }
    return withinBudget(fullContext, new ArrayList<>(merged.values()));
  }

  private List<DocumentAgentDtos.DirectoryEntry> buildDirectoryFromSegments(
      List<VideoContext.VideoSegment> segments) {
    List<DocumentAgentDtos.DirectoryEntry> entries = new ArrayList<>();
    for (int i = 0; i < segments.size(); i += 5) {
      List<VideoContext.VideoSegment> group = segments.subList(i, Math.min(i + 5, segments.size()));
      long start = group.get(0).startMs();
      long end = group.get(group.size() - 1).endMs();
      StringBuilder excerpt = new StringBuilder();
      List<String> keywords = new ArrayList<>();
      int frames = 0;
      for (VideoContext.VideoSegment seg : group) {
        if (!seg.transcript().isBlank() && excerpt.length() < 260) {
          if (!excerpt.isEmpty()) excerpt.append(' ');
          excerpt.append(clip(seg.transcript(), 260 - excerpt.length()));
        }
        for (String ocr : seg.ocrTexts()) {
          if (ocr != null && !ocr.isBlank() && keywords.size() < 6) {
            keywords.add(clip(ocr.trim(), 36));
          }
        }
        frames += seg.evidenceFrames().size();
      }
      entries.add(
          new DocumentAgentDtos.DirectoryEntry(start, end, excerpt.toString(), keywords, frames));
    }
    return entries;
  }

  public List<VideoChunk> ensureChunks(Long mediaId, VideoContext context) {
    if (context == null || context.segments().isEmpty()) return List.of();
    return resolveChunks(mediaId, context.segments());
  }

  public VideoContext refineForCritique(
      Long mediaId,
      VideoContext fullContext,
      VideoContext selectedContext,
      AgentState.CriticResult critique) {
    Map<String, VideoContext.VideoSegment> segments = new LinkedHashMap<>();
    List<Long> requiredTimestamps = critique == null ? List.of() : critique.requiredTimestamps();
    fullContext.segments().stream()
        .filter(s -> requiredTimestamps.stream().anyMatch(t -> t >= s.startMs() && t < s.endMs()))
        .forEach(s -> segments.put(segmentKey(s), s));
    fullContext.segments().stream()
        .filter(
            segment ->
                requiredTimestamps.stream().anyMatch(timestamp -> nearSegment(timestamp, segment)))
        .forEach(segment -> segments.put(segmentKey(segment), segment));

    String critiqueQuery = critiqueQuery(fullContext.userGoal(), critique);
    VideoContext retryContext =
        selectRelevant(
            mediaId, new VideoContext(fullContext.source(), critiqueQuery, fullContext.segments()));
    retryContext.segments().forEach(segment -> segments.putIfAbsent(segmentKey(segment), segment));
    selectedContext
        .segments()
        .forEach(segment -> segments.putIfAbsent(segmentKey(segment), segment));
    return withinBudget(fullContext, new ArrayList<>(segments.values()));
  }

  private String critiqueQuery(String goal, AgentState.CriticResult critique) {
    if (critique == null) return goal;
    return String.join(
        "\n",
        goal,
        String.join(" ", critique.feedback() == null ? List.of() : critique.feedback()),
        String.join(
            " ",
            critique.missingRequirements() == null ? List.of() : critique.missingRequirements()),
        String.join(
            " ", critique.unsupportedClaims() == null ? List.of() : critique.unsupportedClaims()));
  }

  private String segmentKey(VideoContext.VideoSegment segment) {
    return segment.startMs() + ":" + segment.endMs();
  }

  private VideoContext withinBudget(
      VideoContext context, List<VideoContext.VideoSegment> candidates) {
    List<VideoContext.VideoSegment> selected = new ArrayList<>();
    int usedChars = 0;
    for (VideoContext.VideoSegment segment : candidates) {
      int segmentChars =
          segment.transcript().length()
              + segment.ocrTexts().stream().mapToInt(String::length).sum();
      if (usedChars + segmentChars > maxContextChars) {
        if (!selected.isEmpty()) continue;
        String speech = clip(segment.transcript(), maxContextChars);
        var ocr = new ArrayList<String>();
        int left = maxContextChars - speech.length();
        for (String line : segment.ocrTexts()) {
          if (left <= 0) break;
          String cut = clip(line, left);
          ocr.add(cut);
          left -= cut.length();
        }
        selected.add(
            new VideoContext.VideoSegment(
                segment.startMs(), segment.endMs(), speech, ocr, segment.evidenceFrames()));
        usedChars = maxContextChars - left;
        telemetry.incrementCurrent("contextSegmentsClipped", 1);
        break;
      }
      selected.add(segment);
      usedChars += segmentChars;
    }
    telemetry.incrementCurrent("contextSegmentsDropped", candidates.size() - selected.size());
    telemetry.valueCurrent("contextChars", usedChars);
    selected.sort(Comparator.comparingLong(VideoContext.VideoSegment::startMs));
    return new VideoContext(context.source(), context.userGoal(), selected);
  }

  private boolean nearSegment(long timestamp, VideoContext.VideoSegment segment) {
    long margin = Math.max(60_000L, segment.endMs() - segment.startMs());
    return timestamp >= Math.max(0, segment.startMs() - margin)
        && timestamp < segment.endMs() + margin;
  }

  private List<VideoChunk> resolveChunks(Long mediaId, List<VideoContext.VideoSegment> segments) {
    if (mediaId == null) return chunkingService.build(segments);
    List<VideoChunk> chunks = checkpointService.loadChunks(mediaId);
    if (chunks != null && !chunks.isEmpty()) {

      telemetry.incrementCurrent("chunkCheckpointHits", 1);
      return chunks;
    }

    RLock lock = redissonClient.getLock("lock:analysis-chunks:" + mediaId);
    boolean acquired = false;
    try {
      long waitMillis = Math.min(30_000L, AgentExecutionBudget.remainingMillis());
      acquired = lock.tryLock(waitMillis, TimeUnit.MILLISECONDS);
      AgentExecutionBudget.check("知识分块等待");
      if (!acquired) throw new IllegalStateException("视频知识分块正在生成，请稍后重试");
      // Different goals and evidence searches share the same durable chunks.
      chunks = checkpointService.loadChunks(mediaId);
      if (chunks != null && !chunks.isEmpty()) {

        telemetry.incrementCurrent("chunkCheckpointHits", 1);
        return chunks;
      }
      chunks = chunkingService.build(segments);
      checkpointService.saveChunks(mediaId, chunks);
      retrievalService.index(mediaId, chunks);
      return chunks;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("等待视频知识分块时被中断", e);
    } finally {
      if (acquired && lock.isHeldByCurrentThread()) lock.unlock();
    }
  }

  private String clip(String text, int limit) {
    int end = Math.min(text.length(), limit);
    if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) end--;
    return text.substring(0, end);
  }
}
