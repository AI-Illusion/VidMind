package com.example.server.service;

import com.example.server.dto.VideoContext;
import com.example.server.utils.MediaProcessRunner;
import com.example.server.utils.MinioUtils;
import com.example.server.utils.OcrUtils;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class FrameInspector {
  private final MediaProcessRunner runner;
  private final MinioUtils files;
  private final OcrUtils vision;

  public FrameInspector(MediaProcessRunner runner, MinioUtils files, OcrUtils vision) {
    this.runner = runner;
    this.files = files;
    this.vision = vision;
  }

  String inspect(VideoContext context, long at, String question) {
    if (context.segments().stream().noneMatch(s -> at >= s.startMs() && at < s.endMs()))
      throw new IllegalArgumentException("超出时间范围");
    if (!files.isManagedFile(context.source())) throw new IllegalArgumentException("仅允许回看当前受管视频");
    AgentExecutionBudget.check("画面检查");
    try {
      var frame = Files.createTempFile("vidmind-inspect-", ".jpg");
      try {
        var log = Files.createTempFile("vidmind-inspect-", ".log");
        try {
          runner.ffmpeg(
              List.of(
                  "-y",
                  "-ss",
                  Double.toString(at / 1000.0),
                  "-i",
                  files.readableSource(context.source()),
                  "-frames:v",
                  "1",
                  "-vf",
                  "scale=min(1280\\,iw):-2",
                  frame.toString()),
              log,
              Duration.ofMillis(Math.min(30000, AgentExecutionBudget.remainingMillis())));
          AgentExecutionBudget.check("视觉审阅");
          return at + "ms " + vision.inspect(frame.toFile(), question);
        } finally {
          Files.deleteIfExists(log);
        }
      } finally {
        Files.deleteIfExists(frame);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new java.util.concurrent.CancellationException();
    } catch (java.io.IOException e) {
      return "画面读取失败，无法确认。";
    }
  }
}
