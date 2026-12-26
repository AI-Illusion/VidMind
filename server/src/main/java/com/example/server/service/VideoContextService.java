package com.example.server.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.example.server.config.TraceScope;
import com.example.server.dto.TranscriptSegment;
import com.example.server.dto.VideoContext;
import com.example.server.utils.AnalysisTaskKeys;
import com.example.server.utils.MediaProcessRunner;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.OcrUtils;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

@Service
public class VideoContextService {

  private static final Logger log = LoggerFactory.getLogger(VideoContextService.class);
  private static final String EVIDENCE_OBJECT_PREFIX = "evidence-frames";
  private static final long SEGMENT_MS = 60_000L;
  private static final long FALLBACK_FRAME_INTERVAL_MS = 20_000L;
  private static final int DEFAULT_OCR_CONCURRENCY = 4;
  private static final Duration OCR_PARTIAL_CACHE_TTL = Duration.ofHours(2);
  private static final Pattern PTS_TIME = Pattern.compile("pts_time:([0-9.]+)");

  private final SegmentedTranscriptionService transcriptionService;
  private final OcrUtils ocrUtils;
  private final MinioUtils minioUtils;
  private final ThreadPoolTaskExecutor asrExecutor;
  private final ThreadPoolTaskExecutor ocrExecutor;
  private final AgentTelemetry telemetry;
  private final MediaWorkspaceBudget workspace;
  private final MediaProcessRunner processes;
  private final int ocrConcurrency;
  private final StringRedisTemplate redis;

  public VideoContextService(
      SegmentedTranscriptionService transcriptionService,
      OcrUtils ocrUtils,
      MinioUtils minioUtils,
      ThreadPoolTaskExecutor asrExecutor,
      ThreadPoolTaskExecutor ocrExecutor,
      AgentTelemetry telemetry,
      MediaWorkspaceBudget workspace,
      MediaProcessRunner processes) {
    this(
        transcriptionService,
        ocrUtils,
        minioUtils,
        asrExecutor,
        ocrExecutor,
        telemetry,
        workspace,
        processes,
        DEFAULT_OCR_CONCURRENCY,
        null);
  }

  public VideoContextService(
      SegmentedTranscriptionService transcriptionService,
      OcrUtils ocrUtils,
      MinioUtils minioUtils,
      ThreadPoolTaskExecutor asrExecutor,
      ThreadPoolTaskExecutor ocrExecutor,
      AgentTelemetry telemetry,
      MediaWorkspaceBudget workspace,
      MediaProcessRunner processes,
      int ocrConcurrency) {
    this(
        transcriptionService,
        ocrUtils,
        minioUtils,
        asrExecutor,
        ocrExecutor,
        telemetry,
        workspace,
        processes,
        ocrConcurrency,
        null);
  }

  @Autowired
  public VideoContextService(
      SegmentedTranscriptionService transcriptionService,
      OcrUtils ocrUtils,
      MinioUtils minioUtils,
      @Qualifier("asrExecutor") ThreadPoolTaskExecutor asrExecutor,
      @Qualifier("ocrExecutor") ThreadPoolTaskExecutor ocrExecutor,
      AgentTelemetry telemetry,
      MediaWorkspaceBudget workspace,
      MediaProcessRunner processes,
      @Value("${ai.ocr.concurrency:4}") int ocrConcurrency,
      StringRedisTemplate redis) {
    this.workspace = workspace;
    this.transcriptionService = transcriptionService;
    this.ocrUtils = ocrUtils;
    this.minioUtils = minioUtils;
    this.asrExecutor = asrExecutor;
    this.ocrExecutor = ocrExecutor;
    this.telemetry = telemetry;
    this.processes = processes;
    this.ocrConcurrency = Math.max(1, ocrConcurrency);
    this.redis = redis;
  }

  public VideoContext build(String videoPath, String userGoal) {
    return build(videoPath, userGoal, null);
  }

