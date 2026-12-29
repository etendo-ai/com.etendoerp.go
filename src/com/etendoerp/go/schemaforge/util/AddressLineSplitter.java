/*
 * *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance with
 * the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright © 2021–2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */
package com.etendoerp.go.schemaforge.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;

/**
 * Splits a free-text printed address line (what the OCR reads as one string) into the structured
 * SEPA parts a new vendor's address takes while the {@code structured-address-for-sepa} flag is on
 * (ETP-5806 follow-up, ETP-6361): Street Name, Building Number and, only for a floor/door fragment,
 * Building Name. Pragmatic and scoped to the invoice-inbox OCR use case, not a general address
 * parser: when in doubt the text stays in the street and nothing is invented.
 *
 * <p>Rules, tried in this order on the line (after the optional locality strip):</p>
 * <ol>
 *   <li><b>Locality strip.</b> When the postal code and/or the city, read by the OCR into their own
 *       fields, also end the line ({@code "Calle Alcalá 120, 28009 Madrid"}), they are removed first:
 *       they already have a field. A city is stripped only when a comma/dash/line break separates it
 *       (so {@code "Calle Madrid"} keeps its name) or when the postal code precedes it.</li>
 *   <li><b>Street km N[,N]</b> ({@code "Ruta Provincial 15 km 29,5"}, {@code "Ruta 8 km 50"}): a
 *       kilometre marker ending the line (the word {@code km}, case-insensitive, optional dot, then an
 *       integer or a decimal with a comma or a dot) splits nothing: the whole line is the street and the
 *       number stays blank (it becomes {@code s/n} on save). Tried first so that neither the decimal
 *       comma nor the number after {@code km} is taken for a house number. A lone comma between two
 *       digits ({@code "Calle Mayor 12,5"}) is never a separator either.</li>
 *   <li><b>Street nº N[,] Detail</b> ({@code "Avenida de los Castros, número 41, Edificio
 *       Interfacultativo, planta 3"}): an explicit number marker, one of {@code número}, {@code numero},
 *       {@code num}, {@code núm}, {@code nº}, {@code n.º}, {@code n°} (case-insensitive, accents and the
 *       dot optional) or {@code no.} (the dot is required there, a bare {@code no} is a word), directly
 *       before a number token. The street is the text before the marker (the marker and its separators
 *       are dropped), the number is the token and whatever follows it up to the end of the line is the
 *       Building Name when it fits 35 characters, whatever it is. When it is
 *       longer, or when it starts with a postal-code-like token of 4 or more digits (a locality that was
 *       not stripped), nothing is invented: the line stays whole in the street, see the overflow rule at
 *       the end. A marker without a number after it is not a marker. Tried right after km, so that
 *       a number after the marker is never confused with a floor, whatever the words after it are.</li>
 *   <li><b>Street Number[,] Floor</b> ({@code "Calle Mayor 10, 2ºB"}): the number token is followed
 *       by a floor/door fragment; the fragment goes to the Building Name. A fragment is recognised
 *       only when it starts with an ordinal ({@code 2º}, {@code 3ª}) or a known word ({@code piso},
 *       {@code planta}, {@code puerta}, {@code bajo}, {@code izq}, {@code floor}, ...) and is short;
 *       anything else (a postal code and city that are not separate, free text) is never guessed.
 *       Tried before the trailing number so that {@code "Calle Mayor 10 piso 2"} does not take the floor
 *       for the number.</li>
 *   <li><b>Street[,] Number</b> ({@code "Calle Mayor 45"}, {@code "Paseo de la Castellana, 200"},
 *       {@code "Carrer de Balmes 12-14"}): a trailing number token, optionally with one letter or a
 *       {@code -}/{@code /} range, after a separator.</li>
 *   <li><b>Street s/n</b> ({@code "Calle Mayor s/n"}): the marker is dropped, the number stays blank.</li>
 *   <li><b>Number[,] Street</b> ({@code "45 Main Street"}): a leading number token, except when the
 *       remainder starts with a connector ({@code "25 de Mayo"}, {@code "5 del Pilar"}) because that
 *       number is part of the street name.</li>
 *   <li>Otherwise the whole line is the street and the number stays blank (a blank number with a
 *       street falls back to {@code "s/n"} downstream, see
 *       {@link StructuredAddressComposer#effectiveBuildingNumber}).</li>
 * </ol>
 *
 * <p><b>A number after a floor/door word is never the house number</b> (rules "Number[,] Floor" and
 * "Street[,] Number"): when the token before the number is one of the floor/door words ({@code planta},
 * {@code piso}, {@code puerta}, {@code esc}, ..., optional trailing dot), the number belongs to it.
 * {@code "Calle Mayor planta 3"} stays whole in the street with a blank number (the safest outcome: the
 * street is the full text and the number becomes {@code s/n}); when a real number comes BEFORE the
 * floor word, the floor fragment goes to the Building Name (rule "Number[,] Floor" or the marker rule,
 * {@code "Calle Mayor 10, planta 3"}).</p>
 *
 * <p><b>Overflow rule</b>, applied to the final result of every path: when the street is longer than
 * {@link StructuredAddressComposer#streetNameMaxLength()} (60) it is cut at the last comma, or when it has
 * none at the last blank, at or before that length (never inside a word), and the remainder is moved to
 * the Building Name ({@code "rest, detail"} when a detail exists already) provided the result fits
 * {@link StructuredAddressComposer#buildingNameMaxLength()} (35). When nothing fits the street is left as it is:
 * the confirmation then refuses it with {@code vendor_address_too_long} instead of the engine's raw
 * message. The number is never touched by this rule.</p>
 *
 * <p>Implemented as manual character scans, no regular expressions: the text is read from a scanned
 * document and is not length- or content-bounded, so it is treated as adversarial input (CWE-1333,
 * polynomial backtracking). Every scan is linear.</p>
 */
