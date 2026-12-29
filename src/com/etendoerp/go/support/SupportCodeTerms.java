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
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */
package com.etendoerp.go.support;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The terms of a code search (flag {@code support-code-search}): what the model sends ({@code terms}, or the words
 * of the old free {@code query}) as a short list of distinctive technical terms. Spanish product words are folded
 * into the English technical ones the code uses ("factura" is INVOICE, "número" is "documentno" and SEQUENCE,
 * "extracto" is "statement"), filler is dropped, and each term gets a weight so that an identifier-like term
 * ({@code C_Invoice}, {@code documentno}) counts more than a generic one (DELETE, "number") when the candidates
 * are ranked ({@link SupportCodeRanker}) and when only the most distinctive terms are searched.
 */
final class SupportCodeTerms {

  /** At most this many terms are kept (the first ones, in the order the model gave them). */
  static final int MAX_TERMS = 6;

  /** One term to look for: the word searched ({@link #primary}) and every spelling that counts as present. */
  static final class Term {
    final String primary;
    final Set<String> aliases;
    final double weight;

    Term(String primary, Set<String> aliases, double weight) {
      this.primary = primary;
      this.aliases = aliases;
      this.weight = weight;
    }
  }

  private static final String DELETE = "delete";
  private static final String PAYMENT = "payment";
  private static final String PRODUCT = "product";
  private static final String BPARTNER = "bpartner";
  private static final String INVOICE = "invoice";
  private static final String CUSTOMER = "customer";
  private static final String SEQUENCE = "sequence";
  private static final String COMPLETE = "complete";
  private static final String CURRENCY = "currency";

