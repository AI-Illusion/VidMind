package com.example.server.media.vision;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.config.TraceScope;
import com.example.server.dto.VideoContext;
import com.example.server.media.vision.FrameExtractor.CandidateFrame;
import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.AnalysisRuns;
import com.example.server.service.InferenceBlocked;
import com.example.server.utils.AnalysisTaskKeys;
import com.example.server.utils.MinioUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

@Service
public class VisionService {
  private static final Logger log = LoggerFactory.getLogger(VisionService.class);
  private static final String EVIDENCE_OBJECT_PREFIX = "evidence-frames";
  private static final Duration OCR_PARTIAL_CACHE_TTL = Duration.ofHours(24);

  private final FrameExtractor extractor;
  private final VisionModel model;
  private final MinioUtils minioUtils;
  private final AgentTelemetry telemetry;
  private final int concurrency;
  private final StringRedisTemplate redis;
  private final String mediaRevision;

  public VisionService(
      FrameExtractor extractor,
      VisionModel model,
      MinioUtils minioUtils,
      AgentTelemetry telemetry,
      @Value("${ai.vision.concurrency:4}") int concurrency,
      StringRedisTemplate redis,
      @Value("${media.revision:1}") String mediaRevision) {
    this.extractor = extractor;
    this.model = model;
    this.minioUtils = minioUtils;
    this.telemetry = telemetry;
    this.concurrency = Math.max(1, concurrency);
    this.redis = redis;
    this.mediaRevision = mediaRevision;
  }

  public Batch begin(String source, String traceId) {
    return new Batch(cacheKey(source), traceId);
  }

  /** Retry just the failed frames. Append successes to keep existing E*-F* references stable. */
  public VideoContext repairMissing(VideoContext context, String traceId) {
    if (!context.hasMissingFrames()) return context;
    var segments = new ArrayList<VideoContext.VideoSegment>();
    boolean changed = false;
    for (var segment : context.segments()) {
      if (segment.missingOcr().isEmpty()) {
        segments.add(segment);
        continue;
      }
      var text = new ArrayList<>(segment.ocrTexts());
      var times = new ArrayList<>(segment.ocrTimes());
      while (times.size() < text.size()) times.add(segment.startMs());
      var missing = new ArrayList<Long>();
      for (long at : segment.missingOcr()) {
        AnalysisRuns.checkControl();
        AgentExecutionBudget.check("补齐缺失画面");
        String recovered;
        try {
          recovered = retryFrame(context, segment, at, traceId);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new java.util.concurrent.CancellationException();
        } catch (IOException | RuntimeException e) {
          AgentExecutionBudget.propagateCancellation(e);
          log.warn("frame_repair_failed at={} cause={}", at, e.getClass().getSimpleName());
          recovered = null;
        }
        if (recovered == null) {
          missing.add(at);
          telemetry.increment(traceId, "ocrUnresolved", 1);
          continue;
        }
        changed = true;
        telemetry.increment(traceId, "ocrRecovered", 1);
        if (!recovered.isBlank()) {
          text.add(recovered);
          times.add(at);
        }
      }
      segments.add(
          new VideoContext.VideoSegment(
              segment.startMs(),
              segment.endMs(),
              segment.transcript(),
              text,
              segment.evidenceFrames(),
              segment.speechParts(),
              times,
              missing));
    }
    return changed
        ? new VideoContext(context.source(), context.userGoal(), segments, context.durationMs())
        : context;
  }

  private String retryFrame(
      VideoContext context, VideoContext.VideoSegment segment, long at, String traceId)
      throws IOException, InterruptedException {
    if (at < segment.startMs() || at >= segment.endMs() || at >= context.timelineEndMs())
      return null;
    var frame = Files.createTempFile("vidmind-repair-", ".jpg");
    try {
      boolean loaded = false;
      for (String entry : segment.evidenceFrames()) {
        if (VideoContext.frameTimestampMs(entry, -1) != at) continue;
        String url = VideoContext.frameObject(entry);
        if (!minioUtils.isManagedFile(url, EVIDENCE_OBJECT_PREFIX)) continue;
        try (var out = Files.newOutputStream(frame)) {
          minioUtils.copyObjectTo(minioUtils.managedObjectName(url, EVIDENCE_OBJECT_PREFIX), out);
          loaded = Files.size(frame) > 0;
        } catch (RuntimeException unavailable) {
          AgentExecutionBudget.propagateCancellation(unavailable);
        }
        if (loaded) break;
      }
      if (!loaded) {
        if (!minioUtils.isManagedFile(context.source())) return null;
        extractor.snapshot(minioUtils.readableSource(context.source()), at, frame);
      }
      AgentExecutionBudget.check("补齐缺失画面");
      telemetry.progress(traceId, "ocrRetries", 1);
      return model.recoverFrame(frame.toFile());
    } finally {
      com.example.server.utils.MediaProcessRunner.deleteTemporaryOutput(frame);
    }
  }

