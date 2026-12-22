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

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;
import org.hibernate.query.NativeQuery;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.etendoerp.go.schemaforge.data.IncomingDocument;
import com.etendoerp.go.schemaforge.ocr.InvoiceInboxTotals;

/**
 * Test support for the specs that need rows COMMITTED (a re-link commits once per document, and two
 * confirmations race on two sessions): inbox rows, vendors and products as the specs insert them,
 * and the exact-id clean-up that leaves the database as it was found. Not a test.
 */
final class InvoiceInboxCommittedFixtures {

  static final String CLIENT_ID = "802509E12436405C86BA1FD5B1DF508C";
  static final String OTHER_CLIENT_ID = "23C59575B9CF467C9620760EB255B389";
  static final String ORG_ID = "61849243BE89460EB70866880A545D50";
  static final String USER_ID = "47EAF009B7BB42BBB663C7BA1792D958";
  static final String ROLE_ID = "9B8D736190724807AB256DC95F20EC5E";
  static final String ID = "id";
  private static final String EUR = "102";
  private static final String IVA_21 = "A5AE8250883C47498DA5BD73FB5376CB";
  private static final String UOM_METER = "54E1CF8449474628BEA191E0532EEC3E";
  private static final String CATEGORY = "EBAE46FD129049DEB26B948E160C6AD8";
  private static final String TAX_CATEGORY_IVA_21 = "FF80818123B7FC160123B804AB88000B";
  private static final String GROUP_VENDORS = "01099ABCE98A40BBA20022ABDD10FD2F";

  private InvoiceInboxCommittedFixtures() {
  }

  /** A Spanish company tax id of type B with a valid control digit, from a seven-digit number. */
  static String cif(int sevenDigits) {
    String digits = String.format("%07d", sevenDigits);
    int sum = 0;
    for (int i = 0; i < 7; i++) {
      int digit = digits.charAt(i) - '0';
      if (i % 2 == 0) {
        digit *= 2;
        sum += digit / 10 + digit % 10;
      } else {
        sum += digit;
      }
    }
    return "B" + digits + (10 - sum % 10) % 10;
  }

  /** A vendor block as the matcher stores it when it found nobody. */
  static JSONObject newVendor(String name, String taxId) throws JSONException {
    return new JSONObject().put("state", "new").put("candidates", new JSONArray())
        .put("locationId", JSONObject.NULL).put("addressState", "UNKNOWN")
        .put("extracted", new JSONObject().put("name", name).put("taxId", taxId)
            .put("address", "Calle Mayor 1").put("postalCode", "50004").put("city", "Zaragoza")
            .put("country", "").put("email", "").put("phone", ""));
  }

  /** A line whose product is new, printed as extracted line {@code index}. */
  static JSONObject newLine(String name, int index) throws JSONException {
    return new JSONObject().put("index", index).put("description", name)
        .put("quantity", new BigDecimal("1")).put("unitPrice", new BigDecimal("10.00"))
        .put("taxRate", new BigDecimal("21")).put("taxLabel", "")
        .put("tax", new JSONObject().put(ID, IVA_21).put("rate", new BigDecimal("21"))
            .put("state", "resolved").put("matchedBy", "manual").put("docTaxAmount", "D"))
        .put("product", new JSONObject().put(ID, JSONObject.NULL).put("state", "new")
            .put("candidates", new JSONArray())
            .put("new", new JSONObject().put("name", name).put("uomId", UOM_METER)
                .put("categoryId", CATEGORY)));
  }