public final class AddressLineSplitter {

  /** The result of {@link #split}: every part is trimmed, blank when absent, never {@code null}. */
  public record Parts(String street, String number, String detail) {
  }

  private static final Parts EMPTY = new Parts("", "", "");
  private static final int MAX_NUMBER_LENGTH = StructuredAddressComposer.buildingNumberMaxLength();
  private static final int MAX_DETAIL_LENGTH = StructuredAddressComposer.buildingNameMaxLength();
  private static final int MAX_DETAIL_TOKENS = 4;
  private static final int MAX_ORDINAL_DIGITS = 2;

  /** Words that start a floor/door fragment (lowercase, without the trailing dot). */
  private static final Set<String> DETAIL_WORDS = Set.of("piso", "planta", "esc", "escalera", "pta",
      "puerta", "bajo", "bajos", "bj", "entresuelo", "atico", "ático", "local", "oficina", "ofic",
      "portal", "bloque", "blq", "apto", "apt", "apartamento", "floor", "fl", "flat", "suite", "ste",
      "unit", "door", "izq", "izda", "dcha", "der", "izquierda", "derecha");

  /**
   * Explicit number markers, lowercase, dots removed ({@code n.º} is {@code nº}). A bare {@code no}
   * is NOT here: it is a marker only with its dot, see {@link #isNumberMarker}.
   */
  private static final Set<String> NUMBER_MARKERS = Set.of("numero", "número", "num", "núm", "nº",
      "n°");

  /** Digits a token needs to be taken for a postal code that was not stripped from the line. */
  private static final int MIN_POSTAL_DIGITS = 4;

  /** Words after a leading number that make it part of the street name ({@code "25 de Mayo"}). */
  private static final Set<String> NAME_CONNECTORS = Set.of("de", "del", "da", "do", "di");

  /** What the overflow cut strips at both ends of the parts it separates: commas and blanks. */
  private static final String OVERFLOW_STRIP = ", \t\n\r\f";

  private AddressLineSplitter() {
  }

  /**
   * Splits a line without locality to strip.
   *
   * @param addressLine the printed address line, may be {@code null} or blank
   * @return the parts, never {@code null}
   */
  public static Parts split(String addressLine) {
    return split(addressLine, null, null);
  }

  /**
   * Splits a line; the postal code and the city read separately are stripped off its end first.
   *
   * @param addressLine the printed address line, may be {@code null} or blank
   * @param postalCode  the postal code read into its own field, may be {@code null}
   * @param city        the city read into its own field, may be {@code null}
   * @return the parts, never {@code null}
   */
  public static Parts split(String addressLine, String postalCode, String city) {
    String trimmed = StringUtils.trim(addressLine);
    if (StringUtils.isBlank(trimmed)) {
      return EMPTY;
    }
    String line = stripLocality(trimmed, StringUtils.trimToEmpty(postalCode),
        StringUtils.trimToEmpty(city));
    Parts found = kilometreMarker(line);
    if (found == null) {
      found = numberMarker(line);
    }
    if (found == null) {
      found = numberThenDetail(line);
    }
    if (found == null) {
      found = trailingNumber(line);
    }
    if (found == null) {
      found = withoutNumber(line);
    }
    if (found == null) {
      found = leadingNumber(line);
    }
    return fitStreet(found != null ? found : new Parts(line, "", ""));
  }

