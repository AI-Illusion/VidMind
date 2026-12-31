package com.example.server.media.vision;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.service.AgentTelemetry;
import com.example.server.utils.MediaProcessRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

class FrameSelectorTest {
  private static byte[] diagram(int left, int top, int width) {
    byte[] frame = new byte[FrameSelector.BYTES];
    for (int y = top; y < top + 16; y++) {
      for (int x = left; x < left + width; x += 2) {
        frame[y * FrameSelector.WIDTH + x] = (byte) 255;
      }
    }
    return frame;
  }

  @Test
  void waitsForLocalAnimationToSettleEvenWhileAnotherTileMoves() {
    for (int left : new int[] {8, 72, 136}) {
      var selector = new FrameSelector(30000, 100);
      assertTrue(selector.accept(new byte[FrameSelector.BYTES], 0));
      assertFalse(selector.accept(diagram(left, 80, 8), 6000));
      assertFalse(selector.accept(diagram(left, 80, 16), 6250));
      byte[] moving = diagram(left, 80, 16);
      System.arraycopy(diagram(8, 8, 20), 0, moving, 0, FrameSelector.WIDTH * 32);
      assertFalse(selector.accept(moving, 6500));
      assertTrue(selector.accept(diagram(left, 80, 16), 6750));
      assertFalse(selector.accept(diagram(left, 80, 16), 27500));
    }
  }

  @Test
  void ignoresFlashNoiseNarrowSubtitlesAndRecentRepeats() {
    var selector = new FrameSelector(60000, 100);
    var first = new byte[FrameSelector.BYTES];
    var slide = diagram(76, 40, 22);
    assertTrue(selector.accept(first, 0));
    assertFalse(selector.accept(slide, 6000));
    assertFalse(selector.accept(first, 6250));
    assertFalse(selector.accept(first, 6500));
    byte[] caption = first.clone();
    for (int x = 68; x < 124; x += 2)
      for (int y = 92; y < 95; y++) caption[y * FrameSelector.WIDTH + x] = (byte) 255;
    for (int i = 0; i < 3; i++) {
      byte[] copy = caption.clone();
      copy[i] = (byte) 255;
      assertFalse(selector.accept(copy, 7000 + i * 250));
    }
    assertFalse(selector.accept(slide, 8000));
    assertFalse(selector.accept(slide, 8250));
    assertTrue(selector.accept(slide, 8500));
    for (int i = 0; i < 3; i++) assertFalse(selector.accept(first, 16000 + i * 250));
  }

  @Test
  void limitsFastCutsAcrossTheWholeVideoAndDoesNotDropLateChanges() {
    var selector = new FrameSelector(30000, 2);
    assertTrue(selector.accept(new byte[FrameSelector.BYTES], 0));
    byte[] slide = diagram(8, 4, 42);
    for (int i = 1; i < 60; i++) assertFalse(selector.accept(slide, i * 250));
    assertTrue(selector.accept(slide, 15000));
  }

  @Test
  void prolongedMotionGetsFallbackButStaticVideoDoesNot() {
    var selector = new FrameSelector(90000, 100);
    assertTrue(selector.accept(new byte[FrameSelector.BYTES], 0));
    for (int i = 1; i < 80; i++)
      assertFalse(selector.accept(diagram(8, 8, i % 2 == 0 ? 20 : 30), i * 250));
    assertTrue(selector.accept(diagram(8, 8, 20), 20000));
    for (int i = 81; i < 250; i++) assertFalse(selector.accept(diagram(8, 8, 20), i * 250));
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "VIDMIND_MEDIA_IT", matches = "1")
  void extractsFullResolutionStableFramesAtRealSourceTimes(@TempDir Path temp) throws Exception {
    var runner = new MediaProcessRunner(1, 1, "");
    String video = temp.resolve("local.mp4").toString();
    runner.ffmpeg(
        List.of(
            "-y",
            "-f",
            "lavfi",
            "-i",
            "color=black:s=384x216:r=10:d=9",
            "-vf",
            "drawbox=x=150:y=158:w=64:h=32:color=white:t=3:enable='gte(t,4)',"
                + "drawbox=x=150:y=170:w=64:h=5:color=white:t=fill:enable='gte(t,4.3)'",
            "-c:v",
            "mpeg4",
            video),
        null,
        Duration.ofSeconds(20));
    var telemetry = mock(AgentTelemetry.class);
    var extractor = new FrameExtractor(runner, telemetry);
    var folder = temp.resolve("keyframes");
    var frames = extractor.extract(video, folder, "test", 9000, 10);
    assertEquals(2, frames.size());
    assertEquals(0, frames.getFirst().timestampMs());
    assertEquals(5100, frames.getLast().timestampMs());
    var image = ImageIO.read(frames.getLast().file().toFile());
    assertEquals(384, image.getWidth());
    assertTrue((image.getRGB(183, 172) & 255) > 200);
    try (var files = Files.list(folder)) {
      assertEquals(frames.size(), files.count());
    }
    verifyNoInteractions(telemetry);
  }
}
