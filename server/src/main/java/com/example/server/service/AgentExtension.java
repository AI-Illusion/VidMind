package com.example.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolSpecification;

/**
 * Trusted, stateless Spring beans. Extensions receive the read-only workspace, never credentials.
 */
public interface AgentExtension {
  ToolSpecification specification();

  String execute(JsonNode arguments, AgentNotebook workspace);
}
