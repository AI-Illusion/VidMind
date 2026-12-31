package com.example.server.dto;

import java.util.List;

public record KnowledgeAskResponse(
    String answer,
    List<CrossVideoHit> hits,
    int searchedVideos,
    int indexedVideos,
    int qdrantHits,
    long durationMs) {}
