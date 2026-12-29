/*
 *************************************************************************
 * The contents of this file are subject to the Etendo License
 * (the "License"), you may not use this file except in compliance
 * with the License.
 * You may obtain a copy of the License at
 * https://github.com/etendosoftware/etendo_core/blob/main/legal/Etendo_license.txt
 * Software distributed under the License is distributed on an
 * "AS IS" basis, WITHOUT WARRANTY OF ANY KIND, either express or
 * implied. See the License for the specific language governing rights
 * and limitations under the License.
 * All portions are Copyright (C) 2021-2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 *************************************************************************
 */
package com.etendoerp.go.schemaforge;

import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

/** Test support: the events the fiscal handlers log ({@link AbstractFiscalHandler#log}). */
final class FiscalLogCapture extends AbstractAppender implements AutoCloseable {

  private final Logger logger = (Logger) LogManager.getLogger(AbstractFiscalHandler.class);
  private final List<LogEvent> events = new ArrayList<>();

  FiscalLogCapture() {
    super("capture-fiscal", null, null, true, Property.EMPTY_ARRAY);
    start();
    logger.addAppender(this);
  }

  @Override
  public void append(LogEvent event) {
    events.add(event.toImmutable());
  }

  /** The only event whose message contains {@code text}. */
  LogEvent only(String text) {
    List<LogEvent> found = events.stream()
        .filter(e -> e.getMessage().getFormattedMessage().contains(text)).toList();
    if (found.size() != 1) {
      throw new AssertionError(found.size() + " log events contain: " + text);
    }
    return found.get(0);
  }

  @Override
  public void close() {
    logger.removeAppender(this);
    stop();
  }
}
