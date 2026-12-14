package com.example.server.service;

import com.example.server.config.TraceScope;
import com.example.server.dto.TranscriptSegment;
import com.example.server.utils.AliyunAsrUtils;
import com.example.server.utils.MediaProcessRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

@Service
public class SegmentedTranscriptionService {

  private static final Logger log = LoggerFactory.getLogger(SegmentedTranscriptionService.class);
  private static final long SEGMENT_MS = 60_000L;
  private static final Pattern AUDIO_PART = Pattern.compile("audio_[0-9]+\\.mp3");

  private final AliyunAsrUtils aliyunAsrUtils;
  private final AgentTelemetry telemetry;
  private final MediaProcessRunner processes;

  private final org.springframework.data.redis.core.StringRedisTemplate redis;
  private final String model;
  private final int concurrency;

  public SegmentedTranscriptionService(
      org.springframework.data.redis.core.StringRedisTemplate redis,
      String model,
      AliyunAsrUtils aliyunAsrUtils,
      AgentTelemetry telemetry,
      MediaProcessRunner processes) {
    this(redis, model, aliyunAsrUtils, telemetry, processes, 1);
  }

  @Autowired
  public SegmentedTranscriptionService(
      org.springframework.data.redis.core.StringRedisTemplate redis,
      @Value("${ai.asr.model}") String model,
      AliyunAsrUtils aliyunAsrUtils,
      AgentTelemetry telemetry,
      MediaProcessRunner processes,
      @Value("${ai.asr.concurrency:4}") int concurrency) {
    this.redis = redis;
    this.model = model;
    this.aliyunAsrUtils = aliyunAsrUtils;
    this.telemetry = telemetry;
    this.processes = processes;
    this.concurrency = Math.max(1, concurrency);
  }