  private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_]{2,40}");

  /** Filler of a question or a sentence, in Spanish and English: never a term. */
  private static final Set<String> STOP = new java.util.HashSet<>(java.util.Arrays.asList(
      "the", "and", "for", "with", "from", "that", "this", "when", "what", "how", "why", "does", "did", "are", "was",
      "can", "not", "any", "all", "its", "into", "into", "than", "then", "also", "into", "has", "have", "had", "will",
      "el", "la", "los", "las", "un", "una", "unos", "unas", "de", "del", "al", "en", "que", "se", "si", "es", "son",
      "por", "para", "como", "con", "sin", "sobre", "entre", "cuando", "donde", "porque", "cual", "cuales", "mi", "su",
      "sus", "lo", "le", "les", "ya", "hay", "ser", "esta", "este", "esto", "pasa", "puedo", "puede", "tiene", "tengo",
      "una", "uno", "mas", "muy", "ese", "esa", "nuestro", "nuestra", "ahora", "luego", "despues", "antes",
      "allowed", "allow", "allows", "accept", "accepts", "accepted", "possible", "should", "would", "could", "about", "which",
      "cual", "puede", "pueden", "acepta", "permite", "permitido", "permitida", "hace", "hacer", "tiene", "tienen"));

  /** Terms that say little on their own: kept, with half the weight. */
  private static final Set<String> GENERIC = new java.util.HashSet<>(java.util.Arrays.asList(
      DELETE, "deleted", "draft", "error", "number", "value", "values", "check", "set", "get", "user", "data", "name",
      "type", "list", "new", "old", "item", "items", "record", "records", "field", "fields", "case", "reuse", "reused",
      "behaviour", "behavior", "limit", "max", "maximum", "code", "update", "create", "save", "open", "close", "show",
      INVOICE, PAYMENT, "order", PRODUCT, CUSTOMER, BPARTNER, "vendor", "sales", "purchase"));

  /**
   * Spanish (no accents) to the English technical terms of the code, first one searched, the rest also accepted as
   * a spelling of the same term.
   */
  private static final Map<String, List<String>> ES_EN = Map.ofEntries(
      Map.entry("factura", List.of(INVOICE)), Map.entry("facturas", List.of(INVOICE)),
      Map.entry("facturacion", List.of(INVOICE)),
      Map.entry("numero", List.of("documentno", SEQUENCE)), Map.entry("numeracion", List.of(SEQUENCE, "documentno")),
      Map.entry("secuencia", List.of(SEQUENCE)), Map.entry("correlativo", List.of(SEQUENCE)),
      Map.entry("extracto", List.of("statement")), Map.entry("extractos", List.of("statement")),
      Map.entry("banco", List.of("bank")), Map.entry("bancario", List.of("bank")), Map.entry("bancaria", List.of("bank")),
      Map.entry("pago", List.of(PAYMENT)), Map.entry("pagos", List.of(PAYMENT)),
      Map.entry("cobro", List.of("receipt", PAYMENT)), Map.entry("cobros", List.of("receipt", PAYMENT)),
      Map.entry("iva", List.of("tax")), Map.entry("impuesto", List.of("tax")), Map.entry("impuestos", List.of("tax")),
      Map.entry("vencimiento", List.of("duedate", "paymentterm")), Map.entry("vence", List.of("duedate")),
      Map.entry("borrador", List.of("draft")), Map.entry("completar", List.of(COMPLETE, "process")),
      Map.entry("completada", List.of(COMPLETE, "processed")), Map.entry("completado", List.of(COMPLETE, "processed")),
      Map.entry("anular", List.of("void", "reverse")), Map.entry("anulada", List.of("void", "reverse")),
      Map.entry("borrar", List.of(DELETE)), Map.entry("eliminar", List.of(DELETE)),
      Map.entry("producto", List.of(PRODUCT)), Map.entry("productos", List.of(PRODUCT)),
      Map.entry("cliente", List.of(BPARTNER, CUSTOMER)), Map.entry("clientes", List.of(BPARTNER, CUSTOMER)),
      Map.entry("proveedor", List.of(BPARTNER, "vendor")), Map.entry("moneda", List.of(CURRENCY)),
      Map.entry("monedas", List.of(CURRENCY)), Map.entry("divisa", List.of(CURRENCY)),
      Map.entry("redondeo", List.of("rounding", "precision")), Map.entry("redondea", List.of("rounding", "precision")),
      Map.entry("periodo", List.of("period")), Map.entry("cerrado", List.of("closed", "period")),
      Map.entry("pendiente", List.of("outstanding")), Map.entry("condiciones", List.of("paymentterm", "term")),
      Map.entry("cuenta", List.of("account")), Map.entry("financiera", List.of("financial")),
      Map.entry("longitud", List.of("length")), Map.entry("nombre", List.of("name")),
      Map.entry("editar", List.of("edit", "readonly")), Map.entry("modificar", List.of("edit", "readonly")),
      Map.entry("importe", List.of("amount")), Map.entry("total", List.of("total", "grandtotal")),
      Map.entry("linea", List.of("line")), Map.entry("lineas", List.of("line")),
      Map.entry("duplicado", List.of("duplicate")), Map.entry("duplicada", List.of("duplicate")),
      Map.entry("saldo", List.of("balance")), Map.entry("albaran", List.of("shipment", "inout")),
      Map.entry("pedido", List.of("order")), Map.entry("descuento", List.of("discount")),
      Map.entry("importar", List.of("import")), Map.entry("importacion", List.of("import")),
      Map.entry("asiento", List.of("posting", "accounting")), Map.entry("contabilizar", List.of("posting")),
      Map.entry("almacen", List.of("warehouse")), Map.entry("existencias", List.of("stock", "storage")));

  private SupportCodeTerms() {
  }

  static String fold(String text) {
    return Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD).replaceAll("\\p{Mn}", "");
  }

  /**
   * The terms of a search: the words of each given term and then of the free query, no accents, no filler, Spanish
   * product words folded to the English technical ones, without duplicates, at most {@link #MAX_TERMS}.
   *
   * @param terms the structured terms the model gave, may be null
   * @param query the old free-text query, may be null
   * @return the terms, in the order given; empty when there is no usable word
   */
  static List<Term> parse(List<String> terms, String query) {
    List<String> words = new ArrayList<>();
    if (terms != null) {
      for (String t : terms) {
        addWords(words, t);
      }
    }
    addWords(words, query);
    List<Term> out = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (String w : words) {
      Term term = toTerm(w, seen);
      if (term != null) {
        out.add(term);
        if (out.size() >= MAX_TERMS) {
          break;
        }
      }
    }
    return out;
  }

  /** The term of a word, or null when it is filler or its primary was already taken (recorded in {@code seen}). */
  private static Term toTerm(String word, Set<String> seen) {
    String folded = fold(word);
    if (folded.length() < 3 && !"vat".equals(folded) || STOP.contains(folded)) {
      return null;
    }
    List<String> english = ES_EN.getOrDefault(folded, List.of(folded));
    String primary = english.get(0);
    if (!seen.add(primary)) {
      return null;
    }
    Set<String> aliases = new LinkedHashSet<>(english);
    aliases.add(folded);
    return new Term(primary, Collections.unmodifiableSet(aliases), weight(primary));
  }

  private static void addWords(List<String> into, String text) {
    if (text == null) {
      return;
    }
    Matcher m = WORD.matcher(text.length() > SupportCodeSearch.MAX_QUERY ? text.substring(0, SupportCodeSearch.MAX_QUERY) : text);
    while (m.find()) {
      into.add(m.group());
    }
  }

  /** Identifier-like terms (underscore, digit, long) weigh most; generic ones half. */
  static double weight(String term) {
    if (GENERIC.contains(term)) {
      return 0.5;
    }
    if (term.indexOf('_') >= 0 || term.length() >= 9 || hasDigit(term)) {
      return 1.5;
    }
    return 1.0;
  }

  private static boolean hasDigit(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c >= '0' && c <= '9') {
        return true;
      }
    }
    return false;
  }

  /** The {@code n} heaviest terms (ties keep the given order), as primaries, in the given order. */
  static List<String> heaviest(List<Term> terms, int n) {
    List<Term> sorted = new ArrayList<>(terms);
    sorted.sort((a, b) -> Double.compare(b.weight, a.weight));
    Set<String> keep = new LinkedHashSet<>();
    for (int i = 0; i < sorted.size() && keep.size() < n; i++) {
      keep.add(sorted.get(i).primary);
    }
    List<String> out = new ArrayList<>();
    for (Term t : terms) {
      if (keep.contains(t.primary)) {
        out.add(t.primary);
      }
    }
    return out;
  }
}