  /** A review document as the inbox stores it. */
  static JSONObject document(JSONObject vendor, JSONArray lines, String number)
      throws JSONException {
    BigDecimal total = InvoiceInboxTotals.totals(lines, 2).total();
    JSONObject header = new JSONObject().put("vendor", vendor)
        .put("receiver", new JSONObject().put("check", "match"))
        .put("duplicate", new JSONObject().put("state", "none").put("inbox", new JSONArray())
            .put("invoices", new JSONArray()))
        .put("currencyId", EUR).put("documentNo", number).put("invoiceDate", "2026-11-02")
        .put("totalAmount", total).put("totalSource", "printed")
        .put("paymentTerms", JSONObject.NULL)
        .put("proposedPaymentTerms", new JSONObject().put("name", "1 D\u00edas").put("days", 1))
        .put("dueDate", plain("SELECT to_char(c_paymentduedate(NULL, 'N', NULL, NULL, NULL, 1, 0,"
            + " '%', 'Y', CAST('2026-11-02' AS timestamp)), 'YYYY-MM-DD')"));
    return new JSONObject().put("version", 1).put("lines", lines)
        .put("notices", new JSONArray()).put("header", header)
        .put("validation", new JSONObject().put("valid", true).put("missing", new JSONArray()));
  }

  /** The extraction a row keeps: the printed description of each line. */
  static String extraction(String... printed) throws JSONException {
    JSONArray items = new JSONArray();
    for (String text : printed) {
      items.put(new JSONObject().put("description", text));
    }
    return new JSONObject().put("line_items", items).toString();
  }

