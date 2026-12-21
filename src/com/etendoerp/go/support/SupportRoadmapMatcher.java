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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * How the roadmap tool decides that a roadmap item or an issue is about the topic the user asked about
 * (Epic ETP-3504, 12-14). The model gives the topic in its own words ("cuentas financieras en todas las
 * monedas"), never the user's literal sentence, and the item titles are written by the team ("Multimoneda
 * en cuentas bancarias"), so a literal word search misses the match. Here both sides are normalised
 * (no accents, lower case, light plural stemming, no stop words), the basic Spanish / English synonyms
 * are folded into one concept ({@link #SYNONYM_GROUPS}), and every item is scored: a concept or word
 * found in the title weighs more than one found in the description. An item is a match when it covers at
 * least half of what the topic asks about.
 */
final class SupportRoadmapMatcher {

  /**
   * Synonym groups, ES / EN. A topic or an item that contains ANY alias of a group (a phrase counts as one
   * alias; plurals are folded by {@link #stem}) is said to be about that concept. The first aliases that are
   * a single word are also the ones sent to the GitHub issue search.
   */
  static final List<List<String>> SYNONYM_GROUPS = List.of(
      List.of("moneda", "currency", "divisa", "multimoneda", "multicurrency", "multi moneda", "multi currency",
          "tipo de cambio", "tasa de cambio", "exchange rate", "ars", "eur", "usd", "gbp", "mxn", "dolar", "euro",
          "peso", "peso argentino", "libra esterlina"),
      List.of("cuenta financiera", "cuenta bancaria", "cuenta de banco", "cuenta banco", "financial account",
          "bank account", "cuenta corriente"),
      List.of("conciliacion", "reconciliation", "extracto bancario", "bank statement", "conciliar"),
      List.of("factura", "invoice", "facturacion", "invoicing", "billing"),
      List.of("pago", "payment", "cobro", "collection"),
      List.of("pedido", "orden de venta", "sales order", "orden de compra", "purchase order", "albaran",
          "delivery note", "goods shipment"),
      List.of("informe", "reporte", "report"),
      List.of("producto", "product", "articulo"),
      List.of("cliente", "customer"),
      List.of("proveedor", "vendor", "supplier"),
      List.of("tercero", "business partner", "contacto", "contact"),
      List.of("impuesto", "tax", "iva", "vat"),
      List.of("inventario", "inventory", "stock", "almacen", "warehouse"),
      List.of("movil", "mobile", "celular", "smartphone"),
      List.of("idioma", "language", "traduccion", "translation", "locale"),
      List.of("exportar", "export", "descargar", "download"),
      List.of("importar", "import", "carga masiva", "bulk load"));

  /**
   * Concepts every Etendo suggestion mentions (invoices, customers, ...): they say where, not what. An item that
   * shares only these with the topic is not about it ("pagar facturas con Bizum en el portal del cliente" is not
   * "Portal del cliente: consulta de documentos"), so the topic's specific words must be covered too.
   */
  private static final Set<String> GENERIC_CONCEPT_ALIASES = Set.of("factura", "pago", "pedido", "informe", "producto",
      "cliente", "proveedor", "tercero", "impuesto", "inventario");

  /** Words that carry no topic: connectors, question and intent words (plans, "is it coming"), generic nouns. */
  private static final Set<String> NOISE = new HashSet<>();

  static {
    String extra = "el la los las un una unos unas de del al en que se si es son ser esta esta estan estar lo le les "
        + "su sus mi tu y o e ni con sin por para como desde hasta sobre entre ya hay han ha he the an of in on "
        + "for to is are be can could will would does do it this that and or with from by at as how what when "
        + "which not you your our we there any all todas todos toda todo cada "
        + "desarrollando desarrollar desarrollo desarrollan planear planeado planeada previsto prevista prevee "
        + "saber podra podran puedan pueda puede poder posible gustaria quisiera implementar implementado "
        + "funcionalidad funcion feature roadmap hoja ruta crear creacion permitir permita agregar anadir "
        + "etendo app aplicacion sistema equipo cuando futuro proximo proxima proximamente pronto "
        // Intent verbs of the question ("can I generate X and send it to the bank"): they say what the user wants to
        // do, never which feature, so an item that names only X still covers the topic (ETP-6751).
        + "generar generacion emitir emision mandar enviar envio hacer realizar gestionar usar utilizar tener";
    for (String w : extra.split("\\s+")) {
      NOISE.add(stem(fold(w)));
    }
    for (String w : SupportGithubInsights.STOPWORDS) {
      NOISE.add(stem(fold(w)));
    }
  }

  private SupportRoadmapMatcher() {
  }

  // --- normalisation ---

  /** Without accents, lower case, only letters and digits separated by single spaces. */
  static String normalize(String text) {
    if (text == null) {
      return "";
    }
    String folded = fold(text);
    return folded.replaceAll("[^a-z0-9]+", " ").trim();
  }

  private static String fold(String text) {
    return Normalizer.normalize(text.toLowerCase(Locale.ROOT), Normalizer.Form.NFD).replaceAll("\\p{Mn}", "");
  }

  /**
   * Light plural folding, the same on both sides: currencies to currency, cuentas to cuenta, remesas to remesa,
   * conciliaciones to conciliacion, errores to error.
   */
  static String stem(String word) {
    if (word.length() > 5 && word.endsWith("ies")) {
      return word.substring(0, word.length() - 3) + "y";
    }
    if (word.length() > 6 && (word.endsWith("iones") || word.endsWith("ores"))) {
      return word.substring(0, word.length() - 2);
    }
    if (word.length() > 3 && word.endsWith("s") && !word.endsWith("ss")) {
      return word.substring(0, word.length() - 1);
    }
    return word;
  }

  /** The normalised, stemmed words of a text, in order (stop words included). */
  static List<String> tokens(String text) {
    String n = normalize(text);
    List<String> out = new ArrayList<>();
    if (n.isEmpty()) {
      return out;
    }
    for (String w : n.split(" ")) {
      out.add(stem(w));
    }
    return out;
  }

  // --- concepts ---

  private static final List<List<List<String>>> ALIAS_TOKENS = new ArrayList<>();

  static {
    for (List<String> group : SYNONYM_GROUPS) {
      List<List<String>> aliases = new ArrayList<>();
      for (String alias : group) {
        aliases.add(tokens(alias));
      }
      ALIAS_TOKENS.add(aliases);
    }
  }

  /** The concepts (indexes of {@link #SYNONYM_GROUPS}) found in the tokens, each with the token positions its aliases used. */
  private static Map<Integer, Set<Integer>> concepts(List<String> tokens) {
    Map<Integer, Set<Integer>> found = new LinkedHashMap<>();
    for (int g = 0; g < ALIAS_TOKENS.size(); g++) {
      for (List<String> alias : ALIAS_TOKENS.get(g)) {
        for (int at = 0; at + alias.size() <= tokens.size(); at++) {
          if (tokens.subList(at, at + alias.size()).equals(alias)) {
            Set<Integer> used = found.computeIfAbsent(g, k -> new LinkedHashSet<>());
            for (int i = 0; i < alias.size(); i++) {
              used.add(at + i);
            }
          }
        }
      }
    }
    return found;
  }

  // --- the topic ---

  /** What a topic asks about: concepts (synonym groups) and the words no concept covers. */
  static final class Topic {
    final Set<Integer> concepts = new LinkedHashSet<>();
    final Set<String> words = new LinkedHashSet<>();
    /** The words as written (no accents), for the issue search; the model never writes the query itself. */
    final List<String> searchTerms = new ArrayList<>();

    int units() {
      return concepts.size() + words.size();
    }

    /** The concepts that are about something specific (not the generic ones of {@link #GENERIC_CONCEPT_ALIASES}). */
    Set<Integer> specificConcepts() {
      Set<Integer> out = new LinkedHashSet<>();
      for (int c : concepts) {
        if (!GENERIC_CONCEPT_ALIASES.contains(SYNONYM_GROUPS.get(c).get(0))) {
          out.add(c);
        }
      }
      return out;
    }
  }

  /**
   * At most this many terms go to the GitHub issue search. The terms are joined with OR and GitHub refuses (422)
   * a search with more than 5 operators, so 6 terms is the most a query can carry.
   */
  static final int MAX_SEARCH_TERMS = 6;

  static Topic parse(String text) {
    Topic topic = new Topic();
    List<String> toks = tokens(text);
    Map<Integer, Set<Integer>> found = concepts(toks);
    Set<Integer> covered = new HashSet<>();
    for (Map.Entry<Integer, Set<Integer>> e : found.entrySet()) {
      topic.concepts.add(e.getKey());
      covered.addAll(e.getValue());
    }
    for (int i = 0; i < toks.size(); i++) {
      String w = toks.get(i);
      if (!covered.contains(i) && w.length() >= 3 && !NOISE.contains(w)) {
        topic.words.add(w);
      }
    }
    for (int g : topic.concepts) {
      addSearchTerms(topic, SYNONYM_GROUPS.get(g));
    }
    for (String w : normalize(text).split(" ")) {
      if (w.length() >= 4 && topic.words.contains(stem(w))) {
        addTerm(topic, w);
      }
    }
    return topic;
  }

  /** Up to two single-word aliases of the concept; a concept made only of phrases contributes the words of its first alias. */
  private static void addSearchTerms(Topic topic, List<String> group) {
    int added = 0;
    for (String alias : group) {
      if (!alias.contains(" ") && added < 2) {
        addTerm(topic, alias);
        added++;
      }
    }
    if (added == 0) {
      for (String w : group.get(0).split(" ")) {
        addTerm(topic, w);
      }
    }
  }

  private static void addTerm(Topic topic, String term) {
    if (topic.searchTerms.size() < MAX_SEARCH_TERMS && term.matches("[a-z0-9]+") && !topic.searchTerms.contains(term)) {
      topic.searchTerms.add(term);
    }
  }

  // --- scoring ---

  static final double CONCEPT_IN_TITLE = 3.0;
  static final double CONCEPT_IN_BODY = 1.5;
  static final double WORD_IN_TITLE = 2.0;
  static final double WORD_IN_BODY = 1.0;

  /** How well one candidate (title + description) covers a topic. */
  static final class Score {
    final double value;
    final int matched;
    final int units;
    /** The specific part of the topic (its words and its non-generic concepts) and how much of it is covered. */
    final int specificMatched;
    final int specificUnits;

    Score(double value, int matched, int units, int specificMatched, int specificUnits) {
      this.value = value;
      this.matched = matched;
      this.units = units;
      this.specificMatched = specificMatched;
      this.specificUnits = specificUnits;
    }

    /**
     * At least half of what the topic asks about is covered, and so is at least half of its specific part: sharing
     * only "clientes" and "facturas" with the topic is not covering it.
     */
    boolean isMatch() {
      return units > 0 && matched > 0 && matched * 2 >= units
          && (specificUnits == 0 || specificMatched * 2 >= specificUnits);
    }
  }

  static Score score(Topic topic, String title, String body) {
    List<String> titleTokens = tokens(title);
    List<String> bodyTokens = tokens(body);
    Set<Integer> titleConcepts = concepts(titleTokens).keySet();
    Set<Integer> bodyConcepts = concepts(bodyTokens).keySet();
    Set<String> titleWords = new HashSet<>(titleTokens);
    Set<String> bodyWords = new HashSet<>(bodyTokens);
    Set<Integer> specific = topic.specificConcepts();
    double value = 0;
    int matched = 0;
    int specificMatched = 0;
    for (int c : topic.concepts) {
      if (titleConcepts.contains(c)) {
        value += CONCEPT_IN_TITLE;
        matched++;
        specificMatched += specific.contains(c) ? 1 : 0;
      } else if (bodyConcepts.contains(c)) {
        value += CONCEPT_IN_BODY;
        matched++;
        specificMatched += specific.contains(c) ? 1 : 0;
      }
    }
    for (String w : topic.words) {
      if (titleWords.contains(w)) {
        value += WORD_IN_TITLE;
        matched++;
        specificMatched++;
      } else if (bodyWords.contains(w)) {
        value += WORD_IN_BODY;
        matched++;
        specificMatched++;
      }
    }
    return new Score(value, matched, topic.units(), specificMatched, specific.size() + topic.words.size());
  }
}
