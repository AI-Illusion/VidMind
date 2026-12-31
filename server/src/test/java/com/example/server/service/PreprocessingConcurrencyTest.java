package com.example.server.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.config.TraceScope;
import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.media.audio.TranscriptionService;
import com.example.server.utils.AsrClient;
import com.example.server.utils.DeepSeekUtils;
import com.example.server.utils.EmbeddingUtils;
import com.example.server.utils.MediaProcessRunner;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.core.StringRedisTemplate;

class PreprocessingConcurrencyTest {
  @TempDir Path tempDir;

  @Test
  void asrVirtualThreadsBoundConcurrencyAndPreserveOrder() throws Exception {
    for (int i = 0; i < 8; i++) {
      Files.writeString(tempDir.resolve(String.format("audio_%03d.mp3", i)), "segment-" + i);
    }
    AtomicInteger active = new AtomicInteger();
    AtomicInteger maxActive = new AtomicInteger();
    AsrClient asr = mock(AsrClient.class);
    when(asr.transcribe(anyString()))
        .thenAnswer(
            call -> {
              int current = active.incrementAndGet();
              maxActive.accumulateAndGet(current, Math::max);
              try {
                Thread.sleep(60);
                return new AsrClient.Speech(
                    Path.of(call.getArgument(0, String.class)).getFileName().toString(), List.of());
              } finally {
                active.decrementAndGet();
              }
            });

    var service =
        new TranscriptionService(
            mock(StringRedisTemplate.class),
            "qwen3-asr-flash",
            "local",
            "1",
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
}
