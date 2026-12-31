package com.example.server.media.vision;

import java.util.ArrayDeque;
import java.util.Deque;

/** One video per selector. Only downscaled grayscale previews are retained. */
final class FrameSelector {
  static final int WIDTH = 192;
  static final int HEIGHT = 108;
  static final int BYTES = WIDTH * HEIGHT;
  private static final int TILE_WIDTH = WIDTH / 3;
  private static final int TILE_HEIGHT = HEIGHT / 3;
  private static final int TILE_PIXELS = TILE_WIDTH * TILE_HEIGHT;
  private static final int LUMA_DELTA = 22;
  private static final int EDGE_DELTA = 30;

  private static final long EDIT_INTERVAL_MS = 6000;
  private static final long FALLBACK_MS = 20_000;

  private final long spacingMs;
  private final long editIntervalMs;
  private final Deque<byte[]> recent = new ArrayDeque<>();
  private byte[] previous, older;
  private long lastMs;

  FrameSelector(long durationMs, int frameLimit) {
    spacingMs = Math.max(1000, Math.ceilDiv(durationMs, frameLimit));
    editIntervalMs = Math.min(EDIT_INTERVAL_MS, durationMs / 3);
  }

  boolean accept(byte[] frame, long timeMs) {
    long gap = timeMs - lastMs;
    boolean keep = recent.isEmpty() || (older != null && gap >= spacingMs && changed(frame, gap));
    older = previous;
    previous = frame;
    if (keep) {
      lastMs = timeMs;
      if (recent.size() == 3) recent.removeFirst();
      recent.addLast(frame);
    }
    return keep;
  }

  private boolean changed(byte[] frame, long gap) {
    // Small edits get a cooldown. Large scene changes can still pass sooner.
    boolean fallback = gap >= FALLBACK_MS;
    for (int y = 0; y < HEIGHT; y += TILE_HEIGHT) {
      for (int x = 0; x < WIDTH; x += TILE_WIDTH) {
        int offset = y * WIDTH + x;
        if (!stable(frame, offset)
            && (!fallback || !different(older, recent.getLast(), offset, gap))) continue;
        boolean novel = true;
        for (byte[] reference : recent) {
          if (!different(frame, reference, offset, gap)) {
            novel = false;
            break;
          }
        }
        if (novel) return true;
      }
    }
    return false;
  }

  // At least 0.5 s across three samples. Motion outside this tile does not veto it.
  private boolean stable(byte[] frame, int offset) {
    int moving = 0;
    for (int y = 0; y < TILE_HEIGHT; y++) {
      for (int x = 0; x < TILE_WIDTH; x++) {
        int p = offset + y * WIDTH + x;
        int value = frame[p] & 255;
        if ((Math.abs(value - (previous[p] & 255)) >= LUMA_DELTA
                || Math.abs(value - (older[p] & 255)) >= LUMA_DELTA)
            && ++moving > TILE_PIXELS / 100) return false;
      }
    }
    return true;
  }

  // Count changes on sharp edges (text, diagrams) separately from broad changes
  // in brightness. A blurred background or a few moving pixels should not dominate.
  private boolean different(byte[] frame, byte[] reference, int offset, long gap) {
    int pixels = 0;
    int edges = 0;
    int detailRows = 0;
    for (int y = 0; y < TILE_HEIGHT; y++) {
      int rowStart = edges;
      for (int x = 0; x < TILE_WIDTH; x++) {
        int p = offset + y * WIDTH + x;
        if (Math.abs((frame[p] & 255) - (reference[p] & 255)) < LUMA_DELTA) continue;
        pixels++;
        if (edge(frame, p, x, y) || edge(reference, p, x, y)) edges++;
      }
      if (edges - rowStart >= 3) detailRows++;
    }
    // Suppress narrow subtitle-only edits and motion in blurred sidebars.
    boolean sceneCut = pixels >= TILE_PIXELS * 40 / 100 && edges >= TILE_PIXELS * 6 / 100;
    boolean detailChange = edges >= TILE_PIXELS * 2 / 100 && detailRows >= 6;
    return sceneCut
        || (gap >= editIntervalMs && (detailChange || pixels >= TILE_PIXELS * 95 / 100))
        || (gap >= FALLBACK_MS && pixels >= TILE_PIXELS / 25 && edges >= TILE_PIXELS / 100);
  }

  private static boolean edge(byte[] image, int p, int x, int y) {
    int value = image[p] & 255;
    return (x > 0 && Math.abs(value - (image[p - 1] & 255)) > EDGE_DELTA)
        || (y > 0 && Math.abs(value - (image[p - WIDTH] & 255)) > EDGE_DELTA);
  }
}
