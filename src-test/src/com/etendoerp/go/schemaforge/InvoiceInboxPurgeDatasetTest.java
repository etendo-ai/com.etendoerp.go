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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.math.BigInteger;
import java.nio.file.Files;
import java.security.MessageDigest;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import com.etendoerp.go.schemaforge.data.IncomingDocument;

/**
 * Guards the reference data that ships the Log Clean Up row purging discarded invoice-inbox
 * documents (ETP-6361) against silent drift: the reference-data file, the dataset that applies it
 * and the module flag that enables datasets. Plain XML parsing, no database.
 *
 * @covers com.etendoerp.go.schemaforge.InvoiceInboxCleanEntity
 */
class InvoiceInboxPurgeDatasetTest {

  private static final String CONFIG_ID = "BF500BA6669D4054A6CA0474E86D0F23";
  private static final String DATASET_ID = "1018FCB3BE8B4CB5AC8BF5785739EF32";
  private static final String DATASET_TABLE_ID = "65F7DD94526946E2AF96CF335861DD3F";
  private static final String MODULE_ID = "94E1B433CF55451EABB764750AC5902A";
  private static final String CONFIG_TABLE_ID = "D370F1BCD26D42D8A33AFF5D3941BEF7";
  private static final String TABLE_IDENTIFIER = "ETGO_Incoming_Document";

  private static final String REF_DATA =
      "referencedata/standard/Invoice_Inbox_Discarded_Documents_Purge.xml";

  private static File refDataFile;
  private static Document refData;
  private static Element dataset;
  private static Element datasetTable;
  private static Element module;

  @BeforeAll
  static void load() throws Exception {
    File moduleDir = findModuleDir();
    File sourceData = new File(moduleDir, "src-db/database/sourcedata");
    refDataFile = new File(moduleDir,
        REF_DATA);
    refData = parse(refDataFile);
    dataset = rowById(parse(new File(sourceData, "AD_DATASET.xml")), "AD_DATASET",
        "AD_DATASET_ID", DATASET_ID);
    datasetTable = rowById(parse(new File(sourceData, "AD_DATASET_TABLE.xml")),
        "AD_DATASET_TABLE", "AD_DATASET_TABLE_ID", DATASET_TABLE_ID);
    module = rowById(parse(new File(sourceData, "AD_MODULE.xml")), "AD_MODULE", "AD_MODULE_ID",
        MODULE_ID);
  }

  private static File findModuleDir() {
    String[] starts = { System.getProperty("user.dir"),
        locationOfThisClass() };
    for (String start : starts) {
      File dir = start == null ? null : new File(start).getAbsoluteFile();
      while (dir != null) {
        for (File candidate : new File[] { dir, new File(dir, "modules/com.etendoerp.go") }) {
          if (new File(candidate, "src-db/database/sourcedata/AD_DATASET.xml").isFile()
              && new File(candidate, REF_DATA).isFile()) {
            return candidate;
          }
        }
        dir = dir.getParentFile();
      }
    }
    throw new IllegalStateException("Cannot locate the com.etendoerp.go module directory "
        + "(src-db/database/sourcedata/AD_DATASET.xml and " + REF_DATA + ") from user.dir="
        + System.getProperty("user.dir"));
  }

  private static String locationOfThisClass() {
    try {
      return new File(InvoiceInboxPurgeDatasetTest.class.getProtectionDomain().getCodeSource()
          .getLocation().toURI()).getPath();
    } catch (Exception e) {
      return null;
    }
  }

