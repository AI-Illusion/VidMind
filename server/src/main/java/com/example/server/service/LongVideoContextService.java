package com.example.server.service;

import com.example.server.dto.DirectoryEntry;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class LongVideoContextService {

  private static final long SHORT_VIDEO_MS = 5 * 60 * 1000L;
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
        || context.segments().get(context.segments().size() - 1).endMs() <= SHORT_VIDEO_MS) {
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

  public List<VideoEvidenceHit> searchEvidenceDirect(Long mediaId, VideoContext context) {
    if (context.segments().isEmpty()) return List.of();
    List<VideoChunk> chunks = resolveChunks(mediaId, context.segments());
    return retrievalService.searchDirect(mediaId, context.userGoal(), chunks);
  }

  public List<DirectoryEntry> buildDirectory(Long mediaId, VideoContext context) {
    if (context == null || context.segments().isEmpty()) return List.of();
    List<VideoContext.VideoSegment> segments = context.segments();
    long totalEndMs = segments.get(segments.size() - 1).endMs();
    if (totalEndMs <= SHORT_VIDEO_MS || chunkingService == null) {
      return buildDirectoryFromSegments(segments);
    }
    List<VideoChunk> chunks = resolveChunks(mediaId, segments);
    if (chunks == null || chunks.isEmpty()) {
      return buildDirectoryFromSegments(segments);
    }
    return chunks.stream()
        .map(
            chunk ->
                new DirectoryEntry(
                    chunk.startMs(),
                    chunk.endMs(),
                    chunk.segmentSummary(),
                    chunk.keywords(),
                    chunk.rawSegments().stream().mapToInt(s -> s.evidenceFrames().size()).sum()))
        .toList();
  }

  private List<DirectoryEntry> buildDirectoryFromSegments(
      List<VideoContext.VideoSegment> segments) {
    List<DirectoryEntry> entries = new ArrayList<>();
    for (int i = 0; i < segments.size(); i++) {
      List<VideoContext.VideoSegment> group = segments.subList(i, Math.min(i + 1, segments.size()));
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
      entries.add(new DirectoryEntry(start, end, excerpt.toString(), keywords, frames));
    }
    return entries;
  }

  public List<VideoChunk> ensureChunks(Long mediaId, VideoContext context) {
    if (context == null || context.segments().isEmpty()) return List.of();
    return resolveChunks(mediaId, context.segments());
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