  // ── Locality strip ───────────────────────────────────────────────────────────────────────────

  private static String stripLocality(String line, String postalCode, String city) {
    String current = line;
    for (int pass = 0; pass < 2; pass++) {
      String next = stripSuffix(current, postalCode, null);
      if (next.equals(current)) {
        next = stripSuffix(current, city, postalCode);
      }
      if (next.equals(current)) {
        break;
      }
      current = next;
    }
    return current;
  }

  /**
   * Removes {@code suffix} from the end of {@code line}, ignoring case, when it is a whole word
   * separated from a non-blank rest. With a non-{@code null} {@code postalCode} (the suffix is a
   * city) the gap must hold a comma, dash or line break, or the postal code must come right
   * before it, so a street named after the city ({@code "Calle Madrid"}) is kept.
   */
  private static String stripSuffix(String line, String suffix, String postalCode) {
    if (suffix.isEmpty() || line.length() <= suffix.length()
        || !StringUtils.endsWithIgnoreCase(line, suffix)) {
      return line;
    }
    int cut = line.length() - suffix.length();
    int gapStart = cut;
    while (gapStart > 0 && isGapChar(line.charAt(gapStart - 1))) {
      gapStart--;
    }
    if (gapStart == cut || gapStart == 0) {
      return line;
    }
    String gap = line.substring(gapStart, cut);
    String rest = line.substring(0, gapStart);
    if (postalCode != null && !hasDelimiter(gap) && !endsWithPostalCode(rest, postalCode)) {
      return line;
    }
    return rest;
  }

  private static boolean hasDelimiter(String gap) {
    return gap.indexOf(',') >= 0 || gap.indexOf('-') >= 0 || gap.indexOf('\n') >= 0
        || gap.indexOf('\r') >= 0;
  }

  /** Whether the text before a city ends in the postal code (that was not stripped yet). */
  private static boolean endsWithPostalCode(String rest, String postalCode) {
    return !postalCode.isEmpty() && StringUtils.endsWithIgnoreCase(rest, postalCode);
  }

  private static boolean isGapChar(char c) {
    return isSeparator(c) || c == '-';
  }

  // ── Street km N[,N] ──────────────────────────────────────────────────────────────────────────

  /**
   * "Street km 29,5": a kilometre marker {@code km[.] N[,N|.N]} ending the line (a road, not a
   * street with a house number) splits NOTHING: the whole line is the street and the number stays
   * blank, which the save then turns into {@code s/n} as for any street without a number (QA,
   * ETP-6843 CP-19; {@code "km 5"} alone included). {@code null} when the line does not end that way or
   * the marker is not a whole word ({@code "Pokm 3"} is street {@code Pokm}, number {@code 3}). Scans
   * backwards, once.
   */
  private static Parts kilometreMarker(String line) {
    int digitsEnd = line.length();
    int pos = skipDigitsBack(line, digitsEnd);
    if (pos == digitsEnd) {
      return null;
    }
    if (pos > 1 && isDecimalMark(line.charAt(pos - 1)) && isAsciiDigit(line.charAt(pos - 2))) {
      pos = skipDigitsBack(line, pos - 1);
    }
    while (pos > 0 && (line.charAt(pos - 1) == ' ' || line.charAt(pos - 1) == '\t')) {
      pos--;
    }
    if (pos > 0 && line.charAt(pos - 1) == '.') {
      pos--;
    }
    return endsWithKmWord(line, pos) ? new Parts(line, "", "") : null;
  }

  /** The index where the run of ASCII digits that ends at {@code end} starts. */
  private static int skipDigitsBack(String line, int end) {
    int pos = end;
    while (pos > 0 && isAsciiDigit(line.charAt(pos - 1))) {
      pos--;
    }
    return pos;
  }

  /** Whether {@code km} (any case) ends at {@code end} and is a whole word: nothing or a gap before it. */
  private static boolean endsWithKmWord(String line, int end) {
    if (end < 2 || !line.regionMatches(true, end - 2, "km", 0, 2)) {
      return false;
    }
    int kmStart = end - 2;
    return kmStart == 0 || isGapChar(line.charAt(kmStart - 1));
  }

