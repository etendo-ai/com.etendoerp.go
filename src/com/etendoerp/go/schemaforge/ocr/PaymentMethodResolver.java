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

package com.etendoerp.go.schemaforge.ocr;

import static com.etendoerp.go.schemaforge.ocr.InboxDocument.PM_DEFAULT;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.PM_HISTORY;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.PM_PRINTED;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.PM_SIMILAR;
import static com.etendoerp.go.schemaforge.ocr.InboxDocument.PM_VENDOR;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import org.openbravo.dal.service.OBDal;

/**
 * The payment method of a purchase invoice read from a supplier document (ETP-6890), shared by the
 * invoice inbox and the MCP document review so both propose the same method with the same source.
 *
 * <p>Priority: the method the document prints, else the vendor's history (memory), else the vendor
 * card, else the system default of the purchase invoice header, else empty.</p>
 * <ul>
 *   <li><b>Printed.</b> The text is matched against the ACTIVE payment methods of the client that
 *   can pay ({@code Payout_Allow = 'Y'}). One match is selected; several are returned as
 *   candidates with nothing selected; none leaves the method empty. A method the document prints is
 *   never replaced by memory, the card or the default, and a method that does not exist is never
 *   created. Direct debit wording (recibo, domiciliado, adeudo, SEPA) only ever matches a direct
 *   debit method, never a transfer. Already-paid wording ("Pagado con tarjeta") only recognises
 *   the method: nothing is ever marked paid here.</li>
 *   <li><b>Memory.</b> Applies only when the last three confirmed purchase invoices of the vendor
 *   (newest first by invoice date, then creation) all have the same non-null method. It never
 *   modifies the vendor card. A new vendor ({@code vendorId == null}) has no history and no
 *   card.</li>
 * </ul>
 * Every lookup is total about the database: the caller decides what an empty answer means.
 */
public final class PaymentMethodResolver {

  /** A payment method: its id and name. */
  public record Method(String id, String name) {
  }

  /**
   * A method offered to the person with its whole-text similarity to what the document printed.
   *
   * @param id         the method id
   * @param name       the method name
   * @param similarity percent 0 to 100 (low or 0 for a method only a rule proposed)
   */
  public record Suggestion(String id, String name, int similarity) {
  }

  /**
   * The outcome.
   *
   * @param method      the chosen method, {@code null} when none
   * @param source      one of the {@code PM_*} sources, {@code null} when there is no method
   * @param raw         the method text the document printed, {@code null} when it printed none
   * @param candidates  the methods an ambiguous printed text matched by the rules (empty otherwise)
   * @param similarity  percent of a method chosen by similarity ({@code PM_SIMILAR}), else {@code null}
   * @param suggestions the selector's suggestions, best first: present when a method was printed
   *                    but the rules did not settle on one (empty or chosen by similarity)
   */
  public record Resolution(Method method, String source, String raw, List<Method> candidates,
      Integer similarity, List<Suggestion> suggestions) {

    /**
     * A resolution without similarity data.
     *
     * @param method     the resolved method, {@code null} when none
     * @param source     where it came from
     * @param raw        the printed text echoed back
     * @param candidates the methods the text may mean
     */
    public Resolution(Method method, String source, String raw, List<Method> candidates) {
      this(method, source, raw, candidates, null, List.of());
    }
  }

  /**
   * The families of methods the printed wording is recognised by. A stem ending in {@code *} matches
   * any word that starts with it; a stem with a space is a phrase; the others match a whole word
   * only (so "sepa" is not "separado"). Bare "debit" is deliberately NOT direct debit: "tarjeta de
   * debito" is a card.
   */
  private enum Family {
    TRANSFER("transfer*", "wire", "swift"),
    DIRECT_DEBIT("recibo", "recibos", "domicili*", "adeudo*", "sepa", "direct debit",
        "debito directo"),
    CARD("tarjeta*", "card", "visa", "mastercard", "tpv"),
    CASH("efectivo", "contado", "cash", "metalico"),
    CHEQUE("cheque*", "check", "talon"),
    PROMISSORY("pagare", "pagares");

    private final String[] stems;

    Family(String... stems) {
      this.stems = stems;
    }

    boolean in(String normalized) {
      String padded = " " + normalized + " ";
      for (String stem : stems) {
        if (stem.indexOf(' ') >= 0) {
          if (padded.contains(" " + stem + " ")) {
            return true;
          }
          continue;
        }
        if (wordMatches(normalized, stem)) {
          return true;
        }
      }
      return false;
    }

