package org.studentdiscounts.catalog.duplicates;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public final class PlaceMatching {
  private static final Pattern HYPHENATED_STREET_TYPES =
      Pattern.compile("(?<![\\p{L}\\p{N}])(пр-кт|пр-т|пр-д|б-р)(?![\\p{L}\\p{N}])");
  private static final Map<String, String> HYPHENATED_EXPANSIONS =
      Map.of("пр-кт", "проспект", "пр-т", "проспект", "пр-д", "проезд", "б-р", "бульвар");
  private static final Pattern NOT_LETTER_OR_DIGIT = Pattern.compile("[^\\p{L}\\p{N}]+");
  private static final Pattern DIGIT_LETTER_BOUNDARY =
      Pattern.compile("(?<=\\p{N})(?=\\p{L})|(?<=\\p{L})(?=\\p{N})");
  private static final Map<String, String> STREET_TYPES =
      Map.ofEntries(
          Map.entry("пр", "проспект"),
          Map.entry("просп", "проспект"),
          Map.entry("пркт", "проспект"),
          Map.entry("ул", "улица"),
          Map.entry("пер", "переулок"),
          Map.entry("наб", "набережная"),
          Map.entry("пл", "площадь"),
          Map.entry("ш", "шоссе"),
          Map.entry("бул", "бульвар"),
          Map.entry("корп", "корпус"),
          Map.entry("к", "корпус"),
          Map.entry("стр", "строение"),
          Map.entry("лин", "линия"));
  private static final Set<String> ADDRESS_NOISE =
      Set.of("д", "дом", "г", "город", "лит", "литера", "россия");
  private static final Set<String> VENUE_WORDS =
      Set.of(
          "кафе",
          "кофейня",
          "кофе",
          "ресторан",
          "бар",
          "паб",
          "столовая",
          "пекарня",
          "булочная",
          "пиццерия",
          "бургерная",
          "шаурма",
          "магазин",
          "салон",
          "студия",
          "клуб",
          "центр",
          "музей",
          "кинотеатр",
          "театр",
          "фитнес",
          "библиотека",
          "книжный",
          "хостел",
          "отель",
          "гостиница",
          "cafe",
          "coffee",
          "restaurant",
          "bar",
          "pub",
          "shop",
          "store",
          "studio",
          "club");

  private PlaceMatching() {}

  public static String text(String value) {
    if (value == null) return "";
    String folded =
        Normalizer.normalize(value, Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT)
            .replace('ё', 'е');
    return NOT_LETTER_OR_DIGIT.matcher(folded).replaceAll(" ").strip();
  }

  public static String addressKey(String addressLine) {
    if (addressLine == null) return "";
    String folded =
        Normalizer.normalize(addressLine, Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT)
            .replace('ё', 'е');
    String expanded =
        HYPHENATED_STREET_TYPES
            .matcher(folded)
            .replaceAll(match -> HYPHENATED_EXPANSIONS.get(match.group(1)));
    String separated = DIGIT_LETTER_BOUNDARY.matcher(text(expanded)).replaceAll(" ");
    return words(separated).stream()
        .map(word -> STREET_TYPES.getOrDefault(word, word))
        .filter(word -> !ADDRESS_NOISE.contains(word))
        .sorted()
        .collect(Collectors.joining(" "));
  }

  public static String nameKey(String name) {
    String normalized = text(name);
    String distinctive =
        words(normalized).stream()
            .filter(word -> !VENUE_WORDS.contains(word))
            .collect(Collectors.joining(" "));
    return distinctive.isEmpty() ? normalized : distinctive;
  }

  public static double similarity(String left, String right) {
    Set<String> first = trigrams(left);
    Set<String> second = trigrams(right);
    if (first.isEmpty() || second.isEmpty()) return 0;
    long shared = first.stream().filter(second::contains).count();
    return (double) shared / (first.size() + second.size() - shared);
  }

  private static Set<String> trigrams(String normalized) {
    Set<String> result = new HashSet<>();
    for (String word : words(normalized)) {
      int[] points = ("  " + word + " ").codePoints().toArray();
      for (int start = 0; start + 3 <= points.length; start++)
        result.add(new String(points, start, 3));
    }
    return result;
  }

  private static List<String> words(String normalized) {
    return Arrays.stream(normalized.split(" ")).filter(word -> !word.isEmpty()).toList();
  }
}