  // ── Street nº N[,] Detail ────────────────────────────────────────────────────────────────────

  /**
   * "Street nº 41, Edificio X, planta 3": an explicit number marker directly before a number token.
   * The street is what precedes the marker, the number is the token and what follows it is the
   * Building Name when it fits. {@code null} when there is no marker followed by a number (or the
   * street before it is empty), or when the text after the number starts with a postal-code-like
   * token (the later rules then decide); a remainder that does not fit leaves the whole line in the
   * street. One forward pass over the tokens.
   */
  private static Parts numberMarker(String line) {
    List<int[]> tokens = tokens(line);
    for (int i = 1; i < tokens.size() - 1; i++) {
      int[] number = tokens.get(i + 1);
      if (isNumberMarker(line.substring(tokens.get(i)[0], tokens.get(i)[1]))
          && isNumberToken(line, number[0], number[1])
          && number[1] - number[0] <= MAX_NUMBER_LENGTH) {
        return markedNumber(line, tokens.get(i)[0], number);
      }
    }
    return null;
  }

  /** The split around the marker that starts at {@code markerStart}, {@code number} being its token. */
  private static Parts markedNumber(String line, int markerStart, int[] number) {
    int streetEnd = markerStart;
    while (streetEnd > 0 && isGapChar(line.charAt(streetEnd - 1))) {
      streetEnd--;
    }
    if (streetEnd == 0) {
      return null;
    }
    int detailStart = number[1];
    while (detailStart < line.length() && isGapChar(line.charAt(detailStart))) {
      detailStart++;
    }
    int detailEnd = line.length();
    while (detailEnd > detailStart && isGapChar(line.charAt(detailEnd - 1))) {
      detailEnd--;
    }
    if (startsWithPostalCode(line, detailStart, detailEnd)) {
      return null;
    }
    if (detailEnd - detailStart > MAX_DETAIL_LENGTH) {
      return new Parts(line, "", "");
    }
    return new Parts(line.substring(0, streetEnd), line.substring(number[0], number[1]),
        line.substring(detailStart, detailEnd));
  }

  /**
   * Whether the token is a number marker: {@code número}, {@code numero}, {@code num}, {@code núm},
   * {@code nº}, {@code n.º}, {@code n°} (any case, dots ignored) or {@code no.}. The bare word
   * {@code no} is not one.
   */
  private static boolean isNumberMarker(String token) {
    String lower = token.toLowerCase(Locale.ROOT);
    String bare = lower.replace(".", "");
    if ("no".equals(bare)) {
      return lower.endsWith(".");
    }
    return NUMBER_MARKERS.contains(bare);
  }

  /** Whether the first token of {@code [start, end)} is a run of 4 or more digits. */
  private static boolean startsWithPostalCode(String line, int start, int end) {
    int pos = start;
    while (pos < end && isAsciiDigit(line.charAt(pos))) {
      pos++;
    }
    return pos - start >= MIN_POSTAL_DIGITS && (pos == end || isSeparator(line.charAt(pos)));
  }

  /**
   * Whether the word that ends at {@code end} (the blanks and commas before {@code end} not counted)
   * is a floor/door word: the number that follows it belongs to it, never to the street.
   */
  private static boolean endsWithDetailWord(String line, int end) {
    int wordStart = end;
    while (wordStart > 0 && !isSeparator(line.charAt(wordStart - 1))) {
      wordStart--;
    }
    return wordStart < end && DETAIL_WORDS.contains(
        StringUtils.stripEnd(line.substring(wordStart, end), ".").toLowerCase(Locale.ROOT));
  }

  // ── Street overflow ──────────────────────────────────────────────────────────────────────────

