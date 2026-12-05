package com.barofarm.shopping.product.domain.category;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 판매자가 선택할 수 있는 대분류·매대 조합. 로컬 시드와 같은 분류표를 읽는다. */
final class ShoppingShelves {

  private static final Set<String> PATHS = load();

  private ShoppingShelves() {
  }

  static boolean contains(String root, String shelf) {
    return PATHS.contains(root + "," + shelf);
  }

  private static Set<String> load() {
    var input = Objects.requireNonNull(ShoppingShelves.class.getResourceAsStream("/catalog/shopping-shelves.csv"));
    try (var reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
      return reader.lines().skip(1).collect(Collectors.toUnmodifiableSet());
    } catch (IOException ex) {
      throw new UncheckedIOException(ex);
    }
  }
}