  public void deleteEvidenceFrames(VideoContext context) {
    if (context == null) return;
    deleteEvidenceFrames(
        context.segments().stream()
            .flatMap(segment -> segment.evidenceFrames().stream())
            .distinct()
            .toList());
  }

  private void deleteEvidenceFrames(java.util.Collection<String> frames) {
    frames.stream()
        .map(VideoContext::frameObject)
        .filter(frame -> minioUtils.isManagedFile(frame, EVIDENCE_OBJECT_PREFIX))
        .distinct()
        .forEach(
            frame -> {
              try {
                minioUtils.removeFile(frame);
              } catch (RuntimeException e) {
                log.warn("evidence_frame_cleanup_failed frame={}", frame, e);
              }
            });
  }

  private boolean isReusableUploadedFrame(String frameUrl) {
    if (frameUrl == null || frameUrl.isBlank() || frameUrl.startsWith("#")) return false;
    if (!minioUtils.isManagedFile(frameUrl, EVIDENCE_OBJECT_PREFIX)) return false;
    try {
      return minioUtils.objectExists(
          minioUtils.managedObjectName(frameUrl, EVIDENCE_OBJECT_PREFIX));
    } catch (RuntimeException e) {
      return false;
    }
  }

  String cacheKey(String videoPath) {
    if (videoPath == null || videoPath.isBlank()) return null;
    String visionSchema = java.util.Objects.toString(model.schemaKey(), "");
    return "ocr:partial:"
        + AnalysisTaskKeys.goalDigest(
            visionSchema + "|" + mediaRevision + "|" + videoPath.split("[?]", 2)[0]);
  }

  private CachedFrame readOcrPartialCache(String cacheKey, String field, String traceId) {
    if (redis == null || cacheKey == null) return null;
    try {
      Object raw = redis.opsForHash().get(cacheKey, field);
      if (!(raw instanceof String value) || value.isBlank()) return null;
      JSONObject json = JSON.parseObject(value);
      if (json == null) return null;
      return new CachedFrame(json.getString("ocrText"), json.getString("frameUrl"));
    } catch (RuntimeException unavailable) {
      telemetry.increment(traceId, "ocrCacheErrors", 1);
      return null;
    }
  }

  private void writeOcrPartialCache(
      String cacheKey, String field, String ocrText, String frameUrl, String traceId) {
    if (redis == null || cacheKey == null) return;
    try {
      JSONObject payload = new JSONObject();
      payload.put("ocrText", ocrText == null ? "" : ocrText);
      payload.put("frameUrl", frameUrl == null ? "" : frameUrl);
      redis.opsForHash().put(cacheKey, field, payload.toJSONString());
      redis.expire(cacheKey, OCR_PARTIAL_CACHE_TTL);
    } catch (RuntimeException unavailable) {
      telemetry.increment(traceId, "ocrCacheErrors", 1);
    }
  }

  private void deleteOcrPartialCache(String cacheKey, String traceId) {
    if (redis == null || cacheKey == null) return;
    try {
      redis.delete(cacheKey);
    } catch (RuntimeException unavailable) {
      telemetry.increment(traceId, "ocrCacheErrors", 1);
    }
  }

  private record CachedFrame(String ocrText, String frameUrl) {}

  private record FrameOutcome(
      VisualFrame part, boolean failed, RuntimeException fatalError, boolean repairable) {
    FrameOutcome(VisualFrame part, boolean failed, RuntimeException fatalError) {
      this(part, failed, fatalError, false);
    }
  }

  /** Isolates upload ownership and partial results across simultaneous analyses. */
  public final class Batch {
    private final String cacheKey;
    private final String traceId;
    private final java.util.Queue<String> uploadedEvidenceFrames =
        new java.util.concurrent.ConcurrentLinkedQueue<>();