  public List<TranscriptSegment> transcribe(String videoPath, Path audioDir, String traceId)
      throws Exception {
    Files.createDirectories(audioDir);
    Path outputPattern = audioDir.resolve("audio_%03d.mp3");
    processes.ffmpeg(
        List.of(
            "-y",
            "-i",
            videoPath,
            "-vn",
            "-acodec",
            "libmp3lame",
            "-f",
            "segment",
            "-segment_time",
            "60",
            "-reset_timestamps",
            "1",
            outputPattern.toString()),
        null,
        Duration.ofMinutes(15));

    List<Path> audioFiles;
    try (var paths = Files.list(audioDir)) {
      audioFiles =
          paths
              .filter(Files::isRegularFile)
              .filter(path -> AUDIO_PART.matcher(path.getFileName().toString()).matches())
              .sorted(Comparator.comparingInt(this::segmentIndex))
              .toList();
    }

    String cacheKey =
        "asr:partial:"
            + com.example.server.utils.AnalysisTaskKeys.goalDigest(
                model + "|" + videoPath.split("[?]", 2)[0]);
    long batchStarted = System.nanoTime();
    int effectiveConcurrency = Math.min(concurrency, Math.max(1, audioFiles.size()));
    List<SegmentOutcome> outcomes =
        effectiveConcurrency <= 1
            ? transcribeSequentially(audioFiles, cacheKey, traceId)
            : transcribeConcurrently(audioFiles, cacheKey, traceId, effectiveConcurrency);

    List<TranscriptSegment> result = new ArrayList<>();
    var missing = new java.util.ArrayList<Long>();
    int failedSegments = 0;
    RuntimeException lastSegmentError = null;
    for (SegmentOutcome outcome : outcomes) {
      if (outcome.fatalError() != null) {
        throw outcome.fatalError();
      }
      if (outcome.error() != null) {
        missing.add(outcome.segmentIndex());
        failedSegments++;
        lastSegmentError = outcome.error();
      } else if (outcome.text() != null && !outcome.text().isBlank()) {
        result.add(
            new TranscriptSegment(
                outcome.segmentIndex() * SEGMENT_MS,
                (outcome.segmentIndex() + 1) * SEGMENT_MS,
                outcome.text()));
      }
    }
    log.info(
        "asr_batch_completed segments={} concurrency={} succeeded={} failed={} durationMs={}",
        audioFiles.size(),
        effectiveConcurrency,
        result.size(),
        failedSegments,
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - batchStarted));
    if (result.isEmpty() && failedSegments > 0) {
      // 必须带上 cause：AliyunAsrUtils 已经区分了「429/5xx 可重试」与「4xx 请求本身有问题」，
      // 这里若丢掉原因，消费者只能看到一个笼统的 IllegalStateException，
      // 于是参数错误也会被当成抖动反复重试整条 ASR+LLM 流水线。
      throw new IllegalStateException("所有 ASR 分片均处理失败", lastSegmentError);
    }
    if (!missing.isEmpty()) throw new IncompleteTranscript(missing, result, lastSegmentError);
    try {
      redis.delete(cacheKey);
    } catch (RuntimeException unavailable) {
      telemetry.increment(traceId, "asrCacheErrors", 1);
    }
    return result;
  }

  private List<SegmentOutcome> transcribeSequentially(
      List<Path> audioFiles, String cacheKey, String traceId) throws Exception {
    List<SegmentOutcome> outcomes = new ArrayList<>(audioFiles.size());
    for (int i = 0; i < audioFiles.size(); i++) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException("ASR interrupted");
      SegmentOutcome outcome = transcribeSegment(audioFiles.get(i), i, cacheKey, traceId);
      if (outcome.fatalError() != null) throw outcome.fatalError();
      outcomes.add(outcome);
    }
    return outcomes;
  }

  private List<SegmentOutcome> transcribeConcurrently(
      List<Path> audioFiles, String cacheKey, String traceId, int effectiveConcurrency)
      throws Exception {
    Long deadlineNanos = AgentExecutionBudget.captureDeadlineNanos();
    String traceparent = TraceScope.current();
    Semaphore permits = new Semaphore(effectiveConcurrency);
    AtomicBoolean aborted = new AtomicBoolean();
    List<Future<SegmentOutcome>> futures = new ArrayList<>(audioFiles.size());
    try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < audioFiles.size(); i++) {
        final int order = i;
        final Path audioFile = audioFiles.get(i);
        futures.add(
            executor.submit(
                () -> {
                  permits.acquire();
                  try (var budget = AgentExecutionBudget.inherit(deadlineNanos);
                      var trace = telemetry.bindScope(traceId);
                      var mdc = TraceScope.propagate(traceparent)) {
                    if (aborted.get() || Thread.currentThread().isInterrupted()) {
                      throw new InterruptedException("ASR interrupted");
                    }
                    SegmentOutcome outcome = transcribeSegment(audioFile, order, cacheKey, traceId);
                    if (outcome.fatalError() != null) aborted.set(true);
                    return outcome;
                  } finally {
                    permits.release();
                  }
                }));
      }
      List<SegmentOutcome> outcomes = new ArrayList<>(audioFiles.size());
      for (Future<SegmentOutcome> future : futures) {
        try {
          SegmentOutcome outcome = future.get();
          if (outcome.fatalError() != null) {
            aborted.set(true);
            cancelAll(futures);
            throw outcome.fatalError();
          }
          outcomes.add(outcome);
        } catch (InterruptedException e) {
          aborted.set(true);
          cancelAll(futures);
          Thread.currentThread().interrupt();
          throw e;
        } catch (ExecutionException e) {
          aborted.set(true);
          cancelAll(futures);
          Throwable cause = e.getCause();
          if (cause instanceof InterruptedException interrupted) throw interrupted;
          if (cause instanceof RuntimeException runtime) throw runtime;
          if (cause instanceof Exception checked) throw checked;
          throw new IllegalStateException("ASR 并发分片执行异常", cause);
        }
      }
      return outcomes;
    }
  }

  private SegmentOutcome transcribeSegment(
      Path audioFile, int order, String cacheKey, String traceId) throws Exception {
    long segmentIndex = segmentIndex(audioFile);
    try {
      String field = segmentIndex + ":" + digest(audioFile);
      String text = null;
      try {
        Object cached = redis.opsForHash().get(cacheKey, field);
        if (cached instanceof String value) text = value;
      } catch (RuntimeException unavailable) {
        telemetry.increment(traceId, "asrCacheErrors", 1);
      }
      if (text == null) {
        telemetry.increment(traceId, "asrCalls", 1);
        text = aliyunAsrUtils.audioToText(audioFile.toString());
        if (text != null && !text.isBlank()) {
          try {
            redis.opsForHash().put(cacheKey, field, text);
            redis.expire(cacheKey, java.time.Duration.ofHours(2));
          } catch (RuntimeException unavailable) {
            telemetry.increment(traceId, "asrCacheErrors", 1);
          }
        }
      } else {
        telemetry.increment(traceId, "asrCacheHits", 1);
      }
      return new SegmentOutcome(segmentIndex, text, null, null);
    } catch (RuntimeException e) {
      if (e instanceof IllegalArgumentException
          || e instanceof AgentExecutionBudget.DeadlineExceededException) {
        return new SegmentOutcome(segmentIndex, null, null, e);
      }
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException("ASR interrupted");
      telemetry.increment(traceId, "asrSegmentFailures", 1);
      log.warn("asr_segment_failed segment={} file={}", order, audioFile.getFileName(), e);
      return new SegmentOutcome(segmentIndex, null, e, null);
    }
  }

  private void cancelAll(List<? extends Future<?>> futures) {
    for (Future<?> future : futures) {
      if (!future.isDone()) future.cancel(true);
    }
  }

  private record SegmentOutcome(
      long segmentIndex, String text, RuntimeException error, RuntimeException fatalError) {}

  private int segmentIndex(Path file) {
    String name = file.getFileName().toString();
    return Integer.parseInt(name.substring("audio_".length(), name.length() - ".mp3".length()));
  }

  public String transcribeToText(String videoPath) {
    Path workDir =
        Path.of(System.getProperty("java.io.tmpdir"), "transcription-" + UUID.randomUUID());
    try {
      var meta = processes.probe(videoPath);
      if (!meta.hasAudio()) throw new IllegalArgumentException("视频没有音轨");
      try {
        return transcribe(videoPath, workDir, null).stream()
            .map(TranscriptSegment::text)
            .filter(text -> !text.isBlank())
            .collect(java.util.stream.Collectors.joining("\n"));
      } catch (IncompleteTranscript partial) {
        partial.durationMs = meta.durationMs();
        throw partial;
      }
    } catch (IncompleteTranscript partial) {
      throw partial;
    } catch (Exception e) {
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      throw new IllegalStateException("视频转写失败", e);
    } finally {
      deleteDirectory(workDir);
    }
  }

  private void deleteDirectory(Path directory) {
    if (!Files.exists(directory)) return;
    try (var paths = Files.walk(directory)) {
      paths
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception e) {
                  log.warn("transcription_temporary_file_cleanup_failed path={}", path, e);
                }
              });
    } catch (Exception e) {
      log.warn("transcription_temporary_directory_cleanup_failed path={}", directory, e);
    }
  }

  public static class IncompleteTranscript extends IllegalStateException {
    private final List<Long> missing;

    private final List<TranscriptSegment> recognized;
    private long durationMs = Long.MAX_VALUE;

    IncompleteTranscript(List<Long> missing, List<TranscriptSegment> recognized, Throwable error) {
      super("部分转写失败，缺失分钟片段 " + missing + "，请重试", error);
      this.recognized = List.copyOf(recognized);
      this.missing = List.copyOf(missing);
    }

    public String display() {
      return display(durationMs);
    }

    String display(long durationMs) {
      String gaps =
          missing.stream()
              .map(
                  i ->
                      (i * 60)
                          + "–"
                          + Math.min(
                              (i + 1) * 60,
                              (durationMs == Long.MAX_VALUE
                                  ? Long.MAX_VALUE
                                  : (durationMs + 999) / 1000))
                          + " 秒")
              .collect(java.util.stream.Collectors.joining("、"));
      return "部分转写，缺失 "
          + gaps
          + "。重新提取时优先补录缺片。\n\n"
          + recognized.stream()
              .map(s -> "[" + s.startMs() / 1000 + " 秒] " + s.text())
              .collect(java.util.stream.Collectors.joining("\n"));
    }

    public List<Long> missing() {
      return missing;
    }
  }

  private static String digest(Path audio) throws Exception {
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    try (var in = new java.security.DigestInputStream(Files.newInputStream(audio), digest)) {
      in.transferTo(java.io.OutputStream.nullOutputStream());
    }
    return java.util.HexFormat.of().formatHex(digest.digest());
  }
}
