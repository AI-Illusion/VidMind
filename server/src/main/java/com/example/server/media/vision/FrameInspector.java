package com.example.server.media.vision;

import com.example.server.dto.VideoContext;
import com.example.server.service.AgentExecutionBudget;
import com.example.server.service.InferenceBlocked;
import com.example.server.utils.MinioUtils;
import java.nio.file.Files;
import org.springframework.stereotype.Service;

@Service
public class FrameInspector {
  private final FrameExtractor extractor;
  private final MinioUtils files;
  private final VisionModel vision;

  public FrameInspector(FrameExtractor extractor, MinioUtils files, VisionModel vision) {
    this.extractor = extractor;
    this.files = files;
    this.vision = vision;
  }

  public String inspectClip(
      VideoContext context, long from, long to, Long stride, String question) {
    if (from < 0 || to < from) throw new IllegalArgumentException("时间越界");
    context = checkRange(context, to);
    long step = stride == null ? Math.max(1000, (to - from) / 5) : stride;
    if (step < 200 || (to - from) / step >= 24)
      throw new IllegalArgumentException("采样过密，请缩短范围或增大stride");
    var out = new java.util.LinkedHashSet<String>();
    for (long at = from; at <= to; ) {
      out.add(inspect(context, at, question));
      if (step > to - at) break;
      at += step;
    }
    return String.join("\n", out);
  }

  private VideoContext checkRange(VideoContext context, long at) {
    if (at < 0) throw new IllegalArgumentException("超出时间范围");
    if (at < context.timelineEndMs()) return context;
    if (context.durationMs() == 0 && files.isManagedFile(context.source())) {
      try {
        // A legacy checkpoint may end on a deduplicated or silent stretch.
        long duration = extractor.duration(files.readableSource(context.source()));
        if (at < duration)
          return new VideoContext(
              context.source(), context.userGoal(), context.segments(), duration);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new java.util.concurrent.CancellationException();
      } catch (java.io.IOException e) {
        throw new IllegalStateException("无法确认原片时长", e);
      }
    }
    throw new IllegalArgumentException("超出时间范围");
  }

  public String inspect(VideoContext context, long at, String question) {
    if (!files.isManagedFile(context.source())) throw new IllegalArgumentException("仅允许回看当前受管视频");
    checkRange(context, at);
    try {
      var frame = Files.createTempFile("vidmind-inspect-", ".jpg");
      try {
        extractor.snapshot(files.readableSource(context.source()), at, frame);
        return at + "ms " + vision.inspect(frame.toFile(), question);
      } finally {
        Files.deleteIfExists(frame);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new java.util.concurrent.CancellationException();
    } catch (InferenceBlocked e) {
      if (Thread.currentThread().isInterrupted())
        throw new java.util.concurrent.CancellationException();
      AgentExecutionBudget.check("视觉审阅");
      return "视觉服务暂不可用，本帧无法确认。请使用已有转写或文字证据。";
    } catch (java.io.IOException e) {
      AgentExecutionBudget.propagateCancellation(e);
      return "画面读取失败，无法确认。";
    }
  }
}