  /**
   * The overflow rule: a street longer than the Street Name cap is cut at the last comma (else the
   * last blank) at or before the cap and the remainder goes to the Building Name, when the result
   * fits it; otherwise the parts are returned unchanged. Two backward scans at most, no regex.
   */
  private static Parts fitStreet(Parts parts) {
    String street = parts.street();
    int max = StructuredAddressComposer.streetNameMaxLength();
    if (street.length() <= max) {
      return parts;
    }
    int cut = street.lastIndexOf(',', max);
    for (int i = Math.min(max, street.length() - 1); cut < 0 && i > 0; i--) {
      if (isSeparator(street.charAt(i))) {
        cut = i;
      }
    }
    if (cut <= 0) {
      return parts;
    }
    String kept = StringUtils.stripEnd(street.substring(0, cut), OVERFLOW_STRIP);
    String rest = StringUtils.strip(street.substring(cut + 1), OVERFLOW_STRIP);
    String detail = rest.isEmpty() || parts.detail().isEmpty() ? rest + parts.detail()
        : rest + ", " + parts.detail();
    if (kept.isEmpty() || detail.length() > MAX_DETAIL_LENGTH) {
      return parts;
    }
    return new Parts(kept, parts.number(), detail);
  }

  // ── Street[,] Number ─────────────────────────────────────────────────────────────────────────

  private static Parts trailingNumber(String line) {
    int numberStart = numberStartBefore(line, line.length());
    if (numberStart < 0 || line.length() - numberStart > MAX_NUMBER_LENGTH) {
      return null;
    }
    int sepStart = numberStart;
    while (sepStart > 0 && isSeparator(line.charAt(sepStart - 1))) {
      sepStart--;
    }
    if (sepStart == numberStart || sepStart == 0) {
      return null;
    }
    if (isDecimalComma(line, sepStart, numberStart) || endsWithDetailWord(line, sepStart)) {
      return null;
    }
    String street = StringUtils.stripEnd(line.substring(0, sepStart).trim(), ", ");
    return new Parts(street, line.substring(numberStart), "");
  }

  /** A lone comma with a digit on each side ({@code "29,5"}): a decimal mark, not a separator. */
  private static boolean isDecimalComma(String line, int sepStart, int numberStart) {
    return numberStart - sepStart == 1 && line.charAt(sepStart) == ','
        && isAsciiDigit(line.charAt(sepStart - 1)) && isAsciiDigit(line.charAt(numberStart));
  }

  /**
   * The start of the number token that ends at {@code end}: {@code \d+[A-Za-z]?}, optionally
   * followed by a {@code -} or {@code /} and a second {@code \d+[A-Za-z]?}. {@code -1} when there is
   * none. Scans backwards, once.
   */
  private static int numberStartBefore(String text, int end) {
    int pos = end;
    if (pos > 0 && isAsciiLetter(text.charAt(pos - 1))) {
      pos--;
    }
    int digitsEnd = pos;
    while (pos > 0 && isAsciiDigit(text.charAt(pos - 1))) {
      pos--;
    }
    if (pos == digitsEnd) {
      return -1;
    }
    int start = pos;
    if (start > 1 && isRangeChar(text.charAt(start - 1))) {
      int before = start - 1;
      if (before > 0 && isAsciiLetter(text.charAt(before - 1))) {
        before--;
      }
      int firstDigits = before;
      while (firstDigits > 0 && isAsciiDigit(text.charAt(firstDigits - 1))) {
        firstDigits--;
      }
      if (firstDigits < before) {
        start = firstDigits;
      }
    }
    return start;
  }

  /** "Street s/n" (no number printed): the street without the marker; the number stays blank. */
  private static Parts withoutNumber(String line) {
    String marker = "s/n";
    if (line.length() <= marker.length() || !StringUtils.endsWithIgnoreCase(line, marker)) {
      return null;
    }
    int cut = line.length() - marker.length();
    if (!isSeparator(line.charAt(cut - 1))) {
      return null;
    }
    String street = StringUtils.stripEnd(line.substring(0, cut).trim(), ", ");
    return street.isEmpty() ? null : new Parts(street, "", "");
  }

  // ── Street Number[,] Floor ───────────────────────────────────────────────────────────────────

  /** A number token followed by a floor/door fragment; the first one that fits wins. */
  private static Parts numberThenDetail(String line) {
    List<int[]> tokens = tokens(line);
    Parts found = null;
    for (int i = 1; found == null && i < tokens.size() - 1; i++) {
      found = numberDetailAt(line, tokens, i);
    }
    return found;
  }

