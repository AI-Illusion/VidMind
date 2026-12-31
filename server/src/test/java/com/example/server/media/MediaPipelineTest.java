package com.example.server.media;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.media.audio.TranscriptionService;
import com.example.server.media.vision.*;
import com.example.server.service.AgentTelemetry;
import com.example.server.service.MediaWorkspaceBudget;
import com.example.server.utils.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

class MediaPipelineTest {
  @Test
  @EnabledIfEnvironmentVariable(named = "VIDMIND_MEDIA_IT", matches = "1")
  void buildsContextWithRealAudioAndVideoTracks(@TempDir Path temp) throws Exception {
    var runner = new MediaProcessRunner(2, 1, "");
    String file = temp.resolve("sample.mp4").toString();
    runner.ffmpeg(
        List.of(
            "-y",
            "-f",
            "lavfi",
            "-i",
            "color=c=black:s=160x90:r=10:d=2",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:duration=2",
            "-c:v",
            "mpeg4",
            "-c:a",
            "aac",
            file),
        null,
        Duration.ofSeconds(30));
    var files = mock(MinioUtils.class);
    when(files.readableSource("sample")).thenReturn(file);
    when(files.uploadLocalFile(any(), anyString(), eq("evidence-frames")))
        .thenReturn("evidence-frames/frame.jpg");
    var telemetry = mock(AgentTelemetry.class);
    var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
    var asr = mock(AsrClient.class);
    when(asr.transcribe(anyString())).thenReturn(new AsrClient.Speech("语音", List.of()));
    var model = mock(VisionModel.class);
    when(model.extractText(any())).thenReturn("画面");
    var audio = new TranscriptionService(redis, "test", "local", "1", asr, telemetry, runner, 1);
    var vision =
        new VisionService(
            new FrameExtractor(runner, telemetry), model, files, telemetry, 1, redis, "1");
    var pool = new ThreadPoolTaskExecutor();
    pool.setCorePoolSize(2);
    pool.initialize();
    try {
      var pipeline =
          new VideoContextService(
              audio, vision, files, pool, pool, telemetry, new MediaWorkspaceBudget(0, 10), runner);
      var context = pipeline.build("sample", "goal", "trace");
      assertEquals(1, context.segments().size());
      var segment = context.segments().getFirst();
      assertEquals("语音", segment.transcript());
      assertEquals(List.of("画面"), segment.ocrTexts());
      assertEquals(List.of(0L), segment.ocrTimes());
      assertEquals(segment.endMs(), segment.speechParts().getFirst().endMs());
      assertTrue(context.hasCompleteVisualEvidence());
      verify(redis).delete(startsWith("ocr:partial:"));
      verify(files, never()).removeFile(anyString());
    } finally {
      pool.shutdown();
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "VIDMIND_MEDIA_IT", matches = "1")
  void silentStaticTailRemainsInspectableAfterCheckpoint(@TempDir Path temp) throws Exception {
    var runner = new MediaProcessRunner(2, 1, "");
    String file = temp.resolve("sample.mp4").toString();
    runner.ffmpeg(
        List.of(
            "-y", "-f", "lavfi", "-i", "color=c=black:s=160x90:r=2:d=125", "-c:v", "mpeg4", file),
        null,
        Duration.ofSeconds(30));
    var files = mock(MinioUtils.class);
    when(files.readableSource("sample")).thenReturn(file);
    when(files.isManagedFile("sample")).thenReturn(true);
    when(files.uploadLocalFile(any(), anyString(), eq("evidence-frames")))
        .thenReturn("evidence-frames/frame.jpg");
    var telemetry = mock(AgentTelemetry.class);
    var model = mock(VisionModel.class);
    when(model.extractText(any())).thenReturn("");
    when(model.inspect(any(), anyString()))
        .thenAnswer(
            call -> {
              assertNotNull(javax.imageio.ImageIO.read(call.getArgument(0, java.io.File.class)));
              return "ok";
            });
    var vision =
        new VisionService(
            new FrameExtractor(runner, telemetry), model, files, telemetry, 1, null, "1");
    var pool = new ThreadPoolTaskExecutor();
    pool.setCorePoolSize(2);
    pool.initialize();
    try {
      var pipeline =
          new VideoContextService(
              mock(TranscriptionService.class),
              vision,
              files,
              pool,
              pool,
              telemetry,
              new MediaWorkspaceBudget(0, 10),
              runner);
      var ctx = pipeline.build("sample", "goal", "trace");
      var inspector = new FrameInspector(new FrameExtractor(runner, telemetry), files, model);
      assertEquals("10000ms ok", inspector.inspect(ctx, 10000, "Q"));
      assertEquals(60000, ctx.segments().getLast().endMs());
      assertEquals(125000, ctx.durationMs());
      var json = new com.fasterxml.jackson.databind.ObjectMapper();
      var restored =
          json.readValue(json.writeValueAsBytes(ctx), com.example.server.dto.VideoContext.class)
              .withGoal("next");
      assertEquals("90000ms ok", inspector.inspect(restored, 90000, "Q"));
      assertEquals(
          "59000ms ok\n90000ms ok", inspector.inspectClip(restored, 59000, 90000, 31000L, "Q"));
      assertThrows(IllegalArgumentException.class, () -> inspector.inspect(restored, 125000, "Q"));
      var old = json.valueToTree(ctx);
      ((com.fasterxml.jackson.databind.node.ObjectNode) old).remove("durationMs");
      var legacy = json.treeToValue(old, com.example.server.dto.VideoContext.class);
      assertEquals("90000ms ok", inspector.inspect(legacy, 90000, "Q"));
      assertThrows(IllegalArgumentException.class, () -> inspector.inspect(legacy, 125000, "Q"));
      verify(model, times(1)).extractText(any());
    } finally {
      pool.shutdown();
    }
  }
}