    private Batch(String key, String traceId) {
      this.cacheKey = key;
      this.traceId = traceId;
    }

    public void complete() {
      deleteOcrPartialCache(cacheKey, traceId);
    }

    public void discard() {
      deleteEvidenceFrames(uploadedEvidenceFrames);
    }

    public List<VisualFrame> extract(
        String videoPath, Path frameDir, long durationMs, int frameLimit) throws Exception {
      return process(extractor.extract(videoPath, frameDir, traceId, durationMs, frameLimit));
    }

    List<VisualFrame> process(List<CandidateFrame> candidates) throws Exception {
      long batchStarted = System.nanoTime();
      telemetry.progress(traceId, "ocrTotal", candidates.size());
      if (candidates.isEmpty()) return List.of();

      int effectiveConcurrency = Math.min(concurrency, candidates.size());
      List<FrameOutcome> outcomes =
          effectiveConcurrency <= 1
              ? recognizeFramesSequentially(candidates)
              : recognizeFramesConcurrently(candidates, effectiveConcurrency);

      List<VisualFrame> result = new ArrayList<>();
      int recognizedFrames = 0;
      int failedFrames = 0;
      boolean partial = outcomes.stream().anyMatch(o -> !o.failed());
      for (int i = 0; i < outcomes.size(); i++) {
        FrameOutcome outcome = outcomes.get(i);
        if (partial
            && outcome.failed()
            && outcome.part() != null
            && outcome.fatalError() == null
            && outcome.repairable()) {
          AnalysisRuns.checkControl();
          var candidate = candidates.get(i);
          var original = outcome.part();
          try {
            telemetry.progress(traceId, "ocrRetries", 1);
            String recovered = model.recoverFrame(candidate.file().toFile());
            if (recovered != null) {
              var part = new VisualFrame(original.timestampMs(), recovered, original.reference());
              writeOcrPartialCache(
                  cacheKey, candidate.cacheField(), recovered, part.reference(), traceId);
              outcome = new FrameOutcome(part, false, null);
              telemetry.progress(traceId, "ocrFailed", -1);
              telemetry.progress(traceId, "ocrDone", 1);
              telemetry.increment(traceId, "ocrRecovered", 1);
            }
          } catch (java.io.IOException unresolved) {
            telemetry.increment(traceId, "ocrUnresolved", 1);
          }
        }
        if (outcome.fatalError() != null) throw outcome.fatalError();
        if (outcome.failed()) {
          failedFrames++;
          if (outcome.part() != null) result.add(outcome.part());
        } else if (outcome.part() != null) {
          recognizedFrames++;
          result.add(outcome.part());
        }
      }
      log.info(
          "ocr_batch_completed uniqueFrames={} concurrency={} recognized={} failed={} durationMs={}",
          candidates.size(),
          effectiveConcurrency,
          recognizedFrames,
          failedFrames,
          TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - batchStarted));
      if (recognizedFrames == 0 && failedFrames > 0) {
        throw new IllegalStateException("所有 OCR 关键帧均处理失败");
      }
      return result;
    }

    private List<FrameOutcome> recognizeFramesSequentially(List<CandidateFrame> candidates)
        throws Exception {
      List<FrameOutcome> outcomes = new ArrayList<>(candidates.size());
      for (CandidateFrame candidate : candidates) {
        if (Thread.currentThread().isInterrupted())
          throw new InterruptedException("OCR interrupted");
        FrameOutcome outcome = recognizeAndUploadFrame(candidate);
        if (outcome.fatalError() != null) throw outcome.fatalError();
        outcomes.add(outcome);
      }
      return outcomes;
    }

