package com.example.server.service;

import com.example.server.config.TraceScope;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** 将长视频整理成可持久化、可检索的五分钟知识块。 */
@Service
public class VideoChunkingService {

  private static final Logger log = LoggerFactory.getLogger(VideoChunkingService.class);
  private static final long CHUNK_MS = 5 * 60 * 1000L;
  private static final int DEFAULT_CONCURRENCY = 4;

  private final DeepSeekUtils deepSeekUtils;
  private final EmbeddingUtils embeddingUtils;
  private final AgentTelemetry telemetry;
  private final int concurrency;

  public VideoChunkingService(
      DeepSeekUtils deepSeekUtils, EmbeddingUtils embeddingUtils, AgentTelemetry telemetry) {
    this(deepSeekUtils, embeddingUtils, telemetry, DEFAULT_CONCURRENCY);
  }

  @Autowired
  public VideoChunkingService(
      DeepSeekUtils deepSeekUtils,
      EmbeddingUtils embeddingUtils,
      AgentTelemetry telemetry,
      @Value("${ai.chunk.concurrency:4}") int concurrency) {
    this.deepSeekUtils = deepSeekUtils;
    this.embeddingUtils = embeddingUtils;
    this.telemetry = telemetry;
    this.concurrency = Math.max(1, concurrency);
  }

  public List<VideoChunk> build(List<VideoContext.VideoSegment> segments) {
    if (segments.isEmpty()) return List.of();

    List<VideoContext.VideoSegment> orderedSegments =
        segments.stream()
            .filter(Objects::nonNull)
            .sorted(Comparator.comparingLong(VideoContext.VideoSegment::startMs))
            .toList();
    if (orderedSegments.isEmpty()) return List.of();

    List<ChunkWindow> windows = new ArrayList<>();
    int cursor = 0;
    while (cursor < orderedSegments.size()) {
      long start = orderedSegments.get(cursor).startMs() / CHUNK_MS * CHUNK_MS;
      long end = start + CHUNK_MS;
      int first = cursor;
      while (cursor < orderedSegments.size() && orderedSegments.get(cursor).startMs() < end) {
        cursor++;
      }
      windows.add(new ChunkWindow(start, end, List.copyOf(orderedSegments.subList(first, cursor))));
    }

    long started = System.nanoTime();
    int effectiveConcurrency = Math.min(concurrency, windows.size());
    List<VideoChunk> chunks =
        effectiveConcurrency <= 1
            ? windows.stream().map(this::buildWindow).toList()
            : buildConcurrently(windows, effectiveConcurrency);
    log.info(
        "chunk_batch_completed chunks={} concurrency={} durationMs={}",
        windows.size(),
        effectiveConcurrency,
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    return chunks;
  }

  private List<VideoChunk> buildConcurrently(List<ChunkWindow> windows, int effectiveConcurrency) {
    Long deadlineNanos = AgentExecutionBudget.captureDeadlineNanos();
    String traceId = telemetry.currentTraceId();
    String traceparent = TraceScope.current();
    Semaphore permits = new Semaphore(effectiveConcurrency);
    AtomicBoolean aborted = new AtomicBoolean();
    List<Future<VideoChunk>> futures = new ArrayList<>(windows.size());
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (ChunkWindow window : windows) {
        futures.add(
            executor.submit(
                () -> {
                  permits.acquire();
                  try (var budget = AgentExecutionBudget.inherit(deadlineNanos);
                      var trace = telemetry.bindScope(traceId);
                      var mdc = TraceScope.propagate(traceparent)) {
                    if (aborted.get() || Thread.currentThread().isInterrupted()) {
                      throw new java.util.concurrent.CancellationException("任务已取消");
                    }
                    return buildWindow(window);
                  } catch (RuntimeException e) {
                    aborted.set(true);
                    throw e;
                  } finally {
                    permits.release();
                  }
                }));
      }
      List<VideoChunk> chunks = new ArrayList<>(windows.size());
      for (Future<VideoChunk> future : futures) {
        try {
          chunks.add(future.get());
        } catch (InterruptedException e) {
          aborted.set(true);
          cancelAll(futures);
          Thread.currentThread().interrupt();
          throw new java.util.concurrent.CancellationException("任务已取消");
        } catch (ExecutionException e) {
          aborted.set(true);
          cancelAll(futures);
          Throwable cause = e.getCause();
          AgentExecutionBudget.propagateCancellation(cause);
          if (cause instanceof RuntimeException runtime) throw runtime;
          throw new IllegalStateException("视频知识分块构建失败", cause);
        }
      }
      return chunks;
    }
  }

  private VideoChunk buildWindow(ChunkWindow window) {
    VideoChunk.ChunkSummary summary = summarize(window.rawSegments());
    List<String> keywords = normalizeTexts(summary.keywords());
    String embeddingText = summary.segmentSummary() + "\n" + String.join(" ", keywords);
    return new VideoChunk(
        window.start(),
        window.end(),
        summary.segmentSummary(),
        keywords,
        window.rawSegments(),
        embed(embeddingText));
  }

  private void cancelAll(List<? extends Future<?>> futures) {
    for (Future<?> future : futures) {
      if (!future.isDone()) future.cancel(true);
    }
  }

  private record ChunkWindow(long start, long end, List<VideoContext.VideoSegment> rawSegments) {}

  private VideoChunk.ChunkSummary summarize(List<VideoContext.VideoSegment> segments) {
    try {
      return deepSeekUtils.summarizeChunk(segments);
    } catch (RuntimeException e) {
      AgentExecutionBudget.propagateCancellation(e);
      telemetry.incrementCurrent("summaryFallbacks", 1);
      String rawText =
          segments.stream()
              .map(
                  segment ->
                      segment.transcript()
                          + " "
                          + String.join(" ", normalizeTexts(segment.ocrTexts())))
              .filter(text -> !text.isBlank())
              .collect(java.util.stream.Collectors.joining(" "));
      String summary = rawText.length() <= 500 ? rawText : rawText.substring(0, 500);
      return new VideoChunk.ChunkSummary(summary, List.of());
    }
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

  private List<String> normalizeTexts(List<String> values) {
    if (values == null) return List.of();
    return values.stream()
        .filter(Objects::nonNull)
        .map(String::trim)
        .filter(value -> !value.isBlank())
        .distinct()
        .toList();
  }
}
