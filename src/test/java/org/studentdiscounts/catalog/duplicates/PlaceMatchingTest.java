package org.studentdiscounts.catalog.duplicates;

import static org.assertj.core.api.Assertions.assertThat;
import static org.studentdiscounts.catalog.duplicates.PlaceMatching.addressKey;
import static org.studentdiscounts.catalog.duplicates.PlaceMatching.nameKey;
import static org.studentdiscounts.catalog.duplicates.PlaceMatching.similarity;
import static org.studentdiscounts.catalog.duplicates.PlaceMatching.text;

import org.junit.jupiter.api.Test;

class PlaceMatchingTest {
  @Test
  void addressKeyIgnoresStreetAbbreviationsHouseWordPunctuationCaseAndWordOrder() {
    String expected = addressKey("Кронверкский проспект, 49");
    assertThat(addressKey("Кронверкский пр., д. 49")).isEqualTo(expected);
    assertThat(addressKey("пр-т Кронверкский, дом 49")).isEqualTo(expected);
    assertThat(addressKey("КРОНВЕРКСКИЙ  ПРОСП. 49")).isEqualTo(expected);
    assertThat(addressKey("г. Санкт-Петербург, Кронверкский пр-кт, 49"))
        .isEqualTo(addressKey("Санкт-Петербург, Кронверкский проспект 49"));
    assertThat(addressKey("Кронверкский проспект, 51")).isNotEqualTo(expected);
    assertThat(addressKey("Кронверкская улица, 49")).isNotEqualTo(expected);
  }

  @Test
  void houseLettersAndBuildingsMatchInEveryCommonSpelling() {
    assertThat(addressKey("ул. Ленина, 10А")).isEqualTo(addressKey("улица Ленина, д. 10 лит. А"));
    assertThat(addressKey("Невский пр., 28 к2"))
        .isEqualTo(addressKey("Невский проспект, 28, корп. 2"));
    assertThat(addressKey("б-р Новаторов, 11")).isEqualTo(addressKey("Новаторов бульвар 11"));
    assertThat(addressKey(null)).isEmpty();
  }

  @Test
  void textFoldsCaseYoCompatibilityFormsAndPunctuation() {
    assertThat(text("Ёлки-Палки №１")).isEqualTo("елки палки no1");
    assertThat(text("  «Зерно»!  ")).isEqualTo("зерно");
    assertThat(text(null)).isEmpty();
  }

  @Test
  void nameKeyComparesDistinctivePartWithoutVenueWords() {
    assertThat(nameKey("Кофейня «Зерно»")).isEqualTo("зерно");
    assertThat(nameKey("Кафе")).isEqualTo("кафе");
    assertThat(similarity(nameKey("Кофейня «Зерно»"), nameKey("Зерно"))).isEqualTo(1.0);
    assertThat(similarity(nameKey("Кофейня Зерно"), nameKey("Кофейня Бобы"))).isZero();
  }

  @Test
  void similarityIsSharedTrigramsOverAllTrigrams() {
    assertThat(similarity("зерно", "зерно")).isEqualTo(1.0);
    assertThat(similarity("зерно", "зерна")).isEqualTo(0.5);
    assertThat(similarity("", "зерно")).isZero();
    assertThat(similarity("зерно", "бобы")).isZero();
  }
}
