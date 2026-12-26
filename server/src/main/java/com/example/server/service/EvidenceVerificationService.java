package com.example.server.service;

import com.example.server.dto.AnalysisResult;
import com.example.server.dto.VideoContext;
import java.util.Locale;
import org.springframework.stereotype.Service;

@Service
public class EvidenceVerificationService {

  public boolean timestampCovered(VideoContext context, AnalysisResult.Evidence evidence) {
    return context != null
        && evidence != null
        && context.segments().stream()
            .anyMatch(segment -> containsTimestamp(segment, evidence.timestampMs()));
  }

  public boolean supported(VideoContext context, AnalysisResult.Evidence evidence) {
    if (context == null || evidence == null || evidence.content().isBlank()) return false;
    String source = evidence.source().toUpperCase(Locale.ROOT);
    // Enforce the model-output contract, not a substring of an invented source.
    if (!source.equals("ASR") && !source.equals("OCR") && !source.equals("ASR+OCR")) return false;

    var segments = context.segments();
    for (int i = 0; i < segments.size(); i++) {
      var s = segments.get(i);
      if (!containsTimestamp(s, evidence.timestampMs())) continue;
      String text = evidence.content();
      boolean speech = matchesSpeech(text, segments, i);
      boolean visual = s.ocrTexts().stream().anyMatch(frame -> textMatches(text, frame));
      if (source.equals("ASR") && speech) return true;
      if (source.equals("OCR") && visual) return true;
      if (source.equals("ASR+OCR")) {
        if (speech && visual) return true;
        String[] quotes = text.split(" / ", 2);
        if (quotes.length == 2
            && matchesSpeech(quotes[0], segments, i)
            && s.ocrTexts().stream().anyMatch(frame -> textMatches(quotes[1], frame))) {
          return true;
        }
      }
    }
    return false;
  }

  private boolean matchesSpeech(
      String quote, java.util.List<VideoContext.VideoSegment> segments, int index) {
    var current = segments.get(index);
    if (textMatches(quote, current.transcript())) return true;
    // Allow quotes spanning a 60s hard-cut boundary with an immediately contiguous neighbor,
    // while still requiring the quote to actually touch the current segment.
    for (int neighborIdx = 0; neighborIdx < segments.size(); neighborIdx++) {
      if (neighborIdx == index) continue;
      var neighbor = segments.get(neighborIdx);
      if (neighbor.endMs() == current.startMs()
          && !neighbor.transcript().isBlank()
          && !current.transcript().isBlank()
          && textMatches(quote, neighbor.transcript() + "\n" + current.transcript())
          && !textMatches(quote, neighbor.transcript())) {
        return true;
      }
      if (current.endMs() == neighbor.startMs()
          && !current.transcript().isBlank()
          && !neighbor.transcript().isBlank()
          && textMatches(quote, current.transcript() + "\n" + neighbor.transcript())
          && !textMatches(quote, neighbor.transcript())) {
        return true;
      }
    }
    return false;
  }

  private boolean containsTimestamp(VideoContext.VideoSegment segment, long timestampMs) {
    return timestampMs >= segment.startMs() && timestampMs < segment.endMs();
  }

  private static final java.util.regex.Pattern ELLIPSIS =
      java.util.regex.Pattern.compile("(?:\\.{3,}|…+)");

  private boolean textMatches(String evidence, String candidate) {
    String normalizedEvidence = normalize(evidence);
    String normalizedCandidate = normalize(candidate);
    if (normalizedEvidence.isEmpty() || normalizedCandidate.isEmpty()) return false;
    // Only test literal quotation boundaries. Semantic support is assessed by the model.
    String prefix = Character.isDigit(normalizedEvidence.charAt(0)) ? "(?<![0-9.+-])" : "";
    if (java.util.regex.Pattern.compile(prefix + java.util.regex.Pattern.quote(normalizedEvidence))
        .matcher(normalizedCandidate)
        .find()) return true;
    if (!ELLIPSIS.matcher(evidence).find()) return false;
    return matchesEllipsisParts(evidence, normalizedCandidate);
  }

  private boolean matchesEllipsisParts(String evidence, String normalizedCandidate) {
    var parts =
        java.util.Arrays.stream(ELLIPSIS.split(evidence))
            .map(this::normalize)
            .filter(part -> !part.isEmpty())
            .toList();
    if (parts.size() < 2) return false;
    int totalLen = 0;
    for (String part : parts) {
      if (part.length() < 2) return false;
      totalLen += part.length();
    }
    if (totalLen < 6) return false;
    int cursor = 0;
    for (String part : parts) {
      int idx = normalizedCandidate.indexOf(part, cursor);
      if (idx < 0) return false;
      cursor = idx + part.length();
    }
    return true;
  }

  private String normalize(String value) {
    return value == null
        ? ""
        : java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT)
            .replace('−', '-')
            .replaceAll("[\\s，。！？、；：,!?;:]+", " ")
            .replace(" ", "");
  }
}
