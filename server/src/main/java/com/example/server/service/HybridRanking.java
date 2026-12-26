package com.example.server.service;

import com.example.server.dto.VideoChunk;
import com.example.server.dto.VideoRetrievalIntent;
import java.util.*;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;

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
}
