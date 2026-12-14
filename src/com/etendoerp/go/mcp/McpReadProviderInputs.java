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
 * All portions are Copyright © 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */

package com.etendoerp.go.mcp;

import java.util.AbstractMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * The query params an MCP read hands to the customization that serves it, recording which of
 * them the customization read (ETP-6248).
 *
 * <p>A customization that serves a list ({@link McpHookExecutor#runReadProvider}) takes some of
 * the caller's {@code filters} as its own inputs — {@code contacts/bp-stats} reads
 * {@code businessPartnerId}, {@code not-posted-documents} reads {@code dateFrom} — and ignores
 * the rest. Which is which is known only to the customization, so instead of asking each one to
 * declare it, the map remembers every key the customization looked up. A filter it read is its
 * input; a filter it never read is applied to its rows by {@link McpProvidedListQuery}, or
 * refused. The same goes for paging and ordering: a customization that read {@code _startRow}
 * paged itself.
 *
 * <p>A customization that reads the map as a whole ({@code entrySet}, {@code keySet},
 * {@code values}, {@code forEach}, or a copy) is assumed to have read every key, which keeps its
 * behaviour exactly what it was before this map existed. {@code toString} is not a read, so a log
 * line does not count as one.
 */
final class McpReadProviderInputs extends AbstractMap<String, String> {

  private final Map<String, String> handed;
  private final Set<String> read = new HashSet<>();
  private boolean readWhole;

  /**
   * @param params the provider's inputs, built by {@link McpHookExecutor#buildReadProviderParams};
   *               copied, so the caller's map is never written through
   */
  McpReadProviderInputs(Map<String, String> params) {
    this.handed = new HashMap<>(params);
  }

  /**
   * @param key a param name
   * @return whether the customization read {@code key} — looked it up, or read the whole map
   */
  boolean wasRead(String key) {
    return readWhole || read.contains(key);
  }

  /** @return whether the customization read the map as a whole (see the class comment) */
  boolean wasReadWhole() {
    return readWhole;
  }

  /** @return the keys the customization looked up one by one, whether present or not */
  Set<String> keysLookedUp() {
    return read;
  }

  /**
   * @param key a param name
   * @return whether {@code key} was handed to the customization at all
   */
  boolean carries(String key) {
    return handed.containsKey(key);
  }

  /**
   * @param key a param name
   * @return its value, without counting as a read by the customization
   */
  String peek(String key) {
    return handed.get(key);
  }

  @Override
  public String get(Object key) {
    noteRead(key);
    return handed.get(key);
  }

  @Override
  public String getOrDefault(Object key, String defaultValue) {
    noteRead(key);
    return handed.getOrDefault(key, defaultValue);
  }

  @Override
  public boolean containsKey(Object key) {
    noteRead(key);
    return handed.containsKey(key);
  }

  @Override
  public String remove(Object key) {
    noteRead(key);
    return handed.remove(key);
  }

  @Override
  public String put(String key, String value) {
    return handed.put(key, value);
  }

  @Override
  public int size() {
    return handed.size();
  }

  @Override
  public Set<Entry<String, String>> entrySet() {
    readWhole = true;
    return handed.entrySet();
  }

  @Override
  public Set<String> keySet() {
    readWhole = true;
    return handed.keySet();
  }

  @Override
  public java.util.Collection<String> values() {
    readWhole = true;
    return handed.values();
  }

  @Override
  public void forEach(BiConsumer<? super String, ? super String> action) {
    readWhole = true;
    handed.forEach(action);
  }

  @Override
  public boolean equals(Object other) {
    return handed.equals(other);
  }

  @Override
  public int hashCode() {
    return handed.hashCode();
  }

  @Override
  public String toString() {
    return handed.toString();
  }

  private void noteRead(Object key) {
    if (key instanceof String) {
      read.add((String) key);
    }
  }
}
