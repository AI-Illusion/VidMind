package com.example.server.media.audio;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.server.service.AgentTelemetry;
import com.example.server.service.InferenceBlocked;
import com.example.server.utils.AsrClient;
import com.example.server.utils.MediaProcessRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TranscriptionServiceTest {
  @TempDir Path directory;

  @Test
  void disallowLaunchingRemainingSegmentsAfterCircuitOpens() throws Exception {
    for (int i = 0; i < 80; i++)
      Files.writeString(directory.resolve("audio_" + i + ".mp3"), "test");
    var redis =
        mock(org.springframework.data.redis.core.StringRedisTemplate.class, RETURNS_DEEP_STUBS);
    var asr = mock(AsrClient.class);
    var telemetry = mock(AgentTelemetry.class);
    when(asr.transcribe(anyString()))
        .thenThrow(new InferenceBlocked(com.example.server.dto.TaskStage.MODEL_GPU));
    var service =
        new TranscriptionService(
            redis, "test", "local", "1", asr, telemetry, mock(MediaProcessRunner.class), 2);
    assertThrows(InferenceBlocked.class, () -> service.transcribe("test", directory, "job"));
    verify(asr, atMost(2)).transcribe(anyString());
    verify(telemetry).progress("job", "asrTotal", 80);
    verify(telemetry, atLeastOnce()).progress("job", "asrFailed", 1);
  }

  @Test
  void numericFileOrderAndOriginalIndexesPreserveLongAndSparseAudioTimelines() throws Exception {
    for (String file :
        List.of("audio_1000.mp3", "audio_099.mp3", "audio_100.mp3", "audio_101.mp3", "notes.txt")) {
      Files.writeString(directory.resolve(file), "audio");
    }
    AsrClient asr = mock(AsrClient.class);
    when(asr.transcribe(anyString()))
        .thenAnswer(
            call ->
                new AsrClient.Speech(
                    Path.of(call.getArgument(0, String.class)).getFileName().toString(),
                    List.of()));
    var service =
        new TranscriptionService(
            mock(org.springframework.data.redis.core.StringRedisTemplate.class),
            "test",
            "local",
            "1",
            asr,
            mock(AgentTelemetry.class),
            mock(MediaProcessRunner.class),
            1);
    var result = service.transcribe("source", directory, null);
    assertEquals(
        List.of(99 * 60_000L, 100 * 60_000L, 101 * 60_000L, 1000 * 60_000L),
        result.stream().map(part -> part.startMs()).toList());
    assertEquals(
        List.of("audio_099.mp3", "audio_100.mp3", "audio_101.mp3", "audio_1000.mp3"),
        result.stream().map(part -> part.text()).toList());
    verify(asr, times(4)).transcribe(anyString());
  }

  @Test
  void retryOnlyRecognizesMissingAudio() throws Exception {
    Files.writeString(directory.resolve("audio_000.mp3"), "audio 0");
    Files.writeString(directory.resolve("audio_001.mp3"), "audio 1");
    var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
    org.springframework.data.redis.core.HashOperations<String, Object, Object> hashes =
        mock(org.springframework.data.redis.core.HashOperations.class);
    when(redis.opsForHash()).thenReturn(hashes);
    java.util.Map<Object, Object> cache = new java.util.HashMap<>();
    doAnswer(
            c -> {
              cache.put(c.getArgument(1), c.getArgument(2));
              return null;
            })
        .when(hashes)
        .put(any(), any(), any());
    when(hashes.get(any(), any())).thenAnswer(c -> cache.get(c.getArgument(1)));
    var asr = mock(AsrClient.class);
    when(asr.transcribe(endsWith("000.mp3"))).thenReturn(new AsrClient.Speech("第一分钟", List.of()));
    when(asr.transcribe(endsWith("001.mp3")))
        .thenThrow(new IllegalStateException("retry"))
        .thenReturn(new AsrClient.Speech("第二分钟", List.of()));
    var svc =
        new TranscriptionService(
            redis,
            "test",
            "local",
            "1",
            asr,
            mock(AgentTelemetry.class),
            mock(MediaProcessRunner.class),
            1);
    var partial =
        assertThrows(
            TranscriptionService.IncompleteTranscript.class,
            () -> svc.transcribe("video?signature=1", directory, null));
    assertEquals(List.of(1L), partial.missing());
    assertEquals(2, svc.transcribe("video?signature=2", directory, null).size());
    verify(asr, times(1)).transcribe(endsWith("000.mp3"));
    verify(asr, times(2)).transcribe(endsWith("001.mp3"));
    verify(redis).delete(anyString());
  }

  @Test
  void silentBeginningOfNextMinuteDoesNotShiftSpeech() throws Exception {
    Files.writeString(directory.resolve("audio_001.mp3"), "audio");
    var asr = mock(AsrClient.class);
    when(asr.transcribe(anyString()))
        .thenReturn(
            new AsrClient.Speech(
                "答案", List.of(new com.example.server.dto.TranscriptSegment(30000, 40000, "答案"))));
    var svc =
        new TranscriptionService(
            mock(org.springframework.data.redis.core.StringRedisTemplate.class),
            "test",
            "local",
            "1",
            asr,
            mock(AgentTelemetry.class),
            mock(MediaProcessRunner.class),
            1);
    var part = svc.transcribe("video", directory, null).getFirst();
    assertEquals(90000L, part.startMs());
    assertEquals(100000L, part.endMs());
  }

  @Test
  void twoSecondTailHasAnExactGap() throws Exception {
    Files.writeString(directory.resolve("audio_000.mp3"), "audio 0");
    Files.writeString(directory.resolve("audio_001.mp3"), "audio 1");
    var asr = mock(AsrClient.class);
    when(asr.transcribe(endsWith("000.mp3"))).thenReturn(new AsrClient.Speech("第一分钟", List.of()));
    when(asr.transcribe(endsWith("001.mp3"))).thenThrow(new IllegalStateException("offline"));
    var svc =
        new TranscriptionService(
            mock(org.springframework.data.redis.core.StringRedisTemplate.class),
            "test",
            "local",
            "1",
            asr,
            mock(AgentTelemetry.class),
            mock(MediaProcessRunner.class),
            1);
    var error =
        assertThrows(
            TranscriptionService.IncompleteTranscript.class,
            () -> svc.transcribe("video", directory, null));
    assertTrue(error.display(62000).contains("60–62 秒"));
    assertTrue(error.display(62000).contains("第一分钟"));
  }

  @Test
  void partialCacheUsesModelIdentityAndMediaRevisionButNotTemporarySignatures() {
    var redis = mock(org.springframework.data.redis.core.StringRedisTemplate.class);
    for (var identity :
        List.of(
            List.of("local", "1"),
            List.of("local", "1"),
            List.of("remote", "1"),
            List.of("local", "2"))) {
      var service =
          new TranscriptionService(
              redis,
              "same-model",
              identity.getFirst(),
              identity.getLast(),
              mock(AsrClient.class),
              mock(AgentTelemetry.class),
              mock(MediaProcessRunner.class),
              1);
      service.clearPartial("video?signature=" + java.util.UUID.randomUUID(), "t");
    }
    var keys = org.mockito.ArgumentCaptor.forClass(String.class);
    verify(redis, times(4)).delete(keys.capture());
    var values = keys.getAllValues();
    assertEquals(values.getFirst(), values.get(1));
    assertEquals(3, values.stream().distinct().count());
  }
}
