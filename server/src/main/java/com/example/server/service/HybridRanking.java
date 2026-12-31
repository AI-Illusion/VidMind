package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoContext;
import com.example.server.dto.VideoEvidenceHit;
import com.example.server.dto.VideoRetrievalIntent;
import java.util.*;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import java.util.regex.Pattern;

/** RRF combines independent ranks. Ties share rank, absent hits contribute nothing. */
final class HybridRanking {
  private HybridRanking() {}

  static <T> Map<T, Double> rank(
      List<T> items,
      Function<T, VideoChunk> parent,
      ToDoubleFunction<T> dense,
      VideoRetrievalIntent query) {
    Map<T, Double> scores = new IdentityHashMap<>();
    var speech =
        items.stream()
            .map(parent)
            .map(
                c ->
                    normalize(
                        c.segmentSummary()
                            + " "
                            + String.join(" ", c.keywords())
                            + " "
                            + String.join(
                                " ", c.rawSegments().stream().map(s -> s.transcript()).toList())))
            .toList();
    var visual =
        items.stream()
            .map(parent)
            .map(
                c ->
                    normalize(
                        String.join(
                            " ",
                            c.rawSegments().stream().flatMap(s -> s.ocrTexts().stream()).toList())))
            .toList();
    var keywords = new LinkedHashSet<>(query.keywords());
    keywords.addAll(query.visualKeywords());
    add(items, items.stream().mapToDouble(dense).map(v -> v >= 0.18 ? v : 0).toArray(), scores);
    add(items, bm25(speech, query.keywords()), scores);
    add(items, bm25(visual, keywords), scores);
    return scores;
  }

  static double[] bm25(List<String> documents, Collection<String> terms) {
    double[] scores = new double[documents.size()];
    double avg = Math.max(1, documents.stream().mapToInt(String::length).average().orElse(1));
    for (String term :
        terms.stream()
            .map(HybridRanking::normalize)
            .distinct()
            .filter(t -> !t.isBlank())
            .limit(32)
            .toList()) {
      int[] counts = new int[documents.size()];
      int df = 0;
      for (int i = 0; i < documents.size(); i++) {
        String doc = documents.get(i);
        for (int pos = 0; (pos = doc.indexOf(term, pos)) >= 0; pos += term.length()) counts[i]++;
        if (counts[i] > 0) df++;
      }
      double idf = Math.log(1 + (documents.size() - df + 0.5) / (df + 0.5));
      for (int i = 0; i < scores.length; i++)
        scores[i] +=
            idf
                * counts[i]
                * 2.2
                / (counts[i] + 1.2 * (0.25 + 0.75 * documents.get(i).length() / avg));
    }
    return scores;
  }

  private static String normalize(String text) {
    return text.toLowerCase(Locale.ROOT).trim();
  }

  private static <T> void add(List<T> items, double[] values, Map<T, Double> scores) {
    List<Integer> order =
        java.util.stream.IntStream.range(0, items.size())
            .boxed()
            .filter(i -> values[i] > 0)
            .sorted(Comparator.<Integer>comparingDouble(i -> values[i]).reversed())
            .toList();
    int rank = 1;
    for (int i = 0; i < order.size(); i++) {
      int idx = order.get(i);
      if (i > 0 && values[idx] != values[order.get(i - 1)]) rank = i + 1;
      scores.merge(items.get(idx), 61.0 / (60 + rank) / 3, Double::sum);
    }
  }

  private static final int MAX_SNIPPET_LENGTH = 180;

  record ScoredSegment(
      VideoContext.VideoSegment segment, double score, double transcriptScore, double visualScore) {
    VideoEvidenceHit hit(String query) {
      return HybridRanking.hit(segment, visualScore > transcriptScore, query);
    }
  }

  static double blend(double score, Double reranked) {
    return reranked == null ? score : 0.75 * reranked + 0.25 * Math.clamp(score, 0.0, 1.0);
  }

