package com.example.server.media.vision;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.example.server.dto.TaskStage;
import com.example.server.dto.VideoContext;
import com.example.server.service.InferenceBlocked;
import com.example.server.utils.MinioUtils;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;

class FrameInspectorTest {
  @Test
  void optionalVisionFailureCannotStopTheAgentButCancellationStillPropagates() throws Exception {
    var files = mock(MinioUtils.class);
    when(files.isManagedFile("video")).thenReturn(true);
    when(files.readableSource("video")).thenReturn("fixture");
    var vision = mock(VisionModel.class);
    when(vision.inspect(any(File.class), anyString()))
        .thenThrow(new InferenceBlocked(TaskStage.MODEL_UNAVAILABLE))
        .thenThrow(new IOException("HTTP 429"))
        .thenThrow(new CancellationException())
        .thenReturn("箭头指向 B");
    var inspector = new FrameInspector(mock(FrameExtractor.class), files, vision);
    var context =
        new VideoContext(
            "video", "", List.of(new VideoContext.VideoSegment(0, 1000, "", List.of(), List.of())));
    assertTrue(inspector.inspect(context, 100, "方向").contains("无法确认"));
    assertTrue(inspector.inspect(context, 100, "方向").contains("无法确认"));
    assertThrows(CancellationException.class, () -> inspector.inspect(context, 100, "方向"));
    assertEquals("100ms 箭头指向 B", inspector.inspect(context, 100, "方向"));
  }

  @Test
  void clipLimitsSamplingAndKeepsFrameOrder() {
    var ctx =
        new VideoContext(
            "video",
            "",
            List.of(new VideoContext.VideoSegment(0, 10000, "", List.of(), List.of())));
    var inspector =
        spy(
            new FrameInspector(
                mock(FrameExtractor.class), mock(MinioUtils.class), mock(VisionModel.class)));
    doAnswer(call -> call.getArgument(1).toString())
        .when(inspector)
        .inspect(eq(ctx), anyLong(), eq("变化"));
    assertEquals("1000\n2000\n3000", inspector.inspectClip(ctx, 1000, 3000, null, "变化"));
    assertEquals("0\n800\n1600", inspector.inspectClip(ctx, 0, 2000, 800L, "变化"));
    assertThrows(
        IllegalArgumentException.class, () -> inspector.inspectClip(ctx, 0, 5000, 200L, "变化"));
    assertThrows(
        IllegalArgumentException.class, () -> inspector.inspectClip(ctx, 0, 10000, null, "变化"));
  }
}