  /**
   * Inserts (flushes, does not commit) an inbox row.
   *
   * @param fileName the file name, what {@link #deleteRowsNamed} finds it by
   * @param taxId    the extracted tax id column, {@code null} for none
   * @param reviewed whether the person marked it reviewed
   * @param current  the current data, as is
   * @param extracted the stored extraction, {@code null} for none
   */
  static String row(String clientId, String orgId, String status, String fileName, String taxId,
      boolean adjusted, boolean reviewed, String current, String extracted) {
    OBContext.setAdminMode(false);
    try {
      IncomingDocument row = OBProvider.getInstance().get(IncomingDocument.class);
      row.setClient(OBDal.getInstance().get(Client.class, clientId));
      row.setOrganization(OBDal.getInstance().get(Organization.class, orgId));
      row.setActive(true);
      row.setFileName(fileName);
      row.setSource("UPLOAD");
      row.setTargetType("PURCHASE_INVOICE");
      row.setStatus(status);
      row.setAdjusted(adjusted);
      row.setReviewed(reviewed);
      row.setProcessingAttempts(0L);
      row.setExtractedTaxID(taxId);
      row.setCurrentData(current);
      row.setExtractedData(extracted);
      OBDal.getInstance().save(row);
      OBDal.getInstance().flush();
      return row.getId();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /** A vendor without address, inserted through the session (committed with it). */
  static String insertVendor(String clientId, String orgId, String name, String taxId) {
    String id = plain("SELECT get_uuid()");
    update("INSERT INTO c_bpartner (c_bpartner_id, ad_client_id, ad_org_id, createdby, updatedby,"
        + " value, name, c_bp_group_id, isvendor, taxid) VALUES (:id, :client, :org, :user, :user,"
        + " :value, :name, :group, 'Y', :tax)", ID, id, "client", clientId, "org", orgId, "user",
        USER_ID, "value", id, "name", name, "group", GROUP_VENDORS, "tax", taxId);
    return id;
  }

  /** A Spanish bill-to address for the vendor, so the vendor has one (what a confirmation creates for a new vendor). */
  static void insertAddress(String vendorId, String prefix) {
    insertAddress(vendorId, prefix, true, true);
  }

  /**
   * An address of the vendor: {@code billTo == false} makes it a location that is none an invoice
   * address, {@code active == false} an inactive one (neither counts as the vendor's bill-to address).
   */
  static void insertAddress(String vendorId, String prefix, boolean billTo, boolean active) {
    insertAddress(vendorId, prefix, billTo, active, ORG_ID);
  }

  /** The same, in the organization given (the location and its business partner location both). */
  static void insertAddress(String vendorId, String prefix, boolean billTo, boolean active,
      String orgId) {
    String location = plain("SELECT get_uuid()");
    update("INSERT INTO c_location (c_location_id, ad_client_id, ad_org_id, createdby, updatedby,"
        + " address1, city, postal, c_country_id) VALUES (:id, :client, :org, :user, :user,"
        + " :address, 'Zaragoza', '50004', '106')", ID, location, "client", CLIENT_ID, "org",
        orgId, "user", USER_ID, "address", prefix + " loc");
    update("INSERT INTO c_bpartner_location (c_bpartner_location_id, ad_client_id, ad_org_id,"
        + " createdby, updatedby, name, c_bpartner_id, c_location_id, isbillto, isactive) VALUES"
        + " (get_uuid(), :client, :org, :user, :user, 'Sede', :vendor, :location, :billTo,"
        + " :active)", "client", CLIENT_ID, "org", orgId, "user", USER_ID, "vendor", vendorId,
        "location", location, "billTo", billTo ? "Y" : "N", "active", active ? "Y" : "N");
  }

  /**
   * A new organization of the client next to the usual one (both under the "*" node), so a document
   * there is in a tree the usual organization's vendors do not reach. The database wires the tree
   * node, the org info and the access of the role by trigger; {@code writable == false} takes the
   * role's access away.
   */
  static String insertOrganization(String name, boolean writable) {
    String id = plain("SELECT get_uuid()");
    update("INSERT INTO ad_org (ad_org_id, ad_client_id, createdby, updatedby, value, name,"
        + " ad_orgtype_id, isready) VALUES (:id, :client, :user, :user, :value, :name, '2', 'Y')",
        ID, id, "client", CLIENT_ID, "user", USER_ID, "value", id, "name", name);
    if (!writable) {
      update("DELETE FROM ad_role_orgaccess WHERE ad_org_id = :id", ID, id);
    }
    return id;
  }

  /** A purchasable product of the tenant, inserted through the session. */
  static String insertProduct(String name) {
    String id = plain("SELECT get_uuid()");
    update("INSERT INTO m_product (m_product_id, ad_client_id, ad_org_id, createdby, updatedby,"
        + " value, name, c_uom_id, m_product_category_id, c_taxcategory_id) VALUES (:id, :client,"
        + " :org, :user, :user, :value, :name, :uom, :category, :taxCategory)", ID, id, "client",
        CLIENT_ID, "org", ORG_ID, "user", USER_ID, "value", id, "name", name, "uom", UOM_METER,
        "category", CATEGORY, "taxCategory", TAX_CATEGORY_IVA_21);
    return id;
  }

  /** Removes what a spec committed, by exact ids and file names, in one transaction of its own. */
  static void deleteCommitted(String fileNamePrefix, List<String> vendorIds,
      List<String> productIds) {
    OBDal.getInstance().rollbackAndClose();
    OBContext.setAdminMode(false);
    try {
      update("DELETE FROM etgo_incoming_document WHERE file_name LIKE :prefix", "prefix",
          fileNamePrefix + "%");
      update("DELETE FROM c_bpartner WHERE ad_client_id = :client AND name LIKE :prefix", "client",
          CLIENT_ID, "prefix", fileNamePrefix + "%");
      update("DELETE FROM c_bpartner_location WHERE c_bpartner_id IN (SELECT c_bpartner_id FROM"
          + " c_bpartner WHERE ad_client_id = :client AND name LIKE :prefix)", "client", CLIENT_ID,
          "prefix", fileNamePrefix + "%");
      update("DELETE FROM c_location WHERE address1 LIKE :prefix", "prefix", fileNamePrefix + "%");
      for (String id : vendorIds) {
        update("DELETE FROM c_bpartner_location WHERE c_bpartner_id = :id", ID, id);
        update("DELETE FROM c_bpartner WHERE c_bpartner_id = :id", ID, id);
      }
      deleteOrganizations(fileNamePrefix);
      for (String id : productIds) {
        update("DELETE FROM m_productprice WHERE m_product_id = :id", ID, id);
        update("DELETE FROM m_product WHERE m_product_id = :id", ID, id);
      }
      OBDal.getInstance().commitAndClose();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /** The id of the version of the client's default purchase price list that is valid now, {@code null} when none. */
  static String defaultPurchaseListVersion() {
    return plain("SELECT v.m_pricelist_version_id FROM m_pricelist pl JOIN m_pricelist_version v"
        + " ON v.m_pricelist_id = pl.m_pricelist_id WHERE pl.ad_client_id = '" + CLIENT_ID
        + "' AND pl.isdefault = 'Y' AND pl.issopricelist = 'N' AND pl.isactive = 'Y'"
        + " AND v.isactive = 'Y' AND v.validfrom <= now() ORDER BY v.validfrom DESC LIMIT 1");
  }

  /** A standard price of the product in a price list version (deleted with the product by {@link #deleteCommitted}). */
  static void insertProductPrice(String versionId, String productId, String price) {
    update("INSERT INTO m_productprice (m_productprice_id, m_pricelist_version_id, m_product_id,"
        + " ad_client_id, ad_org_id, isactive, createdby, updatedby, pricelist, pricestd,"
        + " pricelimit) VALUES (get_uuid(), :version, :product, :client, :org, 'Y', :user, :user,"
        + " CAST(:price AS numeric), CAST(:price AS numeric), CAST(:price AS numeric))",
        "version", versionId, "product", productId, "client", CLIENT_ID, "org", ORG_ID, "user",
        USER_ID, "price", price);
  }

  private static void deleteOrganizations(String prefix) {
    String where = " IN (SELECT ad_org_id FROM ad_org WHERE ad_client_id = '" + CLIENT_ID
        + "' AND name LIKE :prefix)";
    update("DELETE FROM ad_role_orgaccess WHERE ad_org_id" + where, "prefix", prefix + "%");
    update("DELETE FROM ad_orginfo WHERE ad_org_id" + where, "prefix", prefix + "%");
    update("DELETE FROM ad_treenode WHERE node_id" + where, "prefix", prefix + "%");
    update("DELETE FROM ad_org WHERE ad_client_id = '" + CLIENT_ID + "' AND name LIKE :prefix",
        "prefix", prefix + "%");
  }

  static void update(String sql, Object... nameValue) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    for (int i = 0; i < nameValue.length; i += 2) {
      query.setParameter((String) nameValue[i], nameValue[i + 1]);
    }
    query.executeUpdate();
  }

  static String text(String sql, String id) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(sql);
    query.setParameter(ID, id);
    Object value = query.uniqueResult();
    return value == null ? null : String.valueOf(value);
  }

  static String plain(String sql) {
    return String.valueOf(OBDal.getInstance().getSession().createNativeQuery(sql).uniqueResult());
  }

  /**
   * Returns once the wall clock is at least {@code millis} milliseconds later than when it was called, so
   * that a row written next gets an audit token (millisecond resolution) different from every row written
   * before. Spins on the clock: nothing to sleep through, no timer to wait for.
   */
  static void awaitClockAdvance(int millis) {
    long until = System.currentTimeMillis() + millis;
    while (System.currentTimeMillis() < until) {
      Thread.onSpinWait();
    }
  }

  /**
   * Polls {@code condition} every 20 ms until it holds or {@code timeoutMillis} passes (a timed wait on a
   * latch nobody counts down, not a sleep).
   *
   * @return whether the condition held before the timeout
   */
  static boolean awaitCondition(BooleanSupplier condition, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    CountDownLatch never = new CountDownLatch(1);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() >= deadline) {
        return false;
      }
      never.await(20, TimeUnit.MILLISECONDS);
    }
    return true;
  }