    private List<FrameOutcome> recognizeFramesConcurrently(
        List<CandidateFrame> candidates, int effectiveConcurrency) throws Exception {
      Long deadlineNanos = AgentExecutionBudget.captureDeadlineNanos();
      String traceparent = TraceScope.current();
      Semaphore permits = new Semaphore(effectiveConcurrency);
      AtomicBoolean aborted = new AtomicBoolean();
      var fatal = new java.util.concurrent.atomic.AtomicReference<RuntimeException>();
      List<Future<FrameOutcome>> futures = new ArrayList<>(candidates.size());
      try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
        for (CandidateFrame candidate : candidates) {
          futures.add(
              executor.submit(
                  () -> {
                    permits.acquire();
                    try (var budget = AgentExecutionBudget.inherit(deadlineNanos);
                        var trace = telemetry.bindScope(traceId);
                        var mdc = TraceScope.propagate(traceparent)) {
                      if (fatal.get() != null) throw fatal.get();
                      if (aborted.get() || Thread.currentThread().isInterrupted()) {
                        throw new InterruptedException("OCR interrupted");
                      }
                      FrameOutcome outcome = recognizeAndUploadFrame(candidate);
                      if (outcome.fatalError() != null)
                        fatal.compareAndSet(null, outcome.fatalError());
                      return outcome;
                    } finally {
                      permits.release();
                    }
                  }));
        }
        List<FrameOutcome> outcomes = new ArrayList<>(candidates.size());
        for (Future<FrameOutcome> future : futures) {
          try {
            FrameOutcome outcome = future.get();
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
            throw new IllegalStateException("OCR 并发关键帧处理异常", cause);
          }
        }
        return outcomes;
      }
    }

    private FrameOutcome recognizeAndUploadFrame(CandidateFrame candidate)
        throws InterruptedException {
      var outcome = processFrame(candidate);
      telemetry.progress(traceId, outcome.failed() ? "ocrFailed" : "ocrDone", 1);
      return outcome;
    }

    private FrameOutcome processFrame(CandidateFrame candidate) throws InterruptedException {
      String field = candidate.cacheField();
      CachedFrame cached = readOcrPartialCache(cacheKey, field, traceId);
      if (cached != null) {
        telemetry.increment(traceId, "ocrCacheHits", 1);
        String frameUrl = cached.frameUrl();
        if (isReusableUploadedFrame(frameUrl)) {
          uploadedEvidenceFrames.add(frameUrl);
          return new FrameOutcome(
              new VisualFrame(candidate.timestampMs(), cached.ocrText(), frameUrl), false, null);
        }
        String reuploaded = uploadEvidenceFrame(candidate);
        writeOcrPartialCache(cacheKey, field, cached.ocrText(), reuploaded, traceId);
        return new FrameOutcome(
            new VisualFrame(candidate.timestampMs(), cached.ocrText(), reuploaded), false, null);
      }

      String ocrText;
      try {
        telemetry.increment(traceId, "ocrCalls", 1);
        ocrText = model.extractText(candidate.file().toFile());
      } catch (InferenceBlocked | AgentExecutionBudget.DeadlineExceededException e) {
        return new FrameOutcome(null, true, e);
      } catch (RuntimeException e) {
        if (Thread.currentThread().isInterrupted())
          throw new InterruptedException("OCR interrupted");
        AgentExecutionBudget.propagateCancellation(e);
        telemetry.increment(traceId, "ocrFrameFailures", 1);
        log.warn(
            "ocr_frame_failed frame={} timestampMs={}",
            candidate.file().getFileName(),
            candidate.timestampMs(),
            e);
        // Still preserve the frame image (without caching empty OCR text) so Agent can inspect it
        // later if needed, while keeping failedFrames accurate for all-failed detection.
        String fallbackUrl = uploadEvidenceFrame(candidate);
        return new FrameOutcome(
            new VisualFrame(candidate.timestampMs(), null, fallbackUrl),
            true,
            null,
            model.canRepair(e));
      }
      String frameUrl = uploadEvidenceFrame(candidate);
      writeOcrPartialCache(cacheKey, field, ocrText == null ? "" : ocrText, frameUrl, traceId);
      return new FrameOutcome(
          new VisualFrame(candidate.timestampMs(), ocrText == null ? "" : ocrText, frameUrl),
          false,
          null);
    }

    private String uploadEvidenceFrame(CandidateFrame candidate) {
      try {
        String frameUrl =
            minioUtils.uploadLocalFile(
                candidate.file().toFile(),
                candidate.file().getFileName().toString(),
                EVIDENCE_OBJECT_PREFIX);
        uploadedEvidenceFrames.add(frameUrl);
        return frameUrl;
      } catch (Exception e) {
        telemetry.increment(traceId, "frameUploadFailures", 1);
        log.warn(
            "evidence_frame_upload_failed frame={} timestampMs={}",
            candidate.file().getFileName(),
            candidate.timestampMs(),
            e);
        return "#timestampMs=" + candidate.timestampMs();
      }
    }

    private void cancelAll(List<? extends Future<?>> futures) {
      for (Future<?> future : futures) {
        if (!future.isDone()) future.cancel(true);
      }
    }
  }
}