  public VideoContext build(String videoPath, String userGoal, String traceId) {
    String readableVideoPath = minioUtils.readableSource(videoPath);
    String ocrCacheKey = ocrPartialCacheKey(videoPath);
    Path workDir =
        Path.of(System.getProperty("java.io.tmpdir"), "video-context-" + UUID.randomUUID());
    List<String> uploadedEvidenceFrames = new CopyOnWriteArrayList<>();
    CountDownLatch branchesFinished = new CountDownLatch(2);
    boolean cleanupWorkDir = true;
    MediaWorkspaceBudget.Lease lease = null;
    try {
      long durationMs = processes.probe(readableVideoPath).durationMs();
      lease =
          workspace.acquire(durationMs, Files.getFileStore(workDir.getParent()).getUsableSpace());
      int frameLimit = lease.frames();
      telemetry.increment(traceId, "frameBudget", frameLimit);
      Files.createDirectories(workDir);
      Files.createFile(workDir.resolve(".vidmind-context"));
      // 提交前读取预算，避免到期异常绕过两个已提交分支的取消和清理。
      long remainingMillis = AgentExecutionBudget.remainingMillis();
      Long parentDeadlineNanos = AgentExecutionBudget.captureDeadlineNanos();
      long branchLimitMillis = TimeUnit.MINUTES.toMillis(60);
      long deadline =
          System.nanoTime()
              + TimeUnit.MILLISECONDS.toNanos(Math.min(branchLimitMillis, remainingMillis));
      // 两条分支各跑各的，单路挂掉还能带着另一半信息继续往下走。
      Future<BranchResult<TranscriptSegment>> transcriptFuture =
          submitBranch(
              asrExecutor,
              branchesFinished,
              parentDeadlineNanos,
              traceId,
              () ->
                  transcriptionService.transcribe(
                      readableVideoPath, workDir.resolve("audio"), traceId));
      Future<BranchResult<FramePart>> frameFuture =
          submitBranch(
              ocrExecutor,
              branchesFinished,
              parentDeadlineNanos,
              traceId,
              () ->
                  extractKeyFrames(
                      readableVideoPath,
                      workDir.resolve("frames"),
                      traceId,
                      uploadedEvidenceFrames,
                      durationMs,
                      frameLimit,
                      ocrCacheKey));
      try {
        BranchResult<TranscriptSegment> transcriptResult = awaitBranch(transcriptFuture, deadline);
        BranchResult<FramePart> frameResult = awaitBranch(frameFuture, deadline);
        return finishContext(
            videoPath,
            userGoal,
            traceId,
            transcriptResult,
            frameResult,
            uploadedEvidenceFrames,
            durationMs,
            ocrCacheKey);
      } catch (TimeoutException e) {
        cleanupWorkDir = cancelBranches(branchesFinished, transcriptFuture, frameFuture);
        if (remainingMillis <= branchLimitMillis)
          throw new AgentExecutionBudget.DeadlineExceededException("视频上下文构建已耗尽任务时长预算");
        throw new IllegalStateException("VideoContext 分支处理超过总时间预算", e);
      } catch (InterruptedException e) {
        cleanupWorkDir = cancelBranches(branchesFinished, transcriptFuture, frameFuture);
        Thread.currentThread().interrupt();
        throw new IllegalStateException("VideoContext 构建被中断", e);
      } catch (ExecutionException e) {
        cleanupWorkDir = cancelBranches(branchesFinished, transcriptFuture, frameFuture);
        throw new IllegalStateException("VideoContext 分支执行失败", e.getCause());
      }
    } catch (Exception e) {
      // 仅 ASR 部分分片缺失触发可重试异常时，保留已上传的 OCR 证据帧与部分缓存，避免重试重复计费。
      if (!isIncompleteTranscript(e)) {
        deleteEvidenceFrames(uploadedEvidenceFrames);
      }
      if (e instanceof AgentExecutionBudget.DeadlineExceededException deadline) throw deadline;
      throw new IllegalStateException("VideoContext 构建失败", e);
    } finally {
      var reservation = lease;
      if (cleanupWorkDir) {
        try {
          deleteDirectory(workDir);
        } finally {
          if (reservation != null) reservation.close();
        }
      } else {
        Thread.startVirtualThread(
            () -> {
              try {
                branchesFinished.await();
                deleteEvidenceFrames(uploadedEvidenceFrames);
                deleteDirectory(workDir);
              } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
              } finally {
                if (reservation != null) reservation.close();
              }
            });
      }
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

  private void deleteEvidenceFrames(List<String> frames) {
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

  private VideoContext finishContext(
      String videoPath,
      String userGoal,
      String traceId,
      BranchResult<TranscriptSegment> transcriptResult,
      BranchResult<FramePart> frameResult,
      List<String> uploadedEvidenceFrames,
      long durationMs,
      String ocrCacheKey) {
    if (transcriptResult.error()
        instanceof SegmentedTranscriptionService.IncompleteTranscript partial) throw partial;
    if (transcriptResult.failed() && frameResult.failed()) {
      IllegalStateException failure =
          new IllegalStateException("ASR 和 OCR 分支均失败", transcriptResult.error());
      failure.addSuppressed(frameResult.error());
      throw failure;
    }
    if (transcriptResult.failed()) {
      telemetry.increment(traceId, "asrBranchFailures", 1);
      log.warn("video_context_asr_branch_failed", transcriptResult.error());
    }
    if (frameResult.failed()) {
      telemetry.increment(traceId, "ocrBranchFailures", 1);
      log.warn("video_context_ocr_branch_failed", frameResult.error());
      deleteEvidenceFrames(uploadedEvidenceFrames);
      uploadedEvidenceFrames.clear();
    }
    List<VideoContext.VideoSegment> segments =
        merge(transcriptResult.items(), frameResult.items(), durationMs);
    if (segments.stream()
        .noneMatch(
            s ->
                !s.transcript().isBlank()
                    || !s.ocrTexts().isEmpty()
                    || !s.evidenceFrames().isEmpty()))
      throw new IllegalStateException("视频未解析出有效语音或画面文字");
    if (!frameResult.failed()) {
      deleteOcrPartialCache(ocrCacheKey, traceId);
    }
    return new VideoContext(videoPath, userGoal, segments);
  }

  private <T> Future<BranchResult<T>> submitBranch(
      ThreadPoolTaskExecutor executor,
      CountDownLatch branchesFinished,
      Long parentDeadlineNanos,
      String traceId,
      ThrowingSupplier<List<T>> work) {
    BranchTask<BranchResult<T>> task =
        new BranchTask<>(
            () -> {
              try (var budget = AgentExecutionBudget.inherit(parentDeadlineNanos);
                  var trace = telemetry.bindScope(traceId)) {
                return BranchResult.success(work.get());
              } catch (Exception e) {
                return BranchResult.failure(e);
              }
            },
            branchesFinished);
    try {
      executor.execute(task);
      return task;
    } catch (RuntimeException e) {
      task.cancel(false);
      return CompletableFuture.completedFuture(BranchResult.failure(e));
    }
  }

  // A cancelled queued Future never runs its callable's finally block.
  static final class BranchTask<T> extends FutureTask<T> {
    private final AtomicBoolean claimed = new AtomicBoolean();
    private final CountDownLatch finished;

    BranchTask(Callable<T> work, CountDownLatch finished) {
      super(work);
      this.finished = finished;
    }

    @Override
    public void run() {
      if (!claimed.compareAndSet(false, true)) return;
      try {
        super.run();
      } finally {
        finished.countDown();
      }
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
      boolean cancelled = super.cancel(mayInterruptIfRunning);
      if (cancelled && claimed.compareAndSet(false, true)) finished.countDown();
      return cancelled;
    }
  }

  private <T> BranchResult<T> awaitBranch(Future<BranchResult<T>> future, long deadlineNanos)
      throws InterruptedException, ExecutionException, TimeoutException {
    long remainingNanos = deadlineNanos - System.nanoTime();
    if (remainingNanos <= 0) throw new TimeoutException("VideoContext 总时间预算已耗尽");
    return future.get(remainingNanos, TimeUnit.NANOSECONDS);
  }

  private boolean cancelBranches(CountDownLatch branchesFinished, Future<?>... futures) {
    for (Future<?> future : futures) {
      if (future != null && !future.isDone()) future.cancel(true);
    }
    try {
      return branchesFinished.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private List<FramePart> extractKeyFrames(
      String videoPath,
      Path frameDir,
      String traceId,
      List<String> uploadedEvidenceFrames,
      long durationMs,
      int frameLimit,
      String ocrCacheKey)
      throws Exception {
    Files.createDirectories(frameDir);
    List<Long> timestamps = new ArrayList<>();
    // Spread the bounded frame budget across the entire video, including high-cut footage.
    long minimumIntervalMs = Math.max(1, Math.ceilDiv(durationMs, frameLimit));
    String spacing = java.math.BigDecimal.valueOf(minimumIntervalMs, 3).toPlainString();
    String periodic =
        java.math.BigDecimal.valueOf(Math.max(FALLBACK_FRAME_INTERVAL_MS, minimumIntervalMs), 3)
            .toPlainString();
    runCommand(
        List.of(
            "-y",
            "-i",
            videoPath,
            "-vf",
            "select=eq(n\\,0)+gt(scene\\,0.35)*gte(t-prev_selected_t\\,"
                + spacing
                + ")+gte(t-prev_selected_t\\,"
                + periodic
                + "),scale=w=min(1920\\,iw):h=min(1080\\,ih):force_original_aspect_ratio=decrease,showinfo",
            // 用 -fps_mode 而非 -vsync：后者自 ffmpeg 5.0 起弃用、8.0 起移除，
            // 在 ffmpeg 9 上会直接报 "Unrecognized option 'vsync'" 导致抽帧失败。
            "-fps_mode",
            "vfr",
            "-frames:v",
            Integer.toString(frameLimit),
            frameDir.resolve("frame_%06d.jpg").toString()),
        timestamps);

    List<Path> frameFiles;
    try (var paths = Files.list(frameDir)) {
      frameFiles = paths.filter(Files::isRegularFile).sorted().toList();
    }

    return processKeyFrames(
        frameFiles, timestamps, traceId, uploadedEvidenceFrames, durationMs, ocrCacheKey);
  }

  List<FramePart> processKeyFrames(
      List<Path> frameFiles,
      List<Long> timestamps,
      String traceId,
      List<String> uploadedEvidenceFrames,
      long durationMs)
      throws Exception {
    return processKeyFrames(
        frameFiles, timestamps, traceId, uploadedEvidenceFrames, durationMs, null);
  }

  List<FramePart> processKeyFrames(
      List<Path> frameFiles,
      List<Long> timestamps,
      String traceId,
      List<String> uploadedEvidenceFrames,
      long durationMs,
      String ocrCacheKey)
      throws Exception {
    long batchStarted = System.nanoTime();
    // Pass 1: fast local dHash deduplication preserves chronological order and drops identical
    // frames before dispatching network-bound cloud OCR calls.
    List<CandidateFrame> candidates = new ArrayList<>(frameFiles.size());
    Long previousHash = null;
    int deduplicated = 0;
    for (int i = 0; i < frameFiles.size(); i++) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException("OCR interrupted");
      Path frameFile = frameFiles.get(i);
      long imageHash = differenceHash(frameFile.toFile());
      if (previousHash != null && Long.bitCount(previousHash ^ imageHash) <= 5) {
        deduplicated++;
        continue;
      }
      previousHash = imageHash;
      long timestampMs = i < timestamps.size() ? timestamps.get(i) : -1L;
      if (timestampMs < 0) {
        telemetry.increment(traceId, "estimatedFrameTimestamps", 1);
        timestampMs = estimateTimestamp(timestamps, i, durationMs);
      }
      candidates.add(new CandidateFrame(i, frameFile, timestampMs, imageHash));
    }
    if (deduplicated > 0) telemetry.increment(traceId, "ocrFramesDeduplicated", deduplicated);
    if (candidates.isEmpty()) return List.of();

    // Pass 2: bound concurrency via Semaphore on Java 21 virtual threads for cloud Vision OCR,
    // while keeping local CPU Tesseract strictly sequential to avoid oversubscribing cores.
    int effectiveConcurrency =
        ocrUtils != null && ocrUtils.isCloudEnabled()
            ? Math.min(ocrConcurrency, candidates.size())
            : 1;
    List<FrameOutcome> outcomes =
        effectiveConcurrency <= 1
            ? recognizeFramesSequentially(candidates, traceId, uploadedEvidenceFrames, ocrCacheKey)
            : recognizeFramesConcurrently(
                candidates, traceId, uploadedEvidenceFrames, effectiveConcurrency, ocrCacheKey);

    List<FramePart> result = new ArrayList<>();
    int failedFrames = 0;
    for (FrameOutcome outcome : outcomes) {
      if (outcome.fatalError() != null) throw outcome.fatalError();
      if (outcome.failed()) {
        failedFrames++;
      } else if (outcome.part() != null) {
        result.add(outcome.part());
      }
    }
    log.info(
        "ocr_batch_completed totalFrames={} uniqueFrames={} deduplicated={} concurrency={} recognized={} failed={} durationMs={}",
        frameFiles.size(),
        candidates.size(),
        deduplicated,
        effectiveConcurrency,
        result.size(),
        failedFrames,
        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - batchStarted));
    if (result.isEmpty() && failedFrames > 0) {
      throw new IllegalStateException("所有 OCR 关键帧均处理失败");
    }
    return result;
  }

  private List<FrameOutcome> recognizeFramesSequentially(
      List<CandidateFrame> candidates,
      String traceId,
      List<String> uploadedEvidenceFrames,
      String ocrCacheKey)
      throws Exception {
    List<FrameOutcome> outcomes = new ArrayList<>(candidates.size());
    for (CandidateFrame candidate : candidates) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException("OCR interrupted");
      FrameOutcome outcome =
          recognizeAndUploadFrame(candidate, traceId, uploadedEvidenceFrames, ocrCacheKey);
      if (outcome.fatalError() != null) throw outcome.fatalError();
      outcomes.add(outcome);
    }
    return outcomes;
  }

  private List<FrameOutcome> recognizeFramesConcurrently(
      List<CandidateFrame> candidates,
      String traceId,
      List<String> uploadedEvidenceFrames,
      int effectiveConcurrency,
      String ocrCacheKey)
      throws Exception {
    Long deadlineNanos = AgentExecutionBudget.captureDeadlineNanos();
    String traceparent = TraceScope.current();
    Semaphore permits = new Semaphore(effectiveConcurrency);
    AtomicBoolean aborted = new AtomicBoolean();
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
                    if (aborted.get() || Thread.currentThread().isInterrupted()) {
                      throw new InterruptedException("OCR interrupted");
                    }
                    FrameOutcome outcome =
                        recognizeAndUploadFrame(
                            candidate, traceId, uploadedEvidenceFrames, ocrCacheKey);
                    if (outcome.fatalError() != null) aborted.set(true);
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

  private FrameOutcome recognizeAndUploadFrame(
      CandidateFrame candidate,
      String traceId,
      List<String> uploadedEvidenceFrames,
      String ocrCacheKey)
      throws InterruptedException {
    String field = candidate.index() + ":" + Long.toHexString(candidate.imageHash());
    CachedFrame cached = readOcrPartialCache(ocrCacheKey, field, traceId);
    if (cached != null) {
      telemetry.increment(traceId, "ocrCacheHits", 1);
      String frameUrl = cached.frameUrl();
      if (isReusableUploadedFrame(frameUrl)) {
        uploadedEvidenceFrames.add(frameUrl);
        return new FrameOutcome(
            new FramePart(candidate.timestampMs(), cached.ocrText(), frameUrl), false, null);
      }
      String reuploaded = uploadEvidenceFrame(candidate, traceId, uploadedEvidenceFrames);
      writeOcrPartialCache(ocrCacheKey, field, cached.ocrText(), reuploaded, traceId);
      return new FrameOutcome(
          new FramePart(candidate.timestampMs(), cached.ocrText(), reuploaded), false, null);
    }

    String ocrText;
    try {
      telemetry.increment(traceId, "ocrCalls", 1);
      ocrText = ocrUtils.recognize(candidate.file().toFile());
    } catch (AgentExecutionBudget.DeadlineExceededException e) {
      return new FrameOutcome(null, true, e);
    } catch (RuntimeException e) {
      if (Thread.currentThread().isInterrupted()) throw new InterruptedException("OCR interrupted");
      telemetry.increment(traceId, "ocrFrameFailures", 1);
      log.warn(
          "ocr_frame_failed frame={} timestampMs={}",
          candidate.file().getFileName(),
          candidate.timestampMs(),
          e);
      return new FrameOutcome(null, true, null);
    }
    String frameUrl = uploadEvidenceFrame(candidate, traceId, uploadedEvidenceFrames);
    writeOcrPartialCache(ocrCacheKey, field, ocrText == null ? "" : ocrText, frameUrl, traceId);
    return new FrameOutcome(new FramePart(candidate.timestampMs(), ocrText, frameUrl), false, null);
  }

  private String uploadEvidenceFrame(
      CandidateFrame candidate, String traceId, List<String> uploadedEvidenceFrames) {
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

  private boolean isReusableUploadedFrame(String frameUrl) {
    if (frameUrl == null || frameUrl.isBlank() || frameUrl.startsWith("#")) return false;
    if (!minioUtils.isManagedFile(frameUrl, EVIDENCE_OBJECT_PREFIX)) return false;
    try {
      return minioUtils.objectExists(frameUrl);
    } catch (RuntimeException e) {
      return false;
    }
  }

  String ocrPartialCacheKey(String videoPath) {
    if (videoPath == null || videoPath.isBlank()) return null;
    String provider = ocrUtils != null && ocrUtils.isCloudEnabled() ? "cloud" : "local";
    return "ocr:partial:"
        + AnalysisTaskKeys.goalDigest(provider + "|" + videoPath.split("[?]", 2)[0]);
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

  private static boolean isIncompleteTranscript(Throwable error) {
    Throwable current = error;
    for (int depth = 0; current != null && depth < 8; depth++) {
      if (current instanceof SegmentedTranscriptionService.IncompleteTranscript) return true;
      if (current.getCause() == current) break;
      current = current.getCause();
    }
    return false;
  }

  private void cancelAll(List<? extends Future<?>> futures) {
    for (Future<?> future : futures) {
      if (!future.isDone()) future.cancel(true);
    }
  }

  private List<VideoContext.VideoSegment> merge(
      List<TranscriptSegment> transcripts, List<FramePart> frames, long durationMs) {
    Map<Long, SegmentBuilder> windows = new TreeMap<>();
    for (TranscriptSegment transcript : transcripts) {
      long windowStart = windowStart(transcript.startMs());
      windows.computeIfAbsent(windowStart, SegmentBuilder::new).transcripts.add(transcript.text());
    }
    for (FramePart frame : frames) {
      long windowStart = windowStart(frame.timestampMs());
      SegmentBuilder segment = windows.computeIfAbsent(windowStart, SegmentBuilder::new);
      if (frame.ocrText() != null && !frame.ocrText().isBlank()) {
        segment.ocrTexts.add(frame.ocrText());
      }
      segment.evidenceFrames.add(VideoContext.encodeFrame(frame.timestampMs(), frame.frameName()));
    }
    return windows.values().stream()
        .filter(s -> s.startMs < durationMs)
        .map(s -> s.build(durationMs))
        .toList();
  }

  private long windowStart(long timestampMs) {
    return timestampMs / SEGMENT_MS * SEGMENT_MS;
  }

  private long differenceHash(File imageFile) throws Exception {
    BufferedImage source = ImageIO.read(imageFile);
    if (source == null) return 0;
    BufferedImage scaled = new BufferedImage(9, 8, BufferedImage.TYPE_BYTE_GRAY);
    Graphics2D graphics = scaled.createGraphics();
    try {
      graphics.drawImage(source, 0, 0, 9, 8, null);
    } finally {
      graphics.dispose();
    }

    long hash = 0;
    for (int y = 0; y < 8; y++) {
      for (int x = 0; x < 8; x++) {
        hash <<= 1;
        if (scaled.getRGB(x, y) > scaled.getRGB(x + 1, y)) hash |= 1;
      }
    }
    return hash;
  }

  private void runCommand(List<String> command, List<Long> timestamps) throws Exception {
    Path logPath = Files.createTempFile("vidmind-ffmpeg-", ".log");
    try {
      processes.ffmpeg(command, logPath, Duration.ofMinutes(15));
      if (timestamps != null) {
        try (Stream<String> lines = Files.lines(logPath)) {
          lines.forEach(line -> appendTimestamp(line, timestamps));
        }
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw e;
    } finally {
      MediaProcessRunner.deleteTemporaryOutput(logPath);
    }
  }

  private void appendTimestamp(String line, List<Long> timestamps) {
    if (!line.contains("showinfo")) return;
    Matcher matcher = PTS_TIME.matcher(line);
    if (matcher.find()) {
      var number = Pattern.compile("\\bn:\\s*(\\d+)").matcher(line);
      if (number.find()) {
        int n = Integer.parseInt(number.group(1));
        if (n >= 5000) return;
        while (timestamps.size() <= n) timestamps.add(-1L);
        timestamps.set(n, (long) (Double.parseDouble(matcher.group(1)) * 1000));
      }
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
                  log.warn("temporary_file_cleanup_failed path={}", path, e);
                }
              });
    } catch (Exception e) {
      log.warn("temporary_directory_cleanup_failed path={}", directory, e);
    }
  }

  record FramePart(long timestampMs, String ocrText, String frameName) {}

  private record CachedFrame(String ocrText, String frameUrl) {}

  private record CandidateFrame(int index, Path file, long timestampMs, long imageHash) {}

  private record FrameOutcome(FramePart part, boolean failed, RuntimeException fatalError) {}

  private record BranchResult<T>(List<T> items, Exception error) {
    private static <T> BranchResult<T> success(List<T> items) {
      return new BranchResult<>(items, null);
    }

    private static <T> BranchResult<T> failure(Exception error) {
      return new BranchResult<>(List.of(), error);
    }

    private boolean failed() {
      return error != null;
    }
  }

  @FunctionalInterface
  private interface ThrowingSupplier<T> {
    T get() throws Exception;
  }

  private static class SegmentBuilder {
    private final long startMs;
    private final List<String> transcripts = new ArrayList<>();
    private final List<String> ocrTexts = new ArrayList<>();
    private final List<String> evidenceFrames = new ArrayList<>();

    private SegmentBuilder(long startMs) {
      this.startMs = startMs;
    }

    private VideoContext.VideoSegment build(long durationMs) {
      return new VideoContext.VideoSegment(
          startMs,
          Math.min(durationMs, startMs + SEGMENT_MS),
          String.join("\n", transcripts),
          ocrTexts,
          evidenceFrames);
    }
  }

  static long estimateTimestamp(List<Long> times, int i, long durationMs) {
    int left = Math.min(i - 1, times.size() - 1);
    while (left >= 0 && times.get(left) < 0) left--;
    int right = i + 1;
    while (right < times.size() && times.get(right) < 0) right++;
    long start = left < 0 ? 0 : times.get(left);
    long time =
        right < times.size()
            ? start
                + (times.get(right) - start) * (i - Math.max(0, left)) / (right - Math.max(0, left))
            : start + (i - Math.max(0, left)) * FALLBACK_FRAME_INTERVAL_MS;
    return Math.max(0, Math.min(durationMs - 1, time));
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 21600000)
  public void cleanAbandonedContexts() {
    Path root = Path.of(System.getProperty("java.io.tmpdir"));
    try (var entries = Files.newDirectoryStream(root, "video-context-*")) {
      for (var dir : entries) {
        if (!dir.getFileName().toString().matches("video-context-[0-9a-f-]{36}")
            || !Files.isDirectory(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
        var marker = dir.resolve(".vidmind-context");
        if (Files.isRegularFile(marker, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            && Files.getLastModifiedTime(marker)
                .toInstant()
                .isBefore(java.time.Instant.now().minus(Duration.ofDays(2)))) deleteDirectory(dir);
      }
    } catch (java.io.IOException error) {
      log.warn("temporary_context_scan_failed", error);
    }
  }
}