  static ScoredSegment scoreSegment(
      VideoRetrievalIntent intent, double chunkScore, VideoContext.VideoSegment segment) {
    double transcriptScore = termScore(intent.keywords(), segment.transcript());
    double visualScore =
        termScore(intent.visualKeywords(), String.join(" ", normalizedOcrTexts(segment)));
    return new ScoredSegment(
        segment,
        chunkScore * 0.55 + transcriptScore * 0.25 + visualScore * 0.20,
        transcriptScore,
        visualScore);
  }

  static VideoEvidenceHit hit(
      VideoContext.VideoSegment segment, boolean preferVisual, String query) {
    List<String> ocrTexts = normalizedOcrTexts(segment);
    boolean hasTranscript = !segment.transcript().isBlank();
    boolean hasOcr = !ocrTexts.isEmpty();
    String source =
        hasTranscript && hasOcr ? "ASR+OCR" : hasOcr ? "OCR" : hasTranscript ? "ASR" : "时间片段";
    String ocrText = String.join(" ", ocrTexts);
    String preferred = preferVisual ? ocrText : segment.transcript();
    if (preferred.isBlank()) preferred = hasOcr ? ocrText : segment.transcript();
    if (preferred.isBlank()) preferred = "该时间段暂无可展示文本";
    int at = query.isBlank() ? -1 : preferred.indexOf(query);
    if (at < 0 && !query.isBlank())
      for (String word : query.split("\\s+")) {
        if (word.length() > 1 && (at = preferred.indexOf(word)) >= 0) break;
      }
    String excerpt = at > 60 ? "…" + preferred.substring(at - 60) : preferred;
    return new VideoEvidenceHit(
        segment.startMs(),
        segment.endMs(),
        source,
        abbreviate(excerpt),
        segment.transcript(),
        ocrTexts);
  }

  static List<String> normalizedOcrTexts(VideoContext.VideoSegment segment) {
    return segment.ocrTexts().stream()
        .filter(Objects::nonNull)
        .map(String::trim)
        .filter(text -> !text.isBlank())
        .distinct()
        .toList();
  }

  private static double termScore(List<String> terms, String content) {
    String normalizedContent = normalizeTerm(content);
    List<String> normalizedTerms =
        terms.stream()
            .map(HybridRanking::normalizeTerm)
            .filter(term -> !term.isBlank())
            .distinct()
            .toList();
    long matched = normalizedTerms.stream().filter(normalizedContent::contains).count();
    return normalizedTerms.isEmpty() ? 0 : (double) matched / normalizedTerms.size();
  }

  static double denseScore(Double indexed, List<Double> left, List<Double> right) {
    if (indexed != null) return indexed;
    if (left == null || right == null || left.size() != right.size() || left.isEmpty()) return 0;
    double dot = 0;
    double leftLength = 0;
    double rightLength = 0;
    for (int i = 0; i < left.size(); i++) {
      dot += left.get(i) * right.get(i);
      leftLength += left.get(i) * left.get(i);
      rightLength += right.get(i) * right.get(i);
    }
    if (leftLength == 0 || rightLength == 0) return 0;
    return dot / (Math.sqrt(leftLength) * Math.sqrt(rightLength));
  }

  static List<String> fallbackTerms(String query) {
    if (query == null || query.isBlank()) return List.of();
    List<String> terms =
        Arrays.stream(query.trim().split("[\\s，。！？、,.;:：；!?]+"))
            .map(String::trim)
            .filter(term -> term.length() >= 2)
            .distinct()
            .limit(8)
            .toList();
    var words = new LinkedHashSet<String>(terms);
    var matcher = Pattern.compile("[\\p{IsHan}]{2,}").matcher(query);
    while (matcher.find() && words.size() < 16) {
      String phrase = matcher.group();
      for (int i = 0; i + 2 <= phrase.length() && words.size() < 16; i++) {
        words.add(phrase.substring(i, i + 2));
      }
    }
    return words.isEmpty() ? List.of(query.trim()) : List.copyOf(words);
  }

  private static String normalizeTerm(String value) {
    return value == null ? "" : value.toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
  }

  private static String abbreviate(String value) {
    String normalized = value == null ? "" : value.replaceAll("\\s+", " ").trim();
    return normalized.length() <= MAX_SNIPPET_LENGTH
        ? normalized
        : normalized.substring(0, MAX_SNIPPET_LENGTH) + "...";
  }
}
