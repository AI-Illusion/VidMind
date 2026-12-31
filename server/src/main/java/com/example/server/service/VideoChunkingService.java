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

/** 将长视频整理成可持久化、可检索的主题知识块。 */
@Service
public class VideoChunkingService {

  private static final Logger log = LoggerFactory.getLogger(VideoChunkingService.class);
  private static final long MAX_SPAN_MS = 8 * 60 * 1000L;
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
    int first = 0;
    for (int i = 1; i <= orderedSegments.size(); i++) {
      var previous = orderedSegments.get(i - 1);
      boolean last = i == orderedSegments.size();
      var next = last ? null : orderedSegments.get(i);
      boolean gap = !last && next.startMs() - previous.endMs() > 15000;
      if (!last
          && !gap
          && next.endMs() - orderedSegments.get(first).startMs() <= MAX_SPAN_MS
          && !topicChange(previous, next)) continue;
      // A boundary segment is shared only across continuous speech; citations use original times.
      windows.add(
          new ChunkWindow(
              orderedSegments.get(first).startMs(),
              previous.endMs(),
              List.copyOf(orderedSegments.subList(first, i))));
      first = (!gap && i - first >= 3) ? i - 1 : i;
    }

    long started = System.nanoTime();
    telemetry.progress(telemetry.currentTraceId(), "chunkTotal", windows.size());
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

  private static boolean topicChange(VideoContext.VideoSegment a, VideoContext.VideoSegment b) {
    var left = terms(a);
    var right = terms(b);
    if (left.isEmpty() || right.isEmpty()) return false;
    int size = Math.min(left.size(), right.size());
    left.retainAll(right);
    double overlap = (double) left.size() / size;
    boolean pause = a.transcript().matches("(?s).*[。！？.!?]$") || b.startMs() - a.endMs() > 1200;
    boolean scene = !b.evidenceFrames().isEmpty() && !a.ocrTexts().equals(b.ocrTexts());
    return overlap < 0.08 && (pause || scene) || overlap < 0.20 && pause && scene;
  }

  private static java.util.Set<String> terms(VideoContext.VideoSegment s) {
    String text =
        (s.transcript() + String.join("", s.ocrTexts()))
            .toLowerCase(java.util.Locale.ROOT)
            .replaceAll("[^\\p{L}\\p{N}]", "");
    var grams = new java.util.HashSet<String>();
    for (int i = 1; i < text.length(); i++) grams.add(text.substring(i - 1, i + 1));
    return grams;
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
    var chunk =
        new VideoChunk(
            window.start(),
            window.end(),
            summary.segmentSummary(),
            keywords,
            window.rawSegments(),
            embed(embeddingText));
    telemetry.progress(telemetry.currentTraceId(), "chunkDone", 1);
    return chunk;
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
