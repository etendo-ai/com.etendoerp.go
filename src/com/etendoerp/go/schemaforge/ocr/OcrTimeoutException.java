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

/**
 * The extraction service did not answer within the time budget (ETP-6615): the call hung, it was not
 * refused. Always retryable. It is its own type because the right answer to a hang is different from
 * the one to an error: a hung call says nothing about the next one (about one in ten hangs and the
 * retry completes in about the time of a normal call), so the invoice inbox worker retries it at
 * once, while a 429 or a 5xx waits a backoff.
 */
public class OcrTimeoutException extends OcrUnavailableException {

  private static final long serialVersionUID = 1L;

  /**
   * Builds the exception.
   *
   * @param message a fixed description of what failed
   * @param cause   the underlying timeout, may be {@code null}
   */
  public OcrTimeoutException(String message, Throwable cause) {
    super(message, cause, true);
  }
}