    private static boolean wordMatches(String normalized, String stem) {
      boolean prefix = stem.endsWith("*");
      for (String word : normalized.split(" ")) {
        if (prefix ? word.startsWith(stem.substring(0, stem.length() - 1)) : word.equals(stem)) {
          return true;
        }
      }
      return false;
    }
  }

  /** Words that, besides the families, name an instrument of payment (for the terms fallback). */
  private static final Set<String> EXTRA_INSTRUMENTS = Set.of("confirming", "bizum", "giro",
      "giros", "letra", "letras", "paypal", "bitcoin", "cripto", "criptomoneda", "compensacion",
      "bonifico", "contrareembolso", "reembolso");

  /**
   * Words that carry no payment method: payment STATE ("pagado", "cobrado", "paid"), connectors,
   * and generic time words. A text made only of these (and numbers) prints no method.
   */
  private static final Set<String> NOISE = Set.of("pagado", "pagada", "pagados", "pagadas",
      "cobrado", "cobrada", "abonado", "abonada", "liquidado", "liquidada", "pago", "pagos",
      "plazo", "plazos", "factura", "facturas", "paid", "payment", "pay", "settled", "invoice",
      "el", "la", "los", "las", "lo", "en", "de", "del", "al", "a", "por", "con", "mediante",
      "via", "on", "by", "with", "the", "y", "e", "o", "and", "or", "se", "ha", "han", "fecha",
      "dia", "dias", "day", "days", "mes", "meses", "month", "months", "vencimiento", "due",
      "date", "net", "inmediato", "inmediata", "immediate", "ya", "already", "total", "pendiente",
      "n", "no", "num", "numero", "iban", "bic", "ccc", "cuenta", "account", "banco", "bank");

  /**
   * Words of a method NAME that are no evidence on their own: articles, prepositions and generic
   * payment words (Spanish and English). A method whose name has no other word of 3 or more
   * letters ("Pago", "Banco", "Cuenta", "De", "A") only matches when the whole text equals its name.
   * "bancaria" is deliberately not here: "Transferencia bancaria" needs it. It does not count as
   * evidence when it is the only word left ("Cuenta bancaria").
   */
  private static final Set<String> GENERIC = Set.of("de", "del", "la", "el", "los", "las", "un",
      "una", "a", "al", "en", "con", "por", "para", "y", "o", "e", "contra", "mediante", "via",
      "forma", "formas", "metodo", "medio", "tipo", "pago", "pagos", "pagar", "banco", "cuenta",
      "of", "the", "by", "with", "in", "on", "for", "and", "or", "to", "payment", "pay", "method",
      "form", "way", "bank", "account", "type");
  private static final Set<String> BANKISH = Set.of("bancaria", "bancario", "bancarias",
      "bancarios", "banking");
  private static final int MIN_EVIDENCE = 3;

  /**
   * Wording that makes a card a non-payment card ("Tarjeta de fidelidad", "loyalty card",
   * "gift card"): the card word is not a hit for the card family within a few words of one of these.
   */
  private static final Set<String> NON_PAYMENT_CARD = Set.of("fidelidad", "fidelizacion", "loyalty",
      "regalo", "gift", "puntos", "points", "club", "socio", "socios", "descuento", "descuentos");
  private static final int CARD_WINDOW = 3;

  /** Words that negate what follows in the same clause ("no se admite efectivo"). */
  private static final Set<String> NEGATIONS = Set.of("no", "sin", "not", "nunca", "never",
      "except", "excepto", "salvo", "ni", "tampoco", "without", "non", "neither", "nor");

