package com.example.server.media;

import com.example.server.dto.TranscriptSegment;
import com.example.server.dto.VideoContext;
import com.example.server.media.audio.TranscriptionService;
import com.example.server.media.fusion.TimelineBuilder;
import com.example.server.media.vision.VisionService;
import com.example.server.media.vision.VisualFrame;
import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.AnalysisRuns;
import com.example.server.service.InferenceBlocked;
import com.example.server.service.MediaWorkspaceBudget;
import com.example.server.utils.MediaProcessRunner;
import com.example.server.utils.MinioUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;

@Service
public class VideoContextService {

  private static final Logger log = LoggerFactory.getLogger(VideoContextService.class);
  private final TranscriptionService transcriptionService;
  private final VisionService vision;
  private final MinioUtils minioUtils;
  private final ThreadPoolTaskExecutor asrExecutor;
  private final ThreadPoolTaskExecutor visionExecutor;
  private final AgentTelemetry telemetry;
  private final MediaWorkspaceBudget workspace;
  private final MediaProcessRunner processes;

  public VideoContextService(
      TranscriptionService transcriptionService,
      VisionService vision,
      MinioUtils minioUtils,
      @Qualifier("asrExecutor") ThreadPoolTaskExecutor asrExecutor,
      @Qualifier("visionExecutor") ThreadPoolTaskExecutor visionExecutor,
      AgentTelemetry telemetry,
      MediaWorkspaceBudget workspace,
      MediaProcessRunner processes) {
    this.workspace = workspace;
    this.transcriptionService = transcriptionService;
    this.vision = vision;
    this.minioUtils = minioUtils;
    this.asrExecutor = asrExecutor;
    this.visionExecutor = visionExecutor;
    this.telemetry = telemetry;
    this.processes = processes;
  }

  public VideoContext build(String videoPath, String userGoal) {
    return build(videoPath, userGoal, null);
  }

  public VideoContext build(String videoPath, String userGoal, String traceId) {
    return build(videoPath, userGoal, traceId, null);
  }

  public VideoContext build(String videoPath, String userGoal, String traceId, String sidecar) {
    String readableVideoPath = minioUtils.readableSource(videoPath);

    var frames = vision.begin(videoPath, traceId);
    Path workDir =
        Path.of(System.getProperty("java.io.tmpdir"), "video-context-" + UUID.randomUUID());
    CountDownLatch branchesFinished = new CountDownLatch(2);
    boolean cleanupWorkDir = true;
    MediaWorkspaceBudget.Lease lease = null;
    try {
      telemetry.phase("优先读取字幕，按需转写语音并解析画面");
      var metadata = processes.probe(readableVideoPath);
      long durationMs = metadata.durationMs();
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
      // 两路并发，完整性检查通过后才释放分片缓存。
      Future<BranchResult<TranscriptSegment>> transcriptFuture =
          submitBranch(
              asrExecutor,
              branchesFinished,
              parentDeadlineNanos,
              traceId,
              () ->
                  transcriptionService.resolve(
                      readableVideoPath, workDir.resolve("audio"), traceId, metadata, sidecar));
      Future<BranchResult<VisualFrame>> frameFuture =
          submitBranch(
              visionExecutor,
              branchesFinished,
              parentDeadlineNanos,
              traceId,
              () ->
                  frames.extract(
                      readableVideoPath, workDir.resolve("frames"), durationMs, frameLimit));
      try {
        while (true) {
          AnalysisRuns.checkControl();
          for (var branch : List.of(transcriptFuture, frameFuture)) {
            if (branch.isDone()) {
              var failure = branch.get().error();
              if (failure != null) AgentExecutionBudget.propagateCancellation(failure);
            }
          }
          if (transcriptFuture.isDone() && frameFuture.isDone()) break;
          long left = deadline - System.nanoTime();
          if (left <= 0) throw new TimeoutException();
          branchesFinished.await(Math.min(left, TimeUnit.SECONDS.toNanos(1)), TimeUnit.NANOSECONDS);
        }
        BranchResult<TranscriptSegment> transcriptResult = awaitBranch(transcriptFuture, deadline);
        BranchResult<VisualFrame> frameResult = awaitBranch(frameFuture, deadline);
        var context =
            finishContext(videoPath, userGoal, traceId, transcriptResult, frameResult, durationMs);
        frames.complete();
        if (metadata.hasAudio()) transcriptionService.clearPartial(readableVideoPath, traceId);
        return context;
      } catch (RuntimeException e) {
        cleanupWorkDir = cancelBranches(branchesFinished, transcriptFuture, frameFuture);
        throw e;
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
        frames.discard();
      }
      AgentExecutionBudget.propagateCancellation(e);
      if (e instanceof AnalysisRuns.Stop stop) throw stop;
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
                frames.discard();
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

  public VideoContext repairMissing(VideoContext context, String traceId) {
    return vision.repairMissing(context, traceId);
  }

  public void deleteEvidenceFrames(VideoContext context) {
    vision.deleteEvidenceFrames(context);
  }

  private VideoContext finishContext(
      String videoPath,
      String userGoal,
      String traceId,
      BranchResult<TranscriptSegment> transcriptResult,
      BranchResult<VisualFrame> frameResult,
      long durationMs) {
    if (InferenceBlocked.find(transcriptResult.error()) != null)
      throw InferenceBlocked.find(transcriptResult.error());
    if (InferenceBlocked.find(frameResult.error()) != null)
      throw InferenceBlocked.find(frameResult.error());
    if (transcriptResult.error() instanceof TranscriptionService.IncompleteTranscript partial)
      throw partial;
    if (transcriptResult.failed())
      AgentExecutionBudget.propagateCancellation(transcriptResult.error());
    if (frameResult.failed()) AgentExecutionBudget.propagateCancellation(frameResult.error());
    if (transcriptResult.failed() && frameResult.failed()) {
      IllegalStateException failure =
          new IllegalStateException("ASR 和 OCR 分支均失败", transcriptResult.error());
      failure.addSuppressed(frameResult.error());
      throw failure;
    }
    if (transcriptResult.failed()) {
      telemetry.increment(traceId, "asrBranchFailures", 1);
      throw new IllegalStateException("语音识别失败，已保留分片缓存", transcriptResult.error());
    }
    if (frameResult.failed()) {
      telemetry.increment(traceId, "ocrBranchFailures", 1);
      throw new IllegalStateException("画面解析失败，已保留分片缓存", frameResult.error());
    }
    List<VideoContext.VideoSegment> segments =
        TimelineBuilder.merge(transcriptResult.items(), frameResult.items(), durationMs);
    if (segments.stream()
        .noneMatch(
            s ->
                !s.transcript().isBlank()
                    || !s.ocrTexts().isEmpty()
                    || !s.evidenceFrames().isEmpty()))
      throw new IllegalStateException("视频未解析出有效语音或画面文字");
    return new VideoContext(videoPath, userGoal, segments, durationMs);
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

  private static boolean isIncompleteTranscript(Throwable error) {
    Throwable current = error;
    for (int depth = 0; current != null && depth < 8; depth++) {
      if (current instanceof TranscriptionService.IncompleteTranscript) return true;
      if (current.getCause() == current) break;
      current = current.getCause();
    }
    return false;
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
