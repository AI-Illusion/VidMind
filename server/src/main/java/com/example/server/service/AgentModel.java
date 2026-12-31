package com.example.server.service;

import com.example.server.dto.VideoInsight;
import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolSpecification;
import java.util.List;

/**
 * Model operations used by the video agent. Provider-specific chat messages stay in the adapter.
 */
public interface AgentModel {
  record Action(String name, JsonNode arguments, List<Action> actions) {
    public Action(String name, JsonNode arguments) {
      this(name, arguments, List.of());
    }

    public boolean isPublication() {
      return name.equals("finish") || name.equals("answer");
    }
  }

  default long systemTokens() {
    return 0;
  }

  Action decide(String instruction, String observation, List<ToolSpecification> tools);

  Action streamDecision(
      String instruction,
      String observation,
      List<ToolSpecification> tools,
      java.util.function.Consumer<String> onText);

  record Excerpt(String id, String heading, String text, List<Long> evidenceMs) {}

  record Topic(List<String> ids, List<String> parents) {}

  Topic[] outline(String goal, List<Excerpt> sections);

  String compact(String history);

  String review(String material);

  VideoInsight insight(String directory);
}