  private static final int MEMORY_SIZE = 3;
  /** Start of an IBAN: country code and two check digits, not glued to a longer word. */
  private static final Pattern IBAN_START = Pattern.compile(
      "(?<![A-Za-z0-9])[A-Za-z]{2}\\d{2}");
  /** Known IBAN lengths; any other country is bounded by the longest IBAN (34). */
  private static final Map<String, Integer> IBAN_LENGTH = Map.ofEntries(Map.entry("ES", 24),
      Map.entry("FR", 27), Map.entry("DE", 22), Map.entry("IT", 27), Map.entry("PT", 25),
      Map.entry("GB", 22), Map.entry("NL", 18), Map.entry("BE", 16), Map.entry("IE", 22),
      Map.entry("AT", 20), Map.entry("CH", 21), Map.entry("LU", 20), Map.entry("PL", 28),
      Map.entry("SE", 24), Map.entry("DK", 18), Map.entry("NO", 15), Map.entry("FI", 18));
  private static final String TARJETA = "tarjeta";
  private static final int IBAN_MAX = 34;
  private static final int IBAN_MIN = 15;
  private static final int GROUP_MAX = 4;
  private static final Pattern DIACRITICS = Pattern.compile("\\p{M}+");
  private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");
  private static final Pattern LINE_BREAK = Pattern.compile("[\\r\\n\\u2028\\u2029]+");
  private static final Pattern CONTROL = Pattern.compile("[[\\p{Cntrl}\\p{Cf}]&&[^\\n]]+");
  private static final Pattern WORD = Pattern.compile("[\\p{L}][\\p{L}\\p{N}]*");
  private static final Pattern CLAUSE = Pattern.compile("[.;:,\\n\\r|()]+");
  private static final Pattern DIRECT_DEBIT_PHRASE = Pattern.compile(
      "(?iu)direct\\s+debit|d[eé]bito\\s+directo");

  private static final String SQL_METHODS = """
      select m.fin_paymentmethod_id, m.name
      from fin_paymentmethod m
      where m.ad_client_id = ? and m.isactive = 'Y' and m.payout_allow = 'Y'
        and ad_isorgincluded(?, m.ad_org_id, m.ad_client_id) <> -1
      """;
  private static final String ORDER_METHODS =
      " order by (m.ad_org_id = ?) desc, m.name, m.fin_paymentmethod_id";
  private static final String SQL_HISTORY = """
      select i.fin_paymentmethod_id
      from c_invoice i
      join c_doctype d on d.c_doctype_id = i.c_doctypetarget_id
      where i.issotrx = 'N' and i.docstatus in ('CO', 'CL') and d.docbasetype = 'API'
        and i.c_bpartner_id = ? and i.ad_client_id = ?
      order by i.dateinvoiced desc, i.created desc
      limit 3
      """;
  private static final String SQL_VENDOR_CARD = """
      select po_paymentmethod_id from c_bpartner where c_bpartner_id = ? and ad_client_id = ?
      """;

  private PaymentMethodResolver() {
  }

  /**
   * Resolves the method of a document.
   *
   * @param clientId       the client of the document
   * @param orgId          the organization of the document
   * @param vendorId       the existing vendor, {@code null} for a new or unknown contact
   * @param printedMethod  {@code payment_method_raw} of the extraction, may be blank
   * @param printedTerms   {@code payment_terms_raw}: only a fallback to recognise a method the model
   *                       left inside the condition text, may be blank
   * @param defaultMethod  the system default of the purchase invoice header (a method id), asked
   *                       only when nothing earlier applies
   * @return the resolution; never {@code null}
   */
  public static Resolution resolve(String clientId, String orgId, String vendorId,
      String printedMethod, String printedTerms, Supplier<Optional<String>> defaultMethod) {
    List<Method> pool = methods(clientId, orgId);
    String printed = printedText(printedMethod, printedTerms);
    if (printed != null) {
      Selection selected = selection(printed, pool);
      List<Method> hits = selected.methods();
      String raw = echo(printed);
      if (hits.size() == 1) {
        return new Resolution(hits.get(0), PM_PRINTED, raw, List.of());
      }
      return bySimilarity(printed, raw, selected, pool);
    }
    if (vendorId != null) {
      Method remembered = fromId(pool, memory(clientId, vendorId));
      if (remembered != null) {
        return new Resolution(remembered, PM_HISTORY, null, List.of());
      }
      Method card = fromId(pool, vendorCard(clientId, vendorId));
      if (card != null) {
        return new Resolution(card, PM_VENDOR, null, List.of());
      }
    }
    Method standard = defaultMethod == null ? null
        : fromId(pool, defaultMethod.get().orElse(null));
    return standard == null ? new Resolution(null, null, null, List.of())
        : new Resolution(standard, PM_DEFAULT, null, List.of());
  }

