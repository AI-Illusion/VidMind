package com.example.server.media.vision;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.VideoContext;
import com.example.server.media.VideoContextService;
import com.example.server.media.audio.TranscriptionService;
import com.example.server.media.fusion.TimelineBuilder;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.MediaWorkspaceBudget;
import com.example.server.utils.MediaProcessRunner;
import com.example.server.utils.MinioUtils;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class VisionServiceTest {
  @TempDir Path tempDir;
  private final AgentTelemetry telemetry = mock(AgentTelemetry.class);
  private final FrameExtractor extractor =
      new FrameExtractor(mock(MediaProcessRunner.class), telemetry);

  private VisionService vision(
      VisionModel model, MinioUtils files, int concurrency, StringRedisTemplate redis) {
    return new VisionService(extractor, model, files, telemetry, concurrency, redis, "1");
  }

  private List<VisualFrame> process(
      VisionService service, List<Path> paths, List<Long> times, String trace, long duration)
      throws Exception {
    return service
        .begin("video.mp4?sig=" + trace, trace)
        .process(extractor.select(paths, times, trace, duration));
  }

  @Test
  void missingFrameTimestampInterpolatesOnlyItsOwnSlot() {
    assertEquals(6000, FrameExtractor.estimateTimestamp(List.of(0L, -1L, 12000L), 1, 14000L, 250L));
    assertEquals(13999, FrameExtractor.estimateTimestamp(List.of(0L, 12000L), 2, 14000L, 20000L));
  }

  @Test
  void cloudOcrDeduplicatesFramesBoundsConcurrencyAndPreservesTimestamps() throws Exception {
    List<Path> frames = new ArrayList<>();
    List<Long> timestamps = new ArrayList<>();
    // 6 distinct visual patterns + 1 duplicate of frame 0 right after frame 0
    for (int i = 0; i < 6; i++) {
      Path image = tempDir.resolve(String.format("frame_%06d.png", i * 2));
      writeDistinctImage(image, i);
      frames.add(image);
      timestamps.add(i * 20_000L);
      if (i == 0) {
        Path dup = tempDir.resolve("frame_000001.png");
        Files.copy(image, dup);
        frames.add(dup);
        timestamps.add(5_000L);
      }
    }

    AtomicInteger active = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger();
    VisionModel ocr = mock(VisionModel.class);
    when(ocr.extractText(any(File.class)))
        .thenAnswer(
            call -> {
              int current = active.incrementAndGet();
              maxActive.accumulateAndGet(current, Math::max);
              try {
                Thread.sleep(60);
                return "OCR-" + call.getArgument(0, File.class).getName();
              } finally {
                active.decrementAndGet();
              }
            });

    MinioUtils minio = mock(MinioUtils.class);
    when(minio.uploadLocalFile(any(File.class), anyString(), anyString()))
        .thenAnswer(call -> "evidence-frames/" + call.getArgument(1, String.class));

    var service = vision(ocr, minio, 3, null);
    var parts = process(service, frames, timestamps, "trace-ocr", 180_000L);

    assertEquals(6, parts.size());
    verify(minio, times(6)).uploadLocalFile(any(), anyString(), eq("evidence-frames"));
    assertEquals(
        List.of(0L, 20_000L, 40_000L, 60_000L, 80_000L, 100_000L),
        parts.stream().map(VisualFrame::timestampMs).toList());
    assertTrue(maxActive.get() <= 3, "peak active OCR exceeded permit bound: " + maxActive.get());
    assertTrue(maxActive.get() >= 2, "expected concurrent cloud OCR execution");
    verify(ocr, times(6)).extractText(any(File.class));
  }

  @Test
  void visionConcurrencyOfOneProcessesFramesSequentially() throws Exception {
    List<Path> frames = new ArrayList<>();
    List<Long> timestamps = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      Path image = tempDir.resolve(String.format("local_%02d.png", i));
      writeDistinctImage(image, i);
      frames.add(image);
      timestamps.add(i * 20_000L);
    }

    AtomicInteger active = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger();
    VisionModel ocr = mock(VisionModel.class);
    when(ocr.extractText(any(File.class)))
        .thenAnswer(
            call -> {
              int current = active.incrementAndGet();
              maxActive.accumulateAndGet(current, Math::max);
              try {
                Thread.sleep(30);
                return "LOCAL-" + call.getArgument(0, File.class).getName();
              } finally {
                active.decrementAndGet();
              }
            });
    MinioUtils minio = mock(MinioUtils.class);
    when(minio.uploadLocalFile(any(File.class), anyString(), anyString()))
        .thenAnswer(call -> "evidence-frames/" + call.getArgument(1, String.class));

    var service = vision(ocr, minio, 1, null);

    var parts = process(service, frames, timestamps, "trace-local", 120_000L);
    assertEquals(4, parts.size());
    assertEquals(1, maxActive.get());
  }

  private void writeDistinctImage(Path path, int variant) throws Exception {
    BufferedImage image = new BufferedImage(36, 32, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = image.createGraphics();
    try {
      g.setColor(Color.BLACK);
      g.fillRect(0, 0, 36, 32);
      g.setColor(Color.WHITE);
      // Produce markedly different horizontal/vertical brightness transitions per variant so
      // 64-bit dHash Hamming distance between any two variants is well above 5.
      for (int y = 0; y < 32; y += 4) {
        for (int x = 0; x < 36; x += 4) {
          int bit = ((x / 4) * (variant + 1) + (y / 4) * (variant + 2)) % 3;
          if (bit == 0) {
            g.fillRect(x, y, 4, 4);
          }
        }
      }
    } finally {
      g.dispose();
    }
    ImageIO.write(image, "png", path.toFile());
  }

  @Test
  @SuppressWarnings("unchecked")
  void ocrPartialCacheReusesTextAndExistingFramesAcrossRetriesWithoutRebillingCloudOcr()
      throws Exception {
    List<Path> frames = new ArrayList<>();
    List<Long> timestamps = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      Path image = tempDir.resolve(String.format("cached_%02d.png", i));
      writeDistinctImage(image, i);
      frames.add(image);
      timestamps.add(i * 20_000L);
    }

    var redis = mock(StringRedisTemplate.class);
    org.springframework.data.redis.core.HashOperations<String, Object, Object> hashes =
        mock(org.springframework.data.redis.core.HashOperations.class);
    when(redis.opsForHash()).thenReturn(hashes);
    java.util.Map<Object, Object> cache = new java.util.concurrent.ConcurrentHashMap<>();
    doAnswer(
            c -> {
              cache.put(c.getArgument(1), c.getArgument(2));
              return null;
            })
        .when(hashes)
        .put(any(), any(), any());
    when(hashes.get(any(), any())).thenAnswer(c -> cache.get(c.getArgument(1)));

    VisionModel ocr = mock(VisionModel.class);
    when(ocr.extractText(any(File.class)))
        .thenAnswer(call -> "OCR-" + call.getArgument(0, File.class).getName());

    MinioUtils minio = mock(MinioUtils.class);
    when(minio.uploadLocalFile(any(File.class), anyString(), anyString()))
        .thenAnswer(call -> "evidence-frames/" + call.getArgument(1, String.class));
    when(minio.isManagedFile(anyString(), eq("evidence-frames"))).thenReturn(true);
    when(minio.managedObjectName(anyString(), eq("evidence-frames")))
        .thenAnswer(c -> c.getArgument(0));
    when(minio.objectExists(anyString())).thenReturn(true);

    var service = vision(ocr, minio, 2, redis);

    String cacheKey = service.cacheKey("video.mp4?sig=1");
    assertEquals(cacheKey, service.cacheKey("video.mp4?sig=2"));

    var first = process(service, frames, timestamps, "t1", 120_000L);
    assertEquals(2, first.size());
    verify(ocr, times(2)).extractText(any(File.class));
    verify(minio, times(2)).uploadLocalFile(any(File.class), anyString(), anyString());

    // Retry while MinIO frames still exist: 0 additional OCR calls and 0 re-uploads.
    var second = process(service, frames, timestamps, "t2", 120_000L);
    assertEquals(first, second);
    verify(ocr, times(2)).extractText(any(File.class));
    verify(minio, times(2)).uploadLocalFile(any(File.class), anyString(), anyString());

    // Retry if MinIO frames disappeared: still 0 additional OCR calls, only re-uploads frames.
    when(minio.objectExists(anyString())).thenReturn(false);
    var third = process(service, frames, timestamps, "t3", 120_000L);
    assertEquals(2, third.size());
    verify(ocr, times(2)).extractText(any(File.class));
    verify(minio, times(4)).uploadLocalFile(any(File.class), anyString(), anyString());
  }

  @Test
  void onlyMissingFramesAreRepairedAndBlankFramesNeverShiftTimestamps() throws Exception {
    var vision = mock(VisionModel.class);
    var files = mock(MinioUtils.class);
    List<Path> paths = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      Path path = tempDir.resolve("frame" + i + ".png");
      writeDistinctImage(path, i);
      paths.add(path);
    }
    when(files.uploadLocalFile(any(File.class), anyString(), anyString())).thenReturn("frame");
    when(vision.extractText(any()))
        .thenReturn("")
        .thenThrow(new IllegalStateException("transient"))
        .thenThrow(new IllegalStateException("bad frame"));
    when(vision.canRepair(any())).thenReturn(true);
    when(vision.recoverFrame(paths.get(1).toFile())).thenReturn("更正");
    when(vision.recoverFrame(paths.get(2).toFile())).thenThrow(new java.io.IOException("failed"));
    var svc = vision(vision, files, 1, null);
    var parts = process(svc, paths, List.of(0L, 12000L, 42000L), "trace", 60000);
    verify(vision, never()).recoverFrame(paths.getFirst().toFile());
    verify(vision, times(2)).recoverFrame(any());
    verify(files, times(3)).uploadLocalFile(any(File.class), anyString(), anyString());
    var segments = TimelineBuilder.merge(List.of(), parts, 60000);
    assertEquals(List.of("更正"), segments.getFirst().ocrTexts());
    assertEquals(List.of(12000L), segments.getFirst().ocrTimes());
    assertEquals(List.of(42000L), segments.getFirst().missingOcr());
    assertFalse(new VideoContext("s", "g", segments).hasCompleteVisualEvidence());
  }

  @Test
  void incompleteTranscriptPreservesUploadedEvidenceFramesForRetry() throws Exception {
    var transcription = mock(TranscriptionService.class);
    when(transcription.resolve(anyString(), any(), any(), any(), any()))
        .thenThrow(
            new TranscriptionService.IncompleteTranscript(
                List.of(1L), List.of(), new IllegalStateException("429")));

    VisionModel ocr = mock(VisionModel.class);
    when(ocr.extractText(any(File.class))).thenReturn("PPT 标题");

    MinioUtils minio = mock(MinioUtils.class);
    when(minio.readableSource("video.mp4")).thenReturn("http://minio/video.mp4?sig=1");
    when(minio.uploadLocalFile(any(File.class), anyString(), eq("evidence-frames")))
        .thenReturn("evidence-frames/frame_000001.jpg");
    when(minio.isManagedFile("evidence-frames/frame_000001.jpg", "evidence-frames"))
        .thenReturn(true);

    MediaProcessRunner processes = mock(MediaProcessRunner.class);
    when(processes.probe("http://minio/video.mp4?sig=1"))
        .thenReturn(new MediaProcessRunner.Metadata(60_000L, true));
    doAnswer(
            invocation -> {
              @SuppressWarnings("unchecked")
              List<String> cmd = invocation.getArgument(0, List.class);
              String outputTemplate = cmd.getLast();
              if (outputTemplate.endsWith(".gray")) {
                Files.write(Path.of(outputTemplate), new byte[FrameSelector.BYTES]);
                return null;
              }
              Path frameFile = Path.of(outputTemplate.replace("%06d", "000001"));
              writeDistinctImage(frameFile, 0);
              return null;
            })
        .when(processes)
        .ffmpeg(anyList(), any(), any());

    ThreadPoolTaskExecutor directExecutor = mock(ThreadPoolTaskExecutor.class);
    doAnswer(
            invocation -> {
              invocation.getArgument(0, Runnable.class).run();
              return null;
            })
        .when(directExecutor)
        .execute(any(Runnable.class));

    var service =
        new VideoContextService(
            transcription,
            new VisionService(
                new FrameExtractor(processes, mock(AgentTelemetry.class)),
                ocr,
                minio,
                mock(AgentTelemetry.class),
                2,
                null,
                "1"),
            minio,
            directExecutor,
            directExecutor,
            mock(AgentTelemetry.class),
            new MediaWorkspaceBudget(0, 100),
            processes);

    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class, () -> service.build("video.mp4", "总结", "trace-partial"));
    assertInstanceOf(TranscriptionService.IncompleteTranscript.class, thrown.getCause());
    verify(minio).uploadLocalFile(any(File.class), anyString(), eq("evidence-frames"));
    verify(minio, never()).removeFile(anyString());
  }

  @Test
  void skipsFramesAtOrBeyondTheEndBeforeRecognition() throws Exception {
    var file = tempDir.resolve("frame.jpg");
    writeDistinctImage(file, 1);
    var selected =
        extractor.select(
            List.of(file, file, file), List.of(61000L, 61500L, 60000L), "trace", 61000);
    assertEquals(
        List.of(60000L),
        selected.stream().map(FrameExtractor.CandidateFrame::timestampMs).toList());
  }

  @Test
  void failedBatchCleansOnlyItsOwnManagedUploads() throws Exception {
    var file = tempDir.resolve("frame.jpg");
    writeDistinctImage(file, 0);
    var candidates = extractor.select(List.of(file), List.of(0L), "t", 1000);
    var files = mock(MinioUtils.class);
    when(files.uploadLocalFile(any(), anyString(), eq("evidence-frames")))
        .thenReturn("first", "second", "#timestampMs=0");
    when(files.isManagedFile("first", "evidence-frames")).thenReturn(true);
    when(files.isManagedFile("second", "evidence-frames")).thenReturn(true);
    var service = vision(mock(VisionModel.class), files, 1, null);
    var first = service.begin("one", "t1");
    var second = service.begin("two", "t2");
    var fallback = service.begin("three", "t3");
    first.process(candidates);
    second.process(candidates);
    fallback.process(candidates);
    second.complete();
    first.discard();
    fallback.discard();
    verify(files).removeFile("first");
    verify(files, times(1)).removeFile(anyString());
  }

  @Test
  void repairsStoredFramesWithoutRenumberingExistingCitationsAndRetriesOnlyRemainingGaps()
      throws Exception {
    var files = mock(MinioUtils.class);
    when(files.isManagedFile(anyString(), eq("evidence-frames"))).thenReturn(true);
    when(files.managedObjectName(anyString(), eq("evidence-frames")))
        .thenAnswer(c -> c.getArgument(0));
    doAnswer(
            c -> {
              c.getArgument(1, java.io.OutputStream.class).write(1);
              return null;
            })
        .when(files)
        .copyObjectTo(anyString(), any());
    var model = mock(VisionModel.class);
    when(model.recoverFrame(any()))
        .thenReturn("补录", "")
        .thenThrow(new java.io.IOException("timeout"))
        .thenReturn("结束");
    var vision = vision(model, files, 1, null);
    var original =
        new VideoContext(
            "video",
            "g",
            TimelineBuilder.merge(
                List.of(),
                List.of(
                    new VisualFrame(1000, null, "a"),
                    new VisualFrame(2000, "", "blank"),
                    new VisualFrame(3000, "原文", "c"),
                    new VisualFrame(4000, null, "d"),
                    new VisualFrame(5000, null, "e")),
                60000),
            125000);
    var repaired = vision.repairMissing(original, "t");
    var seg = repaired.segments().getFirst();
    assertEquals(125000, repaired.durationMs());
    assertEquals(List.of("原文", "补录"), seg.ocrTexts());
    assertEquals(List.of(3000L, 1000L), seg.ocrTimes());
    assertEquals(List.of(5000L), seg.missingOcr());
    assertEquals(original.segments().getFirst().evidenceFrames(), seg.evidenceFrames());
    var complete = vision.repairMissing(repaired, "t");
    assertTrue(complete.hasCompleteVisualEvidence());
    assertSame(complete, vision.repairMissing(complete, "t"));
    verify(model, times(4)).recoverFrame(any());
    verify(model, never()).extractText(any());
    verify(files, never()).copyObjectTo(eq("c"), any());
    verify(files, never()).copyObjectTo(eq("blank"), any());
  }

  @Test
  void missingStoredFrameSeeksOriginalAndCancellationPropagates() throws Exception {
    var files = mock(MinioUtils.class);
    when(files.isManagedFile("video")).thenReturn(true);
    when(files.readableSource("video")).thenReturn("signed");
    var model = mock(VisionModel.class);
    when(model.recoverFrame(any()))
        .thenReturn("核实")
        .thenThrow(new java.util.concurrent.CancellationException());
    var reader = mock(FrameExtractor.class);
    doAnswer(
            c -> {
              Files.write(c.getArgument(2, Path.class), new byte[] {42});
              return null;
            })
        .when(reader)
        .snapshot(eq("signed"), eq(42000L), any());
    var service = new VisionService(reader, model, files, telemetry, 1, null, "1");
    var context =
        new VideoContext(
            "video",
            "goal",
            TimelineBuilder.merge(
                List.of(), List.of(new VisualFrame(42000, null, "#timestampMs=42000")), 60000));
    assertEquals(
        List.of("核实"), service.repairMissing(context, "t").segments().getFirst().ocrTexts());
    assertThrows(
        java.util.concurrent.CancellationException.class,
        () -> service.repairMissing(context, "t"));
  }
}
