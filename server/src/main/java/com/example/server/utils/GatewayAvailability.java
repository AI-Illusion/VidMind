package com.example.server.utils;

import com.example.server.dto.TaskStage;
import com.example.server.service.InferenceBlocked;
import java.time.Duration;

/** Per-client protection when the gateway cannot send its own circuit header. */
final class GatewayAvailability {
  private static final long COOLDOWN = Duration.ofMinutes(1).toNanos();
  private int consecutive;
  private long opened;
  private boolean probing;

  synchronized boolean enter() {
    if (consecutive < 3) return false;
    if (probing || System.nanoTime() - opened < COOLDOWN)
      throw new InferenceBlocked(TaskStage.MODEL_UNAVAILABLE);
    probing = true;
    return true;
  }

  synchronized void finish(boolean probe, boolean failed) {
    // Late completions of old requests must not reset the circuit.
    if (!probe && consecutive >= 3) return;
    if (probe) probing = false;
    if (!failed) {
      consecutive = 0;
      return;
    }
    if (++consecutive >= 3) {
      opened = System.nanoTime();
      throw new InferenceBlocked(TaskStage.MODEL_UNAVAILABLE);
    }
  }

  static long retryAfterMillis(String value) {
    if (value == null || value.isBlank()) return 0L;
    try {
      return Math.max(0L, Math.multiplyExact(Long.parseLong(value.trim()), 1000L));
    } catch (NumberFormatException | ArithmeticException ignored) {
      try {
        var at =
            java.time.ZonedDateTime.parse(
                value.trim(), java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME);
        return Math.max(0L, at.toInstant().toEpochMilli() - System.currentTimeMillis());
      } catch (java.time.DateTimeException invalid) {
        return 0L;
      }
    }
  }
}