  /** The split when the token at {@code i} is the number and the rest is a floor/door fragment, else null. */
  private static Parts numberDetailAt(String line, List<int[]> tokens, int i) {
    int[] token = tokens.get(i);
    if (!isNumberToken(line, token[0], token[1]) || token[1] - token[0] > MAX_NUMBER_LENGTH) {
      return null;
    }
    int detailStart = tokens.get(i + 1)[0];
    if (line.length() - detailStart > MAX_DETAIL_LENGTH) {
      return null;
    }
    String detail = line.substring(detailStart).trim();
    if (!isFloorFragment(detail)) {
      return null;
    }
    int sepStart = token[0];
    while (sepStart > 0 && isSeparator(line.charAt(sepStart - 1))) {
      sepStart--;
    }
    String street = StringUtils.stripEnd(line.substring(0, sepStart).trim(), ", ");
    if (street.isEmpty() || endsWithDetailWord(line, sepStart)) {
      return null;
    }
    return new Parts(street, line.substring(token[0], token[1]), detail);
  }

  /** {@code [start, end)} of every maximal run of non-separator characters. */
  private static List<int[]> tokens(String line) {
    List<int[]> out = new ArrayList<>();
    int pos = 0;
    int length = line.length();
    while (pos < length) {
      while (pos < length && isSeparator(line.charAt(pos))) {
        pos++;
      }
      int start = pos;
      while (pos < length && !isSeparator(line.charAt(pos))) {
        pos++;
      }
      if (pos > start) {
        out.add(new int[] {start, pos});
      }
    }
    return out;
  }

  private static boolean isNumberToken(String text, int start, int end) {
    return numberStartBefore(text, end) == start;
  }

  /** Whether the text is a short floor/door fragment: starts with an ordinal or a known word. */
  private static boolean isFloorFragment(String fragment) {
    if (fragment.isEmpty() || fragment.length() > MAX_DETAIL_LENGTH) {
      return false;
    }
    List<int[]> parts = tokens(fragment);
    if (parts.isEmpty() || parts.size() > MAX_DETAIL_TOKENS) {
      return false;
    }
    String first = fragment.substring(parts.get(0)[0], parts.get(0)[1]);
    return startsWithOrdinal(first) || DETAIL_WORDS.contains(
        StringUtils.stripEnd(first, ".").toLowerCase(Locale.ROOT));
  }

  /** {@code 2º}, {@code 3ª}, {@code 12°}: one or two digits and an ordinal indicator. */
  private static boolean startsWithOrdinal(String token) {
    int digits = 0;
    while (digits < token.length() && isAsciiDigit(token.charAt(digits))) {
      digits++;
    }
    return digits > 0 && digits <= MAX_ORDINAL_DIGITS && digits < token.length()
        && isOrdinalIndicator(token.charAt(digits));
  }

  // ── Number[,] Street ─────────────────────────────────────────────────────────────────────────

  private static Parts leadingNumber(String line) {
    int length = line.length();
    int digitsEnd = 0;
    while (digitsEnd < length && isAsciiDigit(line.charAt(digitsEnd))) {
      digitsEnd++;
    }
    if (digitsEnd == 0) {
      return null;
    }
    int numberEnd = digitsEnd;
    if (numberEnd < length && isAsciiLetter(line.charAt(numberEnd))) {
      numberEnd++;
    }
    int sepEnd = numberEnd;
    while (sepEnd < length && isSeparator(line.charAt(sepEnd))) {
      sepEnd++;
    }
    if (sepEnd == numberEnd || sepEnd == length || numberEnd > MAX_NUMBER_LENGTH) {
      return null;
    }
    String street = line.substring(sepEnd).trim();
    if (startsWithConnector(street)) {
      return null;
    }
    return new Parts(street, line.substring(0, numberEnd), "");
  }

  private static boolean startsWithConnector(String street) {
    int end = 0;
    while (end < street.length() && !isSeparator(street.charAt(end))) {
      end++;
    }
    return NAME_CONNECTORS.contains(street.substring(0, end).toLowerCase(Locale.ROOT));
  }

  // ── Character classes ────────────────────────────────────────────────────────────────────────

  private static boolean isAsciiDigit(char c) {
    return c >= '0' && c <= '9';
  }

  private static boolean isAsciiLetter(char c) {
    return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
  }

  private static boolean isDecimalMark(char c) {
    return c == ',' || c == '.';
  }

  private static boolean isRangeChar(char c) {
    return c == '-' || c == '/';
  }

  private static boolean isOrdinalIndicator(char c) {
    return c == 'º' || c == 'ª' || c == '°';
  }

  /** Matches regex {@code \s} (ASCII, default flags) or a comma. */
  private static boolean isSeparator(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == (char) 0x0B || c == '\f' || c == '\r'
        || c == ',';
  }
}
