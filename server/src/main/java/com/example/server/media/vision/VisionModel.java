package com.example.server.media.vision;

import java.io.File;
import java.io.IOException;

/** Batch text extraction and question-driven inspection share one model and request budget. */
public interface VisionModel {
  String extractText(File image);

  String inspect(File image, String question) throws IOException;

  String recoverFrame(File image) throws IOException;

  boolean canRepair(RuntimeException failure);

  String model();

  String url();

  default String schemaKey() {
    return "grid-v1|" + model() + "|" + url();
  }
}
