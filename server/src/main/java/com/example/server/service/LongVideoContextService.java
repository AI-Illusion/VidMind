package com.example.server.service;

import com.example.server.dto.DirectoryEntry;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.stereotype.Service;

@Service
public class LongVideoContextService {

  private final AgentTelemetry telemetry;
  private final AgentCheckpointService checkpointService;
  private final VideoChunkingService chunkingService;
  private final VideoEvidenceRetrievalService retrievalService;
  private final RedissonClient redissonClient;

  public LongVideoContextService(
      AgentTelemetry telemetry,
      AgentCheckpointService checkpointService,
      VideoChunkingService chunkingService,
      VideoEvidenceRetrievalService retrievalService,
      RedissonClient redissonClient) {
    this.telemetry = telemetry;
    this.checkpointService = checkpointService;
    this.chunkingService = chunkingService;
    this.retrievalService = retrievalService;
    this.redissonClient = redissonClient;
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

  /** A follow-up never rebuilds summaries, embeddings or a persistent index. */
  List<VideoEvidenceHit> searchForFollowUp(Long id, VideoContext context) {
    if (context.segments().isEmpty()) return List.of();
    var chunks = checkpointService.loadChunks(id);
    if (chunks == null || chunks.isEmpty()) {
      chunks =
          context.segments().stream()
              .map(
                  s ->
                      new VideoChunk(
                          s.startMs(),
                          s.endMs(),
                          ToolArguments.clip(s.transcript(), 500),
                          List.of(),
                          List.of(s),
                          List.of()))
              .toList();
    } else {
      telemetry.incrementCurrent("chunkCheckpointHits", 1);
    }
    return retrievalService.searchDirect(id, context.userGoal(), chunks);
  }

  public List<VideoEvidenceHit> searchCoverage(Long id, VideoContext context) {
    return retrievalService.coverage(id, context.userGoal(), resolveChunks(id, context.segments()));
  }

  public List<DirectoryEntry> buildDirectory(Long mediaId, VideoContext context) {
    if (context == null || context.segments().isEmpty()) return List.of();
    List<VideoContext.VideoSegment> segments = context.segments();
    if (chunkingService == null || segments.size() == 1) {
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
                    chunk.startTime(),
                    chunk.endTime(),
                    chunk.segmentSummary(),
                    chunk.keywords(),
                    chunk.rawSegments().stream().mapToInt(s -> s.evidenceFrames().size()).sum()))
        .toList();
  }

  private List<DirectoryEntry> buildDirectoryFromSegments(
      List<VideoContext.VideoSegment> segments) {
    // Keep the tail of dense, single-segment clips. The session sizes its own overview.
    return segments.stream()
        .map(
            seg ->
                new DirectoryEntry(
                    seg.startMs(),
                    seg.endMs(),
                    seg.transcript(),
                    seg.ocrTexts(),
                    seg.evidenceFrames().size()))
        .toList();
  }

  public List<VideoChunk> ensureChunks(Long mediaId, VideoContext context) {
    if (context == null || context.segments().isEmpty()) return List.of();
    return resolveChunks(mediaId, context.segments());
  }

  private List<VideoChunk> resolveChunks(Long mediaId, List<VideoContext.VideoSegment> segments) {
    if (mediaId == null) return chunkingService.build(segments);
    List<VideoChunk> chunks = checkpointService.loadChunks(mediaId);
    if (chunks != null && !chunks.isEmpty()) {

      telemetry.incrementCurrent("chunkCheckpointHits", 1);
      return chunks;
    }

    return withChunkLock(
        mediaId,
        () -> {
          var saved = checkpointService.loadChunks(mediaId);
          if (saved != null && !saved.isEmpty()) {
            telemetry.incrementCurrent("chunkCheckpointHits", 1);
            return saved;
          }
          // A search may have captured a degraded snapshot just before the repair committed.
          var current =
              segments.stream().anyMatch(seg -> !seg.missingOcr().isEmpty())
                  ? checkpointService.loadContext(mediaId)
                  : null;
          var built = chunkingService.build(current == null ? segments : current.segments());
          checkpointService.saveChunks(mediaId, built);
          retrievalService.index(mediaId, built);
          return built;
        });
  }

  void replaceRepairedContext(Long mediaId, VideoContext context) {
    withChunkLock(
        mediaId,
        () -> {
          boolean indexed = checkpointService.loadChunks(mediaId) != null;
          checkpointService.saveRepairedContext(mediaId, context);
          if (indexed) retrievalService.invalidateIndex(mediaId);
          return null;
        });
  }

  private <T> T withChunkLock(Long mediaId, java.util.function.Supplier<T> action) {
    RLock lock = redissonClient.getLock("lock:analysis-chunks:" + mediaId);
    boolean acquired = false;
    try {
      long waitMillis = Math.min(30_000L, AgentExecutionBudget.remainingMillis());
      acquired = lock.tryLock(waitMillis, TimeUnit.MILLISECONDS);
      AgentExecutionBudget.check("知识分块等待");
      if (!acquired) throw new IllegalStateException("视频知识分块正在生成，请稍后重试");
      return action.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("等待视频知识分块时被中断", e);
    } finally {
      if (acquired && lock.isHeldByCurrentThread()) lock.unlock();
    }
  }
}
