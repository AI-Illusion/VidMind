package com.example.server.media.vision;

/** Text is empty on a successfully read blank frame, null if extraction failed. */
public record VisualFrame(long timestampMs, String text, String reference) {}