  /** The rows a spec could leave behind, as one comparable string. */
  static String snapshot() {
    return plain("SELECT (SELECT count(*) FROM etgo_incoming_document) || '/'"
        + " || (SELECT count(*) FROM c_bpartner) || '/' || (SELECT count(*) FROM m_product)"
        + " || '/' || (SELECT count(*) FROM c_invoice)"
        + " || '/' || (SELECT count(*) FROM c_bpartner_location)"
        + " || '/' || (SELECT count(*) FROM c_location) || '/' || (SELECT count(*) FROM ad_org)");
  }

  /** The stored review document of a row. */
  static JSONObject stored(String id) throws JSONException {
    return new JSONObject(text("SELECT current_data FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id));
  }

  /** One column of a row, read from the database (not from the session's cache). */
  static String column(String column, String id) {
    return text("SELECT " + column + " FROM etgo_incoming_document WHERE"
        + " etgo_incoming_document_id = :id", id);
  }

  /** The current value and audit stamp of every sequence, to restore what a confirmation bumped. */
  static List<String> sequences() {
    @SuppressWarnings("unchecked")
    List<Object[]> rows = OBDal.getInstance().getSession().createNativeQuery(
        "SELECT ad_sequence_id, currentnext, updated FROM ad_sequence").list();
    return rows.stream().map(r -> r[0] + "|" + r[1] + "|" + r[2]).toList();
  }

  /** Puts back the sequences whose value moved since {@link #sequences()}. */
  static void restoreSequences(List<String> before) {
    OBDal.getInstance().rollbackAndClose();
    OBContext.setAdminMode(false);
    try {
      for (String entry : before) {
        String[] parts = entry.split("\\|");
        update("UPDATE ad_sequence SET currentnext = CAST(:next AS numeric),"
            + " updated = CAST(:updated AS timestamp) WHERE ad_sequence_id = :id AND"
            + " currentnext <> CAST(:next AS numeric)", ID, parts[0], "next", parts[1], "updated",
            parts[2]);
      }
      OBDal.getInstance().commitAndClose();
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /**
   * Removes what confirming documents of the prefix committed, by the exact rows it can reach: the
   * rows, the invoices of the vendors of that prefix with their taxes and lines, the products with
   * their prices and accounts, and the vendors with their accounts, addresses and locations.
   */
  static void deleteConfirmed(String prefix) {
    OBDal.getInstance().rollbackAndClose();
    OBContext.setAdminMode(false);
    try {
      String like = prefix + "%";
      String vendors = "SELECT c_bpartner_id FROM c_bpartner WHERE ad_client_id = '" + CLIENT_ID
          + "' AND name LIKE :prefix";
      String invoices = "SELECT c_invoice_id FROM c_invoice WHERE c_bpartner_id IN (" + vendors
          + ")";
      String products = "SELECT m_product_id FROM m_product WHERE name LIKE :prefix";
      update("DELETE FROM etgo_incoming_document WHERE file_name LIKE :prefix", "prefix", like);
      update("DELETE FROM c_invoicetax WHERE c_invoice_id IN (" + invoices + ")", "prefix", like);
      update("DELETE FROM c_invoiceline WHERE c_invoice_id IN (" + invoices + ")", "prefix", like);
      update("DELETE FROM c_invoice WHERE c_bpartner_id IN (" + vendors + ")", "prefix", like);
      update("DELETE FROM m_productprice WHERE m_product_id IN (" + products + ")", "prefix", like);
      update("DELETE FROM m_product_acct WHERE m_product_id IN (" + products + ")", "prefix", like);
      update("DELETE FROM m_product WHERE name LIKE :prefix", "prefix", like);
      for (String account : new String[] { "c_bp_customer_acct", "c_bp_employee_acct",
          "c_bp_vendor_acct" }) {
        update("DELETE FROM " + account + " WHERE c_bpartner_id IN (" + vendors + ")", "prefix",
            like);
      }
      update("CREATE TEMP TABLE etgo_race_loc ON COMMIT DROP AS SELECT c_location_id FROM"
          + " c_bpartner_location WHERE c_bpartner_id IN (" + vendors + ")", "prefix", like);
      update("DELETE FROM c_bpartner_location WHERE c_bpartner_id IN (" + vendors + ")", "prefix",
          like);
      update("DELETE FROM c_bpartner WHERE ad_client_id = '" + CLIENT_ID
          + "' AND name LIKE :prefix", "prefix", like);
      update("DELETE FROM c_location WHERE c_location_id IN (SELECT c_location_id FROM"
          + " etgo_race_loc)");
      OBDal.getInstance().commitAndClose();
    } finally {
      OBContext.restorePreviousMode();
    }
  }
}
