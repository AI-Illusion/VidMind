package com.example.server.dto;

public enum TaskStage {
  QUEUED,
  CONSUMING,
  VIDEO_CONTEXT,
  CONTEXT_COMPLETED,
  CHUNKS_COMPLETED,
  RETRIEVAL,
  AGENT_LOOP,
  PLAN_COMPLETED,
  EVIDENCE_REFRESHED,
  ANALYSIS_COMPLETED,
  ANALYSIS_COMPLETED_WITH_WARNINGS,
  PAUSED,
  CANCELLED,
  PARTIAL,
  BUDGET_EXHAUSTED,
  MODEL_MEMORY,
  MODEL_GPU,
  MODEL_AUTH,
  MODEL_QUOTA,
  MODEL_UNAVAILABLE,
  RETRYING,
  COMPLETED,
  COMPLETED_REUSED,
  FAILED,
  DEAD_LETTERED,
  MANUAL_REPLAY,
  REVISION_PENDING,
  REVISION_APPLIED,
  TRANSCRIPTION,
  ASR,
  DISPATCH_FAILED;

  public static TaskStage from(String value) {
    if (value == null || value.isBlank()) return null;
    try {
      return valueOf(value);
    } catch (IllegalArgumentException ignored) {
      return null;
    }
  }
}
