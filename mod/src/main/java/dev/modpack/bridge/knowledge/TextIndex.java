package dev.modpack.bridge.knowledge;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Полнотекстовый индекс в памяти (замена SQLite FTS5): токены — буквы, цифры, '_' и ':' (как unicode61
 * с tokenchars '_:'), без диакритики; запрос — все слова по префиксу (AND); ранжирование BM25 с весами полей.
 */
public final class TextIndex {
	private static final double K1 = 1.2;
	private static final double B = 0.75;
	private static final Pattern TOKEN = Pattern.compile("[\\p{L}\\p{N}_:]+");
	private static final Pattern MARKS = Pattern.compile("\\p{M}+");

	/** Термин → (документ → частоты по полям). */
	private final TreeMap<String, Map<Integer, int[]>> postings = new TreeMap<>();
	private final List<int[]> lengths = new ArrayList<>();
	private final double[] weights;
	private final double[] averageLength;
	private boolean sealed;

	public TextIndex(double... fieldWeights) {
		this.weights = fieldWeights.clone();
		this.averageLength = new double[fieldWeights.length];
	}

	public int fields() {
		return weights.length;
	}

	/** Добавить документ; возвращает его номер (по порядку добавления). */
	public int add(String... fields) {
		if (sealed) {
			throw new IllegalStateException("индекс уже закрыт");
		}
		if (fields.length != weights.length) {
			throw new IllegalArgumentException("полей " + fields.length + ", ожидалось " + weights.length);
		}
		int doc = lengths.size();
		int[] length = new int[weights.length];
		for (int f = 0; f < fields.length; f++) {
			for (String token : tokenize(fields[f])) {
				length[f]++;
				count(token, doc, f);
				// Части id тоже ищутся: «boss» находит mymod:boss, «ingot» — iron_ingot (в FTS5 этого не было).
				if (token.indexOf(':') >= 0 || token.indexOf('_') >= 0) {
					for (String part : token.split("[:_]+")) {
						if (!part.isEmpty() && !part.equals(token)) {
							count(part, doc, f);
						}
					}
				}
			}
		}
		lengths.add(length);
		return doc;
	}

	private void count(String token, int doc, int field) {
		int[] tf = postings.computeIfAbsent(token, k -> new HashMap<>())
				.computeIfAbsent(doc, k -> new int[weights.length]);
		tf[field]++;
	}

	public void seal() {
		for (int f = 0; f < weights.length; f++) {
			long total = 0;
			for (int[] length : lengths) {
				total += length[f];
			}
			averageLength[f] = lengths.isEmpty() ? 0 : (double) total / lengths.size();
		}
		sealed = true;
	}

	public int size() {
		return lengths.size();
	}

	/** Документы, где каждое слово запроса встречается как префикс токена, лучшие первыми. */
	public List<Integer> search(String query, int limit) {
		List<String> words = tokenize(query);
		if (words.isEmpty() || lengths.isEmpty()) {
			return List.of();
		}
		Map<Integer, Double> scores = null;
		for (String word : words) {
			Map<Integer, Double> wordScores = new HashMap<>();
			for (Map.Entry<String, Map<Integer, int[]>> entry
					: postings.subMap(word, true, word + '￿', true).entrySet()) {
				Map<Integer, int[]> docs = entry.getValue();
				double idf = Math.log(1 + (lengths.size() - docs.size() + 0.5) / (docs.size() + 0.5));
				for (Map.Entry<Integer, int[]> d : docs.entrySet()) {
					int[] tf = d.getValue();
					int[] length = lengths.get(d.getKey());
					double score = 0;
					for (int f = 0; f < weights.length; f++) {
						if (tf[f] == 0) {
							continue;
						}
						double norm = K1 * (1 - B + B * (averageLength[f] == 0 ? 1 : length[f] / averageLength[f]));
						score += weights[f] * idf * tf[f] * (K1 + 1) / (tf[f] + norm);
					}
					wordScores.merge(d.getKey(), score, Math::max);
				}
			}
			if (scores == null) {
				scores = wordScores;
			} else {
				scores.keySet().retainAll(wordScores.keySet());
				for (Map.Entry<Integer, Double> e : scores.entrySet()) {
					e.setValue(e.getValue() + wordScores.get(e.getKey()));
				}
			}
			if (scores.isEmpty()) {
				return List.of();
			}
		}
		List<Map.Entry<Integer, Double>> ranked = new ArrayList<>(scores.entrySet());
		ranked.sort((a, b) -> {
			int c = Double.compare(b.getValue(), a.getValue());
			return c != 0 ? c : Integer.compare(a.getKey(), b.getKey());
		});
		List<Integer> out = new ArrayList<>();
		for (Map.Entry<Integer, Double> e : ranked) {
			if (out.size() >= limit) {
				break;
			}
			out.add(e.getKey());
		}
		return out;
	}

	public static List<String> tokenize(String text) {
		if (text == null || text.isEmpty()) {
			return Collections.emptyList();
		}
		String folded = MARKS.matcher(Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD))
				.replaceAll("");
		List<String> out = new ArrayList<>();
		Matcher m = TOKEN.matcher(folded);
		while (m.find()) {
			out.add(m.group());
		}
		return out;
	}
}
