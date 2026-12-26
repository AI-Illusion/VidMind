package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.config.TraceScope;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.utils.AliyunAsrUtils;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import com.example.server.utils.MediaProcessRunner;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.OcrUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class PreprocessingConcurrencyTest {
  @TempDir Path tempDir;

  @Test
  void asrVirtualThreadsBoundConcurrencyAndPreserveOrder() throws Exception {
    for (int i = 0; i < 8; i++) {
      Files.writeString(tempDir.resolve(String.format("audio_%03d.mp3", i)), "segment-" + i);
    }
    AtomicInteger active = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger();
    AliyunAsrUtils asr = mock(AliyunAsrUtils.class);
    when(asr.audioToText(anyString()))
        .thenAnswer(
            call -> {
              int current = active.incrementAndGet();
              maxActive.accumulateAndGet(current, Math::max);
              try {
                Thread.sleep(60);
                return Path.of(call.getArgument(0, String.class)).getFileName().toString();
              } finally {
                active.decrementAndGet();
              }
            });

    var service =
        new SegmentedTranscriptionService(
            mock(StringRedisTemplate.class),
            "qwen3-asr-flash",
            asr,
            mock(AgentTelemetry.class),
            mock(MediaProcessRunner.class),
            3);

    long started = System.nanoTime();
    var segments = service.transcribe("video", tempDir, "trace-asr");
    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

    assertEquals(8, segments.size());
    for (int i = 0; i < 8; i++) {
      assertEquals(i * 60_000L, segments.get(i).startMs());
      assertEquals(String.format("audio_%03d.mp3", i), segments.get(i).text());
    }
    assertTrue(maxActive.get() <= 3, "peak active ASR exceeded permit bound: " + maxActive.get());
    assertTrue(maxActive.get() >= 2, "expected concurrent virtual-thread ASR execution");
    assertTrue(elapsedMs < 420, "expected speedup over serial 480ms, got " + elapsedMs + "ms");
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
    OcrUtils ocr = mock(OcrUtils.class);
    when(ocr.isCloudEnabled()).thenReturn(true);
    when(ocr.recognize(any(File.class)))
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

    var service =
        new VideoContextService(
            mock(SegmentedTranscriptionService.class),
            ocr,
            minio,
            mock(ThreadPoolTaskExecutor.class),
            mock(ThreadPoolTaskExecutor.class),
            mock(AgentTelemetry.class),
            new MediaWorkspaceBudget(0, 100),
            mock(MediaProcessRunner.class),
            3);

    List<String> uploaded = new CopyOnWriteArrayList<>();
    var parts = service.processKeyFrames(frames, timestamps, "trace-ocr", uploaded, 180_000L);

    assertEquals(6, parts.size());
    assertEquals(6, uploaded.size());
    assertEquals(
        List.of(0L, 20_000L, 40_000L, 60_000L, 80_000L, 100_000L),
        parts.stream().map(VideoContextService.FramePart::timestampMs).toList());
    assertTrue(maxActive.get() <= 3, "peak active OCR exceeded permit bound: " + maxActive.get());
    assertTrue(maxActive.get() >= 2, "expected concurrent cloud OCR execution");
    verify(ocr, times(6)).recognize(any(File.class));
  }

  @Test
  void localTesseractOcrRemainsSequentialEvenWhenConcurrencyConfiguredHigher() throws Exception {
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
    OcrUtils ocr = mock(OcrUtils.class);
    when(ocr.isCloudEnabled()).thenReturn(false);
    when(ocr.recognize(any(File.class)))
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

    var service =
        new VideoContextService(
            mock(SegmentedTranscriptionService.class),
            ocr,
            minio,
            mock(ThreadPoolTaskExecutor.class),
            mock(ThreadPoolTaskExecutor.class),
            mock(AgentTelemetry.class),
            new MediaWorkspaceBudget(0, 100),
            mock(MediaProcessRunner.class),
            4);

    var parts =
        service.processKeyFrames(
            frames, timestamps, "trace-local", new CopyOnWriteArrayList<>(), 120_000L);
    assertEquals(4, parts.size());
    assertEquals(1, maxActive.get());
  }

  @Test
  void chunkingPropagatesBudgetTraceAndMdcAcrossBoundedVirtualThreads() {
    List<VideoContext.VideoSegment> segments = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      long start = i * 300_000L;
      segments.add(
          new VideoContext.VideoSegment(start, start + 60_000L, "seg-" + i, List.of(), List.of()));
    }

    var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
    var telemetry = new AgentTelemetry(redis, new ObjectMapper().findAndRegisterModules());
    AtomicInteger active = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger();
    AtomicReference<String> childTrace = new AtomicReference<>();
    AtomicReference<String> childMdc = new AtomicReference<>();
    AtomicReference<Long> childRemaining = new AtomicReference<>();

    DeepSeekUtils llm = mock(DeepSeekUtils.class);
    when(llm.summarizeChunk(anyList()))
        .thenAnswer(
            call -> {
              int current = active.incrementAndGet();
              maxActive.accumulateAndGet(current, Math::max);
              childTrace.compareAndSet(null, telemetry.currentTraceId());
              childMdc.compareAndSet(null, TraceScope.current());
              childRemaining.compareAndSet(null, AgentExecutionBudget.remainingMillis());
              try {
                Thread.sleep(60);
                @SuppressWarnings("unchecked")
                List<VideoContext.VideoSegment> segs = call.getArgument(0, List.class);
                return new VideoChunk.ChunkSummary("sum-" + segs.get(0).startMs(), List.of("kw"));
              } finally {
                active.decrementAndGet();
              }
            });
    EmbeddingUtils embeddings = mock(EmbeddingUtils.class);
    when(embeddings.embed(anyString())).thenReturn(List.of(0.5, 0.5));

    var service = new VideoChunkingService(llm, embeddings, telemetry, 3);
    String parentTrace = telemetry.start(42L, "chunk-test");
    try (var scope = new TraceScope(null, "chunk-root");
        var budget = AgentExecutionBudget.open(30_000)) {
      String parentMdc = TraceScope.current();
      List<VideoChunk> chunks = service.build(segments);

      assertEquals(6, chunks.size());
      for (int i = 0; i < 6; i++) {
        assertEquals(i * 300_000L, chunks.get(i).startTime());
        assertEquals("sum-" + (i * 300_000L), chunks.get(i).segmentSummary());
      }
      assertTrue(maxActive.get() <= 3, "peak active chunks exceeded bound: " + maxActive.get());
      assertTrue(maxActive.get() >= 2, "expected concurrent virtual-thread chunking");
      assertEquals(parentTrace, childTrace.get());
      assertEquals(parentMdc, childMdc.get());
      assertNotNull(childRemaining.get());
      assertTrue(childRemaining.get() <= 30_000L && childRemaining.get() > 0L);
      // Parent telemetry binding must remain intact after worker virtual threads exit.
      assertEquals(parentTrace, telemetry.currentTraceId());
    } finally {
      telemetry.clear();
    }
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

    OcrUtils ocr = mock(OcrUtils.class);
    when(ocr.isCloudEnabled()).thenReturn(true);
    when(ocr.recognize(any(File.class)))
        .thenAnswer(call -> "OCR-" + call.getArgument(0, File.class).getName());

    MinioUtils minio = mock(MinioUtils.class);
    when(minio.uploadLocalFile(any(File.class), anyString(), anyString()))
        .thenAnswer(call -> "evidence-frames/" + call.getArgument(1, String.class));
    when(minio.isManagedFile(anyString(), eq("evidence-frames"))).thenReturn(true);
    when(minio.objectExists(anyString())).thenReturn(true);

    var service =
        new VideoContextService(
            mock(SegmentedTranscriptionService.class),
            ocr,
            minio,
            mock(ThreadPoolTaskExecutor.class),
            mock(ThreadPoolTaskExecutor.class),
            mock(AgentTelemetry.class),
            new MediaWorkspaceBudget(0, 100),
            mock(MediaProcessRunner.class),
            2,
            redis);

    String cacheKey = service.ocrPartialCacheKey("video.mp4?sig=1");
    assertEquals(cacheKey, service.ocrPartialCacheKey("video.mp4?sig=2"));

    var first =
        service.processKeyFrames(
            frames, timestamps, "t1", new CopyOnWriteArrayList<>(), 120_000L, cacheKey);
    assertEquals(2, first.size());
    verify(ocr, times(2)).recognize(any(File.class));
    verify(minio, times(2)).uploadLocalFile(any(File.class), anyString(), anyString());

    // Retry while MinIO frames still exist: 0 additional OCR calls and 0 re-uploads.
    var second =
        service.processKeyFrames(
            frames, timestamps, "t2", new CopyOnWriteArrayList<>(), 120_000L, cacheKey);
    assertEquals(first, second);
    verify(ocr, times(2)).recognize(any(File.class));
    verify(minio, times(2)).uploadLocalFile(any(File.class), anyString(), anyString());

    // Retry if MinIO frames disappeared: still 0 additional OCR calls, only re-uploads frames.
    when(minio.objectExists(anyString())).thenReturn(false);
    var third =
        service.processKeyFrames(
            frames, timestamps, "t3", new CopyOnWriteArrayList<>(), 120_000L, cacheKey);
    assertEquals(2, third.size());
    verify(ocr, times(2)).recognize(any(File.class));
    verify(minio, times(4)).uploadLocalFile(any(File.class), anyString(), anyString());
  }

  @Test
  void incompleteTranscriptPreservesUploadedEvidenceFramesForRetry() throws Exception {
    var transcription = mock(SegmentedTranscriptionService.class);
    when(transcription.transcribe(anyString(), any(), any()))
        .thenThrow(
            new SegmentedTranscriptionService.IncompleteTranscript(
                List.of(1L), List.of(), new IllegalStateException("429")));

    OcrUtils ocr = mock(OcrUtils.class);
    when(ocr.isCloudEnabled()).thenReturn(true);
    when(ocr.recognize(any(File.class))).thenReturn("PPT 标题");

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
            ocr,
            minio,
            directExecutor,
            directExecutor,
            mock(AgentTelemetry.class),
            new MediaWorkspaceBudget(0, 100),
            processes,
            2,
            null);

    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class, () -> service.build("video.mp4", "总结", "trace-partial"));
    assertInstanceOf(SegmentedTranscriptionService.IncompleteTranscript.class, thrown.getCause());
    verify(minio).uploadLocalFile(any(File.class), anyString(), eq("evidence-frames"));
    verify(minio, never()).removeFile(anyString());
  }
}
