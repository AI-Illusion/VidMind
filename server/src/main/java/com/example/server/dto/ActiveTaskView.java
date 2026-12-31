package com.example.server.dto;

import java.time.LocalDateTime;

public record ActiveTaskView(
    String id,
    Long mediaId,
    String filename,
    String type,
    String state,
    String goal,
    String phase,
    Integer percent,
    Integer step,
    LocalDateTime startedAt) {}
