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

import java.util.List;
import java.util.Optional;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.HistoryProduct;

/**
 * The supplier product memory part of {@link OcrLookups} (ETP-6364): what the vendor already booked
 * for the printed text of a line, identical or near. Split out only to keep {@link OcrLookups} within
 * the size limit; every lookup implementation still implements {@link OcrLookups} and both defaults
 * answer "memory disabled".
 */
public interface OcrSupplierMemory {

  /**
   * Reads the product memory for OCR lines when their entity opts in.
   *
   * @param vendorId the linked vendor, nullable
   * @param descriptions the source description of each OCR line
   * @return an ordered list of matches for each line, or an empty optional when memory is disabled
   */
  default Optional<List<List<HistoryProduct>>> productHistory(String vendorId,
      List<String> descriptions) {
    return Optional.empty();
  }

  /**
   * Reads the product memory by PROXIMITY (ETP-6364): the products the vendor booked for texts that
   * differ from the line's only by period noise ("(13 días)" and "(30 días)", see
   * {@link InboxHistoryProximity}). Asked only for the lines whose identical-text history
   * ({@link #productHistory}) found nothing.
   *
   * @param vendorId the linked vendor, nullable
   * @param descriptions the source description of each OCR line
   * @return an ordered list of products for each line (empty when none is near), or an empty optional
   *         when memory is disabled
   */
  default Optional<List<List<HistoryProduct>>> productHistoryNear(String vendorId,
      List<String> descriptions) {
    return Optional.empty();
  }
}
