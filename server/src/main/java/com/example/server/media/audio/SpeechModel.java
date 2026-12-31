package com.example.server.media.audio;

import com.example.server.utils.AsrClient.Speech;

@FunctionalInterface
public interface SpeechModel {
  Speech transcribe(String path);
}