  /**
   * The method text a document prints, or {@code null} when it prints none. The method text itself
   * when it says something about a method; a text made only of payment-state words ("Pagado",
   * "Factura pagada", a date) prints none. When the method text is absent, the instrument words of
   * the payment condition text (transfer, bizum, pagare...) stand in for it, so a method the model
   * left inside the condition is still seen (and an unknown one still reported).
   *
   * @param printedMethod {@code payment_method_raw}, may be blank
   * @param printedTerms  {@code payment_terms_raw}, may be blank
   * @return the full text (not capped), {@code null} when none
   */
  public static String printedText(String printedMethod, String printedTerms) {
    String method = clean(printedMethod);
    if (meaningful(method)) {
      return method;
    }
    return instrumentWords(clean(printedTerms));
  }

  /** The longest text echoed back in a response or stored, with an ellipsis when it was cut. */
  static final int MAX_ECHO = 200;

  /**
   * The text as echoed to the client: control characters already gone, capped at
   * {@value #MAX_ECHO} characters. Matching never uses it: it uses the full text.
   *
   * @param text the full text, may be {@code null}
   * @return the echo, {@code null} for a blank text
   */
  public static String echo(String text) {
    String clean = collapseLineBreaks(clean(text));
    if (clean.isEmpty()) {
      return null;
    }
    return clean.length() <= MAX_ECHO ? clean : clean.substring(0, MAX_ECHO - 1).stripTrailing()
        + "\u2026";
  }

  /** Every run of whitespace that holds a line break becomes one space (no regex backtracking). */
  private static String collapseLineBreaks(String text) {
    StringBuilder out = new StringBuilder(text.length());
    int i = 0;
    while (i < text.length()) {
      if (!isRegexSpace(text.charAt(i))) {
        out.append(text.charAt(i++));
        continue;
      }
      int end = i;
      boolean lineBreak = false;
      while (end < text.length() && isRegexSpace(text.charAt(end))) {
        lineBreak |= text.charAt(end) == '\n';
        end++;
      }
      out.append(lineBreak ? " " : text.substring(i, end));
      i = end;
    }
    return out.toString();
  }

  /** The characters of the regex {@code \s}: space, tab, line feed, vertical tab, form feed, CR. */
  private static boolean isRegexSpace(char c) {
    return c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r';
  }

  /**
   * Control characters become spaces, but a line break stays one (a clause separator for the
   * negation filter): {@code "Efectivo\nNo se aceptan tarjetas"} is two statements.
   */
  private static String clean(String text) {
    if (text == null) {
      return "";
    }
    String lines = LINE_BREAK.matcher(text).replaceAll("\n");
    return CONTROL.matcher(lines).replaceAll(" ").trim();
  }

