package com.example.server.media.audio;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.TranscriptSegment;
import com.example.server.service.AgentTelemetry;
import com.example.server.utils.MediaProcessRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

class SubtitlesTest {
  private static final String SRT =
      "\uFEFF1\r\n00:00:00,100 --> 00:00:01,900\r\n<i>中文讲解</i>\r\n第二行\r\n";
  private static final String VTT =
      "WEBVTT\n\nNOTE ignore\n\nlesson\n00:00.200 --> 00:02.400 align:start\nexternal\n";

  @Test
  void parsesTimedTextWithoutLosingMillisecondPrecision() throws Exception {
    assertEquals(List.of(new TranscriptSegment(100, 1900, "中文讲解 第二行")), Subtitles.parse(SRT, 2000));
    assertEquals(List.of(new TranscriptSegment(200, 2000, "external")), Subtitles.parse(VTT, 2000));
    assertTrue(Subtitles.parse(SRT, 600000).isEmpty());
    assertTrue(Subtitles.parse("00:03.000 --> 00:02.000\nbad", 5000).isEmpty());
    assertEquals(
        SRT,
        Subtitles.upload(
            new MockMultipartFile(
                "subtitle",
                "lesson.SRT",
                "text/plain",
                SRT.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Subtitles.upload(
                new MockMultipartFile("subtitle", "x.txt", "text/plain", new byte[] {1})));
  }

  @Test
  void gapsAndMissingTracksFallBackOnlyWhenAudioExists(@TempDir Path dir) throws Exception {
    var service =
        spy(
            new TranscriptionService(
                null,
                "model",
                "local",
                "1",
                mock(SpeechModel.class),
                mock(AgentTelemetry.class),
                mock(MediaProcessRunner.class),
                1));
    var speech = List.of(new TranscriptSegment(0, 1000, "ASR"));
    doReturn(speech).when(service).transcribe("video", dir, "trace");
    assertEquals(
        speech,
        service.resolve("video", dir, "trace", new MediaProcessRunner.Metadata(300000, true), SRT));
    assertTrue(
        service
            .resolve("video", dir, "trace", new MediaProcessRunner.Metadata(300000, false), null)
            .isEmpty());
    verify(service, times(1)).transcribe("video", dir, "trace");
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "VIDMIND_MEDIA_IT", matches = "1")
  void realMp4TextTrackAndSidecarBypassSpeechEvenWithoutAudio(@TempDir Path dir) throws Exception {
    var tools = new MediaProcessRunner(2, 1, "");
    String video = dir.resolve("lesson.mp4").toString();
    var sub = Files.writeString(dir.resolve("embedded.srt"), SRT);
    tools.ffmpeg(
        List.of(
            "-y",
            "-f",
            "lavfi",
            "-i",
            "color=c=black:s=160x90:r=10:d=2",
            "-i",
            sub.toString(),
            "-c:v",
            "mpeg4",
            "-c:s",
            "mov_text",
            video),
        null,
        Duration.ofSeconds(25));
    var meta = tools.probe(video);
    assertFalse(meta.hasAudio());
    assertEquals(List.of(1), meta.subtitleStreams());
    var model = mock(SpeechModel.class);
    var service =
        new TranscriptionService(
            null, "model", "local", "1", model, mock(AgentTelemetry.class), tools, 1);
    assertEquals("external", service.transcribe(video, VTT));
    assertTrue(service.transcribe(video, "bad").contains("中文讲解"));
    assertEquals(100, service.resolve(video, dir, "trace", meta, null).getFirst().startMs());
    verifyNoInteractions(model);
  }
}