  private static Document parse(File file) throws Exception {
    assertTrue(file.isFile(), "Missing file: " + file);
    return DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file);
  }

  /** The row whose id column equals the id; fails when there is none. */
  private static Element rowById(Document doc, String row, String idColumn, String id) {
    NodeList rows = doc.getElementsByTagName(row);
    for (int i = 0; i < rows.getLength(); i++) {
      Element e = (Element) rows.item(i);
      if (id.equals(text(e, idColumn))) {
        return e;
      }
    }
    throw new AssertionError(row + " row " + id + " not found");
  }

  private static String text(Element parent, String child) {
    NodeList list = parent.getElementsByTagName(child);
    assertTrue(list.getLength() > 0, "Missing element <" + child + ">");
    return list.item(0).getTextContent().trim();
  }

  private static Element config() {
    return (Element) refData.getElementsByTagName("OBULOG_Config").item(0);
  }

  private static Element child(Element parent, String name) {
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element && name.equals(n.getNodeName())) {
        return (Element) n;
      }
    }
    throw new AssertionError("Missing child <" + name + ">");
  }

  @Test
  @DisplayName("the config id is the same in the reference data and the dataset where clause")
  void configIdMatchesDatasetWhereClause() {
    assertEquals(CONFIG_ID, config().getAttribute("id"));
    assertEquals(CONFIG_ID, text(config(), "id"));
    assertEquals("id = '" + CONFIG_ID + "'", text(datasetTable, "WHERECLAUSE"));
  }

  @Test
  @DisplayName("the dataset table belongs to the dataset and targets OBULOG_CONFIG")
  void datasetTableTargetsConfig() {
    assertEquals(DATASET_ID, text(datasetTable, "AD_DATASET_ID"));
    assertEquals(CONFIG_TABLE_ID, text(datasetTable, "AD_TABLE_ID"));
  }

  @Test
  @DisplayName("the row purges documents discarded for more than 90 days and keeps the table")
  void purgeConditions() {
    assertEquals("90", text(config(), "olderThan"));
    assertEquals("status = 'DISCARDED'", text(config(), "hQLWhereClause"));
    assertEquals("false", text(config(), "truncateTable"));
    assertEquals("true", text(config(), "active"));
  }

  @Test
  @DisplayName("the row points at the incoming-document table and its Discarded_At column")
  void tableAndColumn() {
    assertEquals(TABLE_IDENTIFIER, child(config(), "table").getAttribute("identifier"));
    assertEquals("1531A29104874CAF9246FC081422074A", child(config(), "table").getAttribute("id"));
    assertEquals("Discarded_At", child(config(), "column").getAttribute("identifier"));
    assertEquals("56FA793C7DEB497C847F5771E34FE76E", child(config(), "column").getAttribute("id"));
  }

  @Test
  @DisplayName("the table identifier is the entity the attachment cleaner is qualified with")
  void tableIdentifierMatchesCleanerQualifier() {
    assertEquals(IncomingDocument.ENTITY_NAME, child(config(), "table").getAttribute("identifier"));
  }

  @Test
  @DisplayName("default values are kept so an administrator's value is never overwritten")
  void defaultValuesOnly() {
    assertEquals("true", refData.getDocumentElement().getAttribute("defaultValues"));
    assertEquals("Y", text(dataset, "ISDEFAULTVALUESDATASET"));
  }

  @Test
  @DisplayName("the dataset is a system-level, exportable one owned by the module")
  void datasetAttributes() {
    assertEquals("4", text(dataset, "ACCESSLEVEL"));
    assertEquals("Y", text(dataset, "EXPORTALLOWED"));
    assertEquals(MODULE_ID, text(dataset, "AD_MODULE_ID"));
  }

  @Test
  @DisplayName("the module declares reference data, otherwise the dataset is never applied")
  void moduleHasReferenceData() {
    assertEquals("Y", text(module, "HASREFERENCEDATA"));
  }

  @Test
  @DisplayName("the dataset checksum is the decimal MD5 of the reference-data file")
  void checksumMatchesFile() throws Exception {
    assertNotNull(refDataFile);
    byte[] md5 = MessageDigest.getInstance("MD5").digest(Files.readAllBytes(refDataFile.toPath()));
    assertEquals(new BigInteger(1, md5).toString(), text(dataset, "CHECKSUM"));
  }
}