  /** Whether the text says anything about a method: words left after state words, numbers, IBANs. */
  private static boolean meaningful(String text) {
    for (String word : normalize(stripIban(text)).split(" ")) {
      if (!word.isEmpty() && !NOISE.contains(word) && !word.chars().allMatch(Character::isDigit)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The instrument words of a payment condition text as written, {@code null} when there is none.
   * Negated clauses are ignored ("no se admite efectivo"), but when the ONLY instrument words are
   * negated, those clauses are returned as the printed text: the method is then empty and mandatory
   * with the hint, exactly as the same text in the method field (never the chain default, which
   * could be the very method the document refuses).
   */
  private static String instrumentWords(String terms) {
    if (terms.isEmpty()) {
      return null;
    }
    String kept = dropNegated(terms);
    List<String> found = instrumentTokens(kept);
    if (!found.isEmpty()) {
      return String.join(" ", found);
    }
    List<String> refused = new ArrayList<>();
    for (String clause : CLAUSE.split(terms)) {
      if (!clause.isBlank() && negated(clause) && !instrumentTokens(clause).isEmpty()) {
        refused.add(clause.trim());
      }
    }
    return refused.isEmpty() ? null : String.join(", ", refused);
  }

  private static List<String> instrumentTokens(String text) {
    List<String> found = new ArrayList<>();
    java.util.regex.Matcher words = WORD.matcher(stripIban(text));
    while (words.find()) {
      String normalized = normalize(words.group());
      if (EXTRA_INSTRUMENTS.contains(normalized) || !familiesOf(normalized).isEmpty()) {
        found.add(words.group());
      }
    }
    if (DIRECT_DEBIT_PHRASE.matcher(text).find()) {
      found.add("direct debit");
    }
    return found;
  }

  private static boolean negated(String clause) {
    for (String word : normalize(clause).split(" ")) {
      if (NEGATIONS.contains(word)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The text without its IBANs. An IBAN is the country code, two check digits and the BBAN, grouped
   * by four ("ES91 2100 0418 ...") or not, of the country's length (24 for ES; at most 34 for an
   * unknown country). It stops when the length is reached or at the first token that cannot be part
   * of it (a plain word of letters longer than four), so a word glued after it ("... 1332 Tarjeta")
   * survives. Anything shorter than 15 characters is not an IBAN and stays.
   */
  static String stripIban(String text) {
    java.util.regex.Matcher start = IBAN_START.matcher(text);
    StringBuilder out = new StringBuilder();
    int last = 0;
    while (start.find(last)) {
      int begin = start.start();
      IbanSpan span = ibanSpan(text, begin, start.end());
      if (span.consumed() >= IBAN_MIN) {
        out.append(text, last, begin).append(' ');
        last = span.end();
      } else {
        out.append(text, last, begin + 4);
        last = begin + 4;
      }
      if (last >= text.length()) {
        break;
      }
    }
    return last >= text.length() ? out.toString() : out.append(text.substring(last)).toString();
  }

  /** How much of the text an IBAN candidate covers: its length in characters and where it ends. */
  private record IbanSpan(int consumed, int end) {
  }

  /** The next group of an IBAN: where it ends and how many of its characters count. */
  private record IbanGroup(int end, int take) {
  }

  private static IbanSpan ibanSpan(String text, int begin, int afterStart) {
    int limit = IBAN_LENGTH.getOrDefault(text.substring(begin, begin + 2).toUpperCase(Locale.ROOT),
        IBAN_MAX);
    int consumed = 4;
    int end = afterStart;
    while (consumed < limit && end < text.length()) {
      IbanGroup group = nextIbanGroup(text, end, limit - consumed);
      if (group == null) {
        break;
      }
      consumed += group.take();
      end = group.end();
    }
    return new IbanSpan(consumed, end);
  }

  /**
   * The group of letters and digits at {@code pos} (after an optional space or hyphen), cut to the
   * {@code remaining} characters the IBAN still has room for; {@code null} when it cannot be part
   * of it: nothing there, or a plain word of letters longer than four, or one that the length would
   * cut in the middle.
   */
  private static IbanGroup nextIbanGroup(String text, int pos, int remaining) {
    int tokenStart = pos;
    if (text.charAt(tokenStart) == ' ' || text.charAt(tokenStart) == '-') {
      tokenStart++;
    }
    int tokenEnd = tokenStart;
    while (tokenEnd < text.length() && Character.isLetterOrDigit(text.charAt(tokenEnd))) {
      tokenEnd++;
    }
    String token = text.substring(tokenStart, tokenEnd);
    boolean letters = !token.isEmpty() && token.chars().allMatch(Character::isLetter);
    if (token.isEmpty() || (letters && token.length() > GROUP_MAX)) {
      return null;
    }
    int take = Math.min(token.length(), remaining);
    if (take < token.length() && letters) {
      return null;
    }
    return new IbanGroup(tokenStart + take, take);
  }

  /** The text without the clauses that negate something ("No se admite efectivo"). */
  static String dropNegated(String text) {
    StringBuilder kept = new StringBuilder();
    for (String clause : CLAUSE.split(text)) {
      if (!negated(clause) && !clause.isBlank()) {
        kept.append(clause.trim()).append(" , ");
      }
    }
    return kept.toString();
  }

  /**
   * The lowest whole-text similarity, in percent, from which a method is chosen by similarity. The
   * measure is the one the importer's SimSearch uses (pg_trgm {@code similarity()}, computed here by
   * {@link InboxHistoryProximity#similarityPercent}, the same definition); the threshold and the
   * margin are the ones decided for this field, in line with the vendor link (70) but stricter
   * because a payment method is not confirmed by a tax id.
   */
  static final int SIMILARITY_MIN_PERCENT = 80;
  /** The points the best method must lead the second one by to be chosen by similarity. */
  static final int SIMILARITY_MARGIN_POINTS = 15;
  /** The lowest similarity, in percent, of a method listed among the suggestions. */
  static final int SUGGESTION_MIN_PERCENT = 40;

  /**
   * The printed text did not settle on exactly one method by the rules: choose by whole-text
   * similarity when one method clearly leads, and always report the suggestions (rule candidates
   * first, then every method at or over {@value #SUGGESTION_MIN_PERCENT} %).
   */
  private static Resolution bySimilarity(String printed, String raw, Selection selected,
      List<Method> pool) {
    List<Method> hits = selected.methods();
    String text = similarityText(normalize(stripIban(dropNegated(printed))));
    Map<Method, Double> scores = new LinkedHashMap<>();
    for (Method method : pool) {
      String name = similarityText(normalize(method.name()));
      scores.put(method, text.isEmpty() || name.isEmpty() ? 0.0
          : InboxHistoryProximity.similarityPercent(text, name));
    }
    List<Method> ranked = scores.keySet().stream()
        .sorted(java.util.Comparator.comparingDouble((Method m) -> -scores.get(m))).toList();
    Method best = ranked.isEmpty() ? null : ranked.get(0);
    double second = ranked.size() < 2 ? 0.0 : scores.get(ranked.get(1));
    // A text that names two or more methods ("Transferencia Santander BBVA") is a list, not a typo.
    boolean pick = selected.named() < 2 && best != null
        && scores.get(best) >= SIMILARITY_MIN_PERCENT
        && scores.get(best) - second >= SIMILARITY_MARGIN_POINTS;
    List<Method> order = new ArrayList<>(hits);
    pool.stream().filter(m -> !hits.contains(m) && scores.get(m) >= SUGGESTION_MIN_PERCENT)
        .forEach(order::add);
    List<Suggestion> suggestions = order.stream()
        .sorted(java.util.Comparator.comparingDouble((Method m) -> -Math.round(scores.get(m))))
        .limit(MAX_LISTED)
        .map(m -> new Suggestion(m.id(), m.name(), (int) Math.round(scores.get(m)))).toList();
    if (pick) {
      return new Resolution(best, PM_SIMILAR, raw, List.of(), (int) Math.round(scores.get(best)),
          suggestions);
    }
    return new Resolution(null, null, raw, hits.stream().limit(MAX_LISTED).toList(), null,
        suggestions);
  }

  /** The most suggestions and candidates kept (keeps the stored document small). */
  static final int MAX_LISTED = 10;

  /**
   * The text compared by similarity: without the label and noise words the rules already know
   * (generic and state words, "forma/metodo/medio de pago", numbers, "pago a 30 dias"). The full
   * text is kept when nothing else would be left.
   */
  private static String similarityText(String normalized) {
    List<String> kept = new ArrayList<>();
    for (String word : normalized.split(" ")) {
      boolean digits = !word.isEmpty() && word.chars().allMatch(Character::isDigit);
      if (!word.isEmpty() && !digits && !GENERIC.contains(word) && !NOISE.contains(word)
          && !LABEL_WORDS.contains(word)) {
        kept.add(word);
      }
    }
    return kept.isEmpty() ? normalized : String.join(" ", kept);
  }

  /** Label words that are not method words ("Condiciones de pago: ..."). */
  private static final Set<String> LABEL_WORDS = Set.of("condiciones", "condicion", "terms", "term",
      "modo", "modalidad", "mode");

  /**
   * An active, purchase-capable method of the client and organization tree by id.
   *
   * @param clientId the client
   * @param orgId    the organization
   * @param id       the method id
   * @return the method, {@code null} when it is not usable
   */
  public static Method usable(String clientId, String orgId, String id) {
    return id == null ? null : fromId(methods(clientId, orgId), id);
  }

  private static Method fromId(List<Method> pool, String id) {
    if (id == null) {
      return null;
    }
    return pool.stream().filter(method -> method.id().equals(id)).findFirst().orElse(null);
  }

  /**
   * Matches printed text against the methods. Pure: no database.
   *
   * <p>Clauses that negate ("no se admite efectivo", "sin tarjeta") are ignored. Then: (1) a method
   * whose name equals the whole text wins alone; (2) otherwise the result is every method the text
   * names (all the words of its name appear, keeping only the most specific ones) plus, for the
   * wording the names do not cover, every method of the same family (transfer, direct debit, card,
   * cash...). A text of direct debit wording only considers direct debit methods that are not
   * transfers. More than one result means the text names several methods (or one family with
   * several methods): the caller offers them and selects none.</p>
   *
   * @param printed the printed text
   * @param pool    the selectable methods
   * @return the matches: those the text names first (most specific first), then those matched
   *         only by family wording, each group in pool order; empty when none
   */
  static List<Method> select(String printed, List<Method> pool) {
    return selection(printed, pool).methods();
  }

  /** What the rules selected and how many of those the text NAMES (the rest came by family). */
  record Selection(List<Method> methods, int named) {
  }

  static Selection selection(String printed, List<Method> pool) {
    String text = normalize(stripIban(dropNegated(printed)));
    if (text.isEmpty()) {
      return new Selection(List.of(), 0);
    }
    Set<Family> textFamilies = familiesOf(text);
    boolean debitOnly = textFamilies.equals(EnumSet.of(Family.DIRECT_DEBIT));
    List<Method> candidates = new ArrayList<>();
    Map<Method, String> names = new LinkedHashMap<>();
    for (Method method : pool) {
      String name = normalize(method.name());
      boolean debitMethod = Family.DIRECT_DEBIT.in(name) && !Family.TRANSFER.in(name);
      if (!name.isEmpty() && (!debitOnly || debitMethod)) {
        names.put(method, name);
        candidates.add(method);
      }
    }
    List<Method> exact = candidates.stream().filter(m -> names.get(m).equals(text)).toList();
    if (!exact.isEmpty()) {
      return new Selection(exact, 0);
    }
    List<String> words = List.of(text.split(" "));
    Set<String> allWords = new HashSet<>(words);
    Set<String> payWords = new HashSet<>(withoutNonPaymentCards(words));
    List<Method> named = mostSpecific(candidates.stream()
        .filter(m -> namedBy(names.get(m), allWords, payWords)).toList(), names);
    Set<String> covered = new HashSet<>();
    named.forEach(m -> covered.addAll(wordsOf(names.get(m))));
    String leftover = withoutNonPaymentCards(words).stream().filter(w -> !covered.contains(w))
        .collect(java.util.stream.Collectors.joining(" "));
    Set<Family> wanted = familiesOf(leftover);
    // Order matters: the panel shows the first few. Methods the text NAMES come first (most
    // specific name first), then those added only by a family synonym; each group keeps the pool
    // order (organization first, then name). Nothing is capped here.
    List<Method> byName = named.stream().sorted(java.util.Comparator.comparingInt(
        (Method m) -> -evidenceOf(names.get(m)).size())).toList();
    List<Method> byFamily = candidates.stream().filter(m -> !named.contains(m)
        && !disjoint(familiesOf(names.get(m)), wanted)).toList();
    List<Method> ordered = new ArrayList<>(byName);
    ordered.addAll(byFamily);
    return new Selection(ordered, named.size());
  }

  /**
   * Whether the text names the method: every word of its name that counts as evidence appears. A
   * name with no evidence word at all ("Pago", "Banco", "De") is never named this way (only an
   * exact whole-text match selects it). A method whose own name speaks of a non-payment card is
   * judged on the whole text, the others on the text without the loyalty/gift card wording.
   */
  private static boolean namedBy(String name, Set<String> allWords, Set<String> payWords) {
    Set<String> evidence = evidenceOf(name);
    if (evidence.isEmpty()) {
      return false;
    }
    boolean ownNonPayment = wordsOf(name).stream().anyMatch(NON_PAYMENT_CARD::contains);
    return (ownNonPayment ? allWords : payWords).containsAll(evidence);
  }

  /** The words of a method name that are evidence: not generic, not short, not a lone "bancaria". */
  private static Set<String> evidenceOf(String name) {
    Set<String> evidence = new HashSet<>();
    for (String word : name.split(" ")) {
      if (word.length() >= MIN_EVIDENCE && !GENERIC.contains(word)) {
        evidence.add(word);
      }
    }
    if (evidence.stream().allMatch(BANKISH::contains)) {
      return Set.of();
    }
    return evidence;
  }

  /**
   * The words without the card words used for a non-payment card: "tarjeta" or "card" within
   * {@value #CARD_WINDOW} words of fidelidad, loyalty, regalo, gift, puntos, club, socio...
   */
  private static List<String> withoutNonPaymentCards(List<String> words) {
    List<String> kept = new ArrayList<>();
    for (int i = 0; i < words.size(); i++) {
      String word = words.get(i);
      if (isCardWord(word) && nonPaymentNear(words, i)) {
        continue;
      }
      kept.add(word);
    }
    return kept;
  }

  private static boolean isCardWord(String word) {
    return word.startsWith(TARJETA) || word.equals("card");
  }

  /**
   * "tarjeta" is followed (within the window) by the non-payment word, "card" is preceded by it
   * ("loyalty card"); another card word in between ends the search, so "pago con tarjeta, tarjeta
   * club" still has one payment card.
   */
  private static boolean nonPaymentNear(List<String> words, int index) {
    boolean spanish = words.get(index).startsWith(TARJETA);
    int step = spanish ? 1 : -1;
    for (int k = 1; k <= CARD_WINDOW; k++) {
      int j = index + step * k;
      if (j < 0 || j >= words.size()) {
        return false;
      }
      String word = words.get(j);
      if (NON_PAYMENT_CARD.contains(word)) {
        return true;
      }
      if (isCardWord(word)) {
        return false;
      }
    }
    return false;
  }

  private static boolean disjoint(Set<Family> left, Set<Family> right) {
    return java.util.Collections.disjoint(left, right);
  }

  private static Set<String> wordsOf(String normalized) {
    return new HashSet<>(List.of(normalized.split(" ")));
  }

  /** Drops a method whose words are a strict subset of another's ("Transferencia" in "... bancaria"). */
  private static List<Method> mostSpecific(List<Method> found, Map<Method, String> names) {
    return found.stream().filter(m -> found.stream().noneMatch(other -> {
      Set<String> mine = wordsOf(names.get(m));
      Set<String> theirs = wordsOf(names.get(other));
      return theirs.size() > mine.size() && theirs.containsAll(mine);
    })).toList();
  }

  private static Set<Family> familiesOf(String normalized) {
    Set<Family> families = EnumSet.noneOf(Family.class);
    for (Family family : Family.values()) {
      if (family.in(normalized)) {
        families.add(family);
      }
    }
    return families;
  }

  /** Lowercase, without accents or punctuation, single spaces. */
  static String normalize(String value) {
    if (value == null) {
      return "";
    }
    String plain = DIACRITICS.matcher(Normalizer.normalize(value, Normalizer.Form.NFD))
        .replaceAll("").toLowerCase(Locale.ROOT);
    return NON_ALNUM.matcher(plain).replaceAll(" ").trim();
  }

  /**
   * Whether the last three confirmed purchase invoices share a method; pure over the rows read.
   *
   * @param lastThree the methods of the newest confirmed purchase invoices, newest first
   * @return the shared method id, {@code null} when memory does not apply
   */
  static String shared(List<String> lastThree) {
    if (lastThree.size() < MEMORY_SIZE || lastThree.stream().anyMatch(Objects::isNull)) {
      return null;
    }
    String first = lastThree.get(0);
    return lastThree.stream().allMatch(first::equals) ? first : null;
  }

  private static List<Method> methods(String clientId, String orgId) {
    if (clientId == null || orgId == null) {
      return List.of();
    }
    return OBDal.getInstance().getSession().doReturningWork(connection -> {
      List<Method> found = new ArrayList<>();
      try (PreparedStatement statement = connection.prepareStatement(
          SQL_METHODS + ORDER_METHODS)) {
        statement.setString(1, clientId);
        statement.setString(2, orgId);
        statement.setString(3, orgId);
        try (ResultSet result = statement.executeQuery()) {
          while (result.next()) {
            found.add(new Method(result.getString(1), result.getString(2)));
          }
        }
      }
      return found;
    });
  }

  private static String memory(String clientId, String vendorId) {
    List<String> rows = OBDal.getInstance().getSession().doReturningWork(connection -> {
      List<String> ids = new ArrayList<>();
      try (PreparedStatement statement = connection.prepareStatement(SQL_HISTORY)) {
        statement.setString(1, vendorId);
        statement.setString(2, clientId);
        try (ResultSet result = statement.executeQuery()) {
          while (result.next()) {
            ids.add(result.getString(1));
          }
        }
      }
      return ids;
    });
    return shared(rows);
  }

  private static String vendorCard(String clientId, String vendorId) {
    return OBDal.getInstance().getSession().doReturningWork(connection -> {
      try (PreparedStatement statement = connection.prepareStatement(SQL_VENDOR_CARD)) {
        statement.setString(1, vendorId);
        statement.setString(2, clientId);
        try (ResultSet result = statement.executeQuery()) {
          return result.next() ? result.getString(1) : null;
        }
      }
    });
  }
}
