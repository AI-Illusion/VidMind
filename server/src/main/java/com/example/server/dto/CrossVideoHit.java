package com.example.server.dto;

import java.util.List;

public record CrossVideoHit(
    Long mediaId,
    String filename,
    long startMs,
    long endMs,
    double score,
    String source,
    String snippet,
    String transcript,
    List<String> ocrTexts) {}
