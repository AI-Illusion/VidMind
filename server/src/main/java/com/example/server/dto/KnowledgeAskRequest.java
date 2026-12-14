package com.example.server.dto;

import java.util.List;

public record KnowledgeAskRequest(String question, List<Long> mediaIds) {}
