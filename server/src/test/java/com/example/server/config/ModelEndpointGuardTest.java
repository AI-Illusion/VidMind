package com.example.server.config;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class ModelEndpointGuardTest {
  @Test
  void cannotForwardKeysToAnotherProvider() {
    var env =
        new MockEnvironment()
            .withProperty("LLM_BASE_URL", "https://example.org/v1")
            .withProperty("DEEPSEEK_API_KEY", "original");
    assertThrows(IllegalArgumentException.class, () -> new ModelEndpointGuard(env));
    env.setProperty("LLM_API_KEY", "own");
    assertDoesNotThrow(() -> new ModelEndpointGuard(env));
  }
}
