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

package com.etendoerp.go.schemaforge;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Collects the {@code ETGO_SF_FIELD} rows of one entity whose {@code AD_COLUMN} row does not exist
 * while {@link NeoFieldFilter} is built, and reports them at ERROR (ETP-6814).
 *
 * <p>Each (field, column) pair is reported once per {@link #LOG_INTERVAL_MILLIS} per JVM, so the
 * "error NUEVO" Datadog monitor picks it up without a per-request flood.
 */
final class NeoOrphanFieldReporter {

  private static final Logger log = LogManager.getLogger(NeoOrphanFieldReporter.class);

  /** Minimum time between two ERROR reports of the same orphan (field, column) pair. */
  static final long LOG_INTERVAL_MILLIS = 60L * 60L * 1000L;

  private static final Map<String, Long> LAST_LOGGED = new ConcurrentHashMap<>();
  private static LongSupplier clock = System::currentTimeMillis;

  private final String sfEntityName;
  private final String dalEntityName;
  private final List<OrphanField> orphans = new ArrayList<>();

  NeoOrphanFieldReporter(String sfEntityName, String dalEntityName) {
    this.sfEntityName = sfEntityName;
    this.dalEntityName = dalEntityName;
  }

  /** Test hook: replaces the clock and forgets what was already reported. */
  static void resetLogState(LongSupplier newClock) {
    clock = newClock;
    LAST_LOGGED.clear();
  }

  String dalEntityName() {
    return dalEntityName;
  }

  void add(String fieldId, String columnId) {
    orphans.add(new OrphanField(fieldId, columnId));
  }

  /**
   * Reports the collected orphans. The message is {@code key=value} so the log pipeline can parse
   * it. Never throws: a logging failure must not disable the filter.
   *
   * @param totalFields number of field rows of the entity, orphans included
   */
  void report(int totalFields) {
    int activeFields = totalFields - orphans.size();
    for (OrphanField orphan : orphans) {
      try {
        long now = clock.getAsLong();
        String key = orphan.fieldId + "|" + orphan.columnId;
        Long last = LAST_LOGGED.get(key);
        if (last != null && now - last < LOG_INTERVAL_MILLIS) {
          continue;
        }
        LAST_LOGGED.put(key, now);
        log.error("Skipping ETGO_SF_FIELD: its AD_COLUMN row does not exist "
            + "[etgoSfFieldId={} adColumnId={} sfEntity={} dalEntity={} activeFields={}]",
            orphan.fieldId, orphan.columnId, sfEntityName, dalEntityName, activeFields);
      } catch (RuntimeException e) {
        // never let reporting break the filter
      }
    }
  }

  /** An {@code ETGO_SF_FIELD} whose {@code AD_COLUMN} row does not exist. */
  private static final class OrphanField {
    private final String fieldId;
    private final String columnId;

    private OrphanField(String fieldId, String columnId) {
      this.fieldId = fieldId;
      this.columnId = columnId;
    }
  }
}
