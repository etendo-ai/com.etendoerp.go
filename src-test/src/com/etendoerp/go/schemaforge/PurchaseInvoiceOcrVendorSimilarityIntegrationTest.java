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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import org.hibernate.query.NativeQuery;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.openbravo.base.weld.test.WeldBaseTest;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.service.OBDal;
import org.openbravo.test.base.TestConstants;

import com.etendoerp.go.schemaforge.ocr.OcrLookups.RegionRef;
import com.etendoerp.go.schemaforge.ocr.OcrLookups.ScoredParty;

/**
 * Real-database specs for the vendor-side SQL of the invoice inbox (ETP-6361): the whole-name
 * {@code pg_trgm} similarity search ({@link PurchaseInvoiceOcrVendorSimilarity#similar}, reached
 * through {@link PurchaseInvoiceOcrLookups#similarVendors}), the cached {@code pg_trgm} guard, and the
 * region and country resolution of a new vendor's address ({@code regionById},
 * {@code countryIdByPrinted}).
 *
 * <p><b>Why a DB test.</b> The similarity is computed by PostgreSQL over a SQL twin of
 * {@code VendorNameNormalizer.normalize}; every lookup swallows its failures and answers "nothing", so a
 * wrong column, a broken regular expression or a lost client filter only shows as "no candidates". Only
 * a real execution proves the scores, the floor, the cap, the tie order and the tenant fence.</p>
 *
 * <p><b>Fixtures.</b> Nothing is committed: vendors and regions are inserted natively in the test
 * transaction and rolled back in {@link #cleanUp()}. Vendor names start with the made-up word
 * {@value #WORD}, which no real vendor shares, so only the fixtures reach the floor, and the scores
 * are exact trigram ratios of the pairs chosen below (e.g. {@code abcdefghi} against
 * {@code abcdefghijz} is 80.00).</p>
 *
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceOcrVendorSimilarity
 * @covers com.etendoerp.go.schemaforge.PurchaseInvoiceOcrLookups
 * @covers com.etendoerp.go.schemaforge.ocr.VendorNameNormalizer
 */
public class PurchaseInvoiceOcrVendorSimilarityIntegrationTest extends WeldBaseTest {

  private static final String CLIENT_ID = TestConstants.Clients.FB_GRP;
  private static final String ORG_ID = TestConstants.Orgs.ESP;
  private static final String SYSTEM = "0";
  private static final String WORD = "qzxjvk";
  private static final int FLOOR = 50;
  private static final int LINK_MIN = 70;
  private static final int CAP = 3;

  private final PurchaseInvoiceOcrLookups lookups = new PurchaseInvoiceOcrLookups();

  @Before
  public void prepareContext() {
    OBContext.clearAdminModeStack();
    OBContext.setOBContext(TestConstants.Users.ADMIN, TestConstants.Roles.FB_GRP_ADMIN, CLIENT_ID,
        ORG_ID);
    PurchaseInvoiceOcrVendorSimilarity.resetTrigramCache();
  }

  @After
  public void cleanUp() {
    PurchaseInvoiceOcrVendorSimilarity.resetTrigramCache();
    OBDal.getInstance().rollbackAndClose();
    OBContext.setOBContext((OBContext) null);
  }

  // ---------------------------------------------------------------- similarity bands

  @Test
  public void aScoreJustUnderTheLinkBandIsReturnedByTheFloorButNotByTheBandEdge() {
    String stored = vendor(WORD + " abcdefghijkzzz", true, true, CLIENT_ID);

    ScoredParty found = only(lookups.similarVendors(WORD + " abcdefghi", FLOOR, CAP), stored);
    assertEquals(new BigDecimal("69.57"), found.similarity());
    assertTrue(ofVendor(lookups.similarVendors(WORD + " abcdefghi", LINK_MIN, CAP), stored).isEmpty());
  }

  @Test
  public void exactlySeventyPercentIsInsideTheBandEdge() {
    String stored = vendor(WORD + " abcdefgxyz", true, true, CLIENT_ID);

    ScoredParty found = only(lookups.similarVendors(WORD + " abcdefgh", LINK_MIN, CAP), stored);
    assertEquals(new BigDecimal("70.00"), found.similarity());
  }

  @Test
  public void eightyAndJustOverEightyKeepTheirOwnScores() {
    String eighty = vendor(WORD + " abcdefghijz", true, true, CLIENT_ID);
    String over = vendor(WORD + " abcdefghijzz", true, true, CLIENT_ID);

    List<ScoredParty> byEighty = lookups.similarVendors(WORD + " abcdefghi", FLOOR, CAP);
    assertEquals(new BigDecimal("80.00"), only(byEighty, eighty).similarity());

    List<ScoredParty> byOver = lookups.similarVendors(WORD + " abcdefghij", FLOOR, CAP);
    assertEquals(new BigDecimal("80.95"), only(byOver, over).similarity());
  }

  @Test
  public void anIdenticalNormalFormScoresExactlyOneHundredAndIsNeverAbove() {
    String stored = vendor(WORD + " abcdefghi", true, true, CLIENT_ID);

    ScoredParty found = only(lookups.similarVendors(WORD + " abcdefghi", FLOOR, CAP), stored);
    assertEquals(new BigDecimal("100.00"), found.similarity());
  }

  @Test
  public void belowTheFloorNothingIsReturned() {
    String stored = vendor(WORD + " abcdefghi", true, true, CLIENT_ID);

    assertTrue(ofVendor(lookups.similarVendors(WORD + " zzzzzz yyyyy", FLOOR, CAP), stored)
        .isEmpty());
  }

  // ---------------------------------------------------------------- normal form

  @Test
  public void legalSuffixesAndPunctuationDoNotChangeTheScore() {
    String stored = vendor(WORD + " Abcdefghi S.L.", true, true, CLIENT_ID);

    assertEquals(new BigDecimal("100.00"),
        only(lookups.similarVendors(WORD + " abcdefghi SA", FLOOR, CAP), stored).similarity());
    assertEquals(new BigDecimal("100.00"),
        only(lookups.similarVendors(WORD + " ABCDEFGHI", FLOOR, CAP), stored).similarity());
  }

  @Test
  public void accentsAreFoldedOnBothSides() {
    String stored = vendor(WORD + " Cafetería Garçon", true, true, CLIENT_ID);

    assertEquals(new BigDecimal("100.00"),
        only(lookups.similarVendors(WORD + " cafeteria garcon", FLOOR, CAP), stored).similarity());
  }

  @Test
  public void aNameThatMerelyContainsThePrintedOneNeverScoresOneHundred() {
    String stored = vendor(WORD + " abcde fghijkl holdings group", true, true, CLIENT_ID);

    BigDecimal score = only(lookups.similarVendors(WORD + " abcde", 1, CAP), stored).similarity();
    assertTrue("contained must score under 100 but was " + score,
        score.compareTo(new BigDecimal("100")) < 0);
  }

  @Test
  public void aPrintedNameThatIsOnlyLegalSuffixesOrPunctuationSearchesNothing() {
    vendor(WORD + " abcdefghi", true, true, CLIENT_ID);

    assertTrue(lookups.similarVendors("S.L.", FLOOR, CAP).isEmpty());
    assertTrue(lookups.similarVendors("  ", FLOOR, CAP).isEmpty());
    assertTrue(lookups.similarVendors(null, FLOOR, CAP).isEmpty());
  }

  // ---------------------------------------------------------------- cap and order

  @Test
  public void theCapKeepsThreeAndTiesAreOrderedByName() {
    // All four normalize to the same form (suffixes stripped), so they tie at 100 and the name decides.
    String plain = vendor(WORD + " abcdefghi", true, true, CLIENT_ID);
    String ltd = vendor(WORD + " abcdefghi Ltd", true, true, CLIENT_ID);
    String sa = vendor(WORD + " abcdefghi SA", true, true, CLIENT_ID);
    vendor(WORD + " abcdefghi SL", true, true, CLIENT_ID);

    List<ScoredParty> found = lookups.similarVendors(WORD + " abcdefghi", FLOOR, CAP);

    assertEquals(List.of(plain, ltd, sa), ids(found));
  }

  @Test
  public void aBetterScoreComesBeforeAnAlphabeticallyEarlierWorseOne() {
    // The worse name sorts first alphabetically (a prefix of the other), yet scores 80 against 100.
    String worse = vendor(WORD + " abcdefghi", true, true, CLIENT_ID);
    String exact = vendor(WORD + " abcdefghijz", true, true, CLIENT_ID);

    List<String> order = ids(lookups.similarVendors(WORD + " abcdefghijz", FLOOR, CAP));

    assertEquals(List.of(exact, worse), order);
  }

  // ---------------------------------------------------------------- scope

  @Test
  public void aVendorOfAnotherClientIsNeverReturnedEvenWithTheSameName() {
    String mine = vendor(WORD + " abcdefghi", true, true, CLIENT_ID);
    String theirs = vendor(WORD + " abcdefghi", true, true, otherClientId());

    List<String> found = ids(lookups.similarVendors(WORD + " abcdefghi", FLOOR, CAP));

    assertEquals(List.of(mine), found);
    assertFalse(found.contains(theirs));
  }

  @Test
  public void inactiveVendorsAndPartnersThatAreNotVendorsAreNotCandidates() {
    vendor(WORD + " abcdefghi", true, false, CLIENT_ID);
    vendor(WORD + " abcdefghi", false, true, CLIENT_ID);

    assertTrue(lookups.similarVendors(WORD + " abcdefghi", FLOOR, CAP).isEmpty());
  }

  // ---------------------------------------------------------------- pg_trgm guard

  @Test
  public void theTrigramProbeSeesTheInstalledExtensionAndCachesIt() throws Exception {
    assertTrue(PurchaseInvoiceOcrVendorSimilarity.trigramAvailable());
    assertEquals(Boolean.TRUE, cachedTrigramAnswer());
  }

  @Test
  public void whenTheCachedAnswerIsNoTheSimilaritySearchIsSkippedNotFailed() throws Exception {
    vendor(WORD + " abcdefghi", true, true, CLIENT_ID);
    setCachedTrigramAnswer(Boolean.FALSE);

    assertFalse(PurchaseInvoiceOcrVendorSimilarity.trigramAvailable());
    assertTrue(lookups.similarVendors(WORD + " abcdefghi", FLOOR, CAP).isEmpty());

    PurchaseInvoiceOcrVendorSimilarity.resetTrigramCache();
    assertEquals(1, lookups.similarVendors(WORD + " abcdefghi", FLOOR, CAP).size());
  }

  // ---------------------------------------------------------------- region

  @Test
  public void anActiveRegionAnswersItsNameAndCountry() {
    String country = countryIdOf("ES");
    String regionId = region("Qzxjvk Region", country, true);

    Optional<RegionRef> found = lookups.regionById(regionId);

    assertTrue(found.isPresent());
    assertEquals(regionId, found.get().id());
    assertEquals("Qzxjvk Region", found.get().name());
    assertEquals(country, found.get().countryId());
  }

  @Test
  public void anUnknownBlankOrInactiveRegionIsRefused() {
    String inactive = region("Qzxjvk Dormant", countryIdOf("ES"), false);

    assertTrue(lookups.regionById(inactive).isEmpty());
    assertTrue(lookups.regionById("NO-SUCH-REGION").isEmpty());
    assertTrue(lookups.regionById("").isEmpty());
    assertTrue(lookups.regionById(null).isEmpty());
  }

  @Test
  public void aRegionOfAnotherCountryDoesNotMatchThePrintedCountry() {
    // The mismatch the apply step refuses: the region's country is not the one the document prints.
    String regionId = region("Qzxjvk Elsewhere", countryIdOf("SK"), true);

    RegionRef region = lookups.regionById(regionId).orElseThrow();

    assertFalse(lookups.countryIdByPrinted("ES").filter(region.countryId()::equals).isPresent());
    assertTrue(lookups.countryIdByPrinted("SK").filter(region.countryId()::equals).isPresent());
  }

  // ---------------------------------------------------------------- country

  @Test
  public void aBlankPrintedCountryDefaultsToSpain() {
    assertEquals(Optional.of(countryIdOf("ES")), lookups.countryIdByPrinted(""));
    assertEquals(Optional.of(countryIdOf("ES")), lookups.countryIdByPrinted(null));
  }

  @Test
  public void aCountryIsResolvedByIsoCodeOrByTheExactLabel() {
    assertEquals(Optional.of(countryIdOf("SK")), lookups.countryIdByPrinted("SK"));
    assertEquals(Optional.of(countryIdOf("SK")), lookups.countryIdByPrinted("sk"));
    assertEquals(Optional.of(countryIdOf("SK")), lookups.countryIdByPrinted("Slovakia"));
    assertEquals(Optional.of(countryIdOf("SK")), lookups.countryIdByPrinted("Eslovaquia"));
    assertEquals(Optional.of(countryIdOf("ES")), lookups.countryIdByPrinted("España"));
  }

  @Test
  public void aCountryIsResolvedByItsIdMarker() {
    // ETP-6361: the SPA stores id:<c_country_id> for a country whose label maps to no ISO code
    String sk = countryIdOf("SK");
    assertEquals(Optional.of(sk), lookups.countryIdByPrinted("id:" + sk));
    assertEquals(Optional.of(sk), lookups.countryIdByPrinted("  id:" + sk + " "));
    // a BARE id (the core ids are numeric: an OCR-read number) is never a country
    assertTrue(lookups.countryIdByPrinted(sk).isEmpty());
    assertTrue(lookups.countryIdByPrinted(countryIdOf("ES")).isEmpty());
    // unknown id, wrong case, spaces, prefix of an id
    assertTrue(lookups.countryIdByPrinted("id:999999999").isEmpty());
    assertTrue(lookups.countryIdByPrinted("ID:" + sk).isEmpty());
    assertTrue(lookups.countryIdByPrinted("id: " + sk).isEmpty());
    assertTrue(lookups.countryIdByPrinted("id:" + sk.substring(0, sk.length() - 1)).isEmpty());
    // the region-vs-country check of apply works with the marker, and not with the bare id
    String regionId = region("Qzxjvk Id Region", sk, true);
    RegionRef region = lookups.regionById(regionId).orElseThrow();
    assertTrue(lookups.countryIdByPrinted("id:" + sk).filter(region.countryId()::equals)
        .isPresent());
    assertFalse(lookups.countryIdByPrinted(sk).filter(region.countryId()::equals).isPresent());
  }

  @Test
  public void anInactiveCountryIdMarkerIsNotResolved() {
    String sk = countryIdOf("SK");
    OBDal.getInstance().getSession().createNativeQuery(
        "UPDATE c_country SET isactive = 'N' WHERE c_country_id = :id")
        .setParameter("id", sk).executeUpdate();

    assertTrue(lookups.countryIdByPrinted("id:" + sk).isEmpty());
  }

  @Test
  public void aPrintedCountryNeverMatchesByPrefix() {
    // "ES" is Spain's ISO code; it must not be read as the start of "Eslovaquia" or "Eslovenia".
    assertEquals(Optional.of(countryIdOf("ES")), lookups.countryIdByPrinted("ES"));
    assertTrue(lookups.countryIdByPrinted("Eslov").isEmpty());
    assertTrue(lookups.countryIdByPrinted("Eslovaq").isEmpty());
    assertTrue(lookups.countryIdByPrinted("Slovak").isEmpty());
    assertTrue(lookups.countryIdByPrinted("Qzxjvkland").isEmpty());
  }

  // ---------------------------------------------------------------- fixtures

  private static List<ScoredParty> ofVendor(List<ScoredParty> found, String id) {
    return found.stream().filter(s -> id.equals(s.party().id())).collect(Collectors.toList());
  }

  private static ScoredParty only(List<ScoredParty> found, String id) {
    List<ScoredParty> mine = ofVendor(found, id);
    assertEquals("expected exactly one hit for " + id + " in " + found, 1, mine.size());
    return mine.get(0);
  }

  private static List<String> ids(List<ScoredParty> found) {
    return found.stream().map(s -> s.party().id()).collect(Collectors.toList());
  }

  private static Field trigramField() throws ReflectiveOperationException {
    Field field = PurchaseInvoiceOcrVendorSimilarity.class.getDeclaredField("trigramInstalled");
    field.setAccessible(true);
    return field;
  }

  private static Boolean cachedTrigramAnswer() throws ReflectiveOperationException {
    return (Boolean) trigramField().get(null);
  }

  private static void setCachedTrigramAnswer(Boolean value) throws ReflectiveOperationException {
    trigramField().set(null, value);
  }

  /**
   * A vendor inserted with native SQL on the DAL session's own connection (the DAL cannot create a
   * partner in client F&amp;B: its identifier sequence only exists for product tenants). Visible to
   * the queries right away, undone by the rollback in {@link #cleanUp()}.
   */
  private String vendor(String name, boolean vendor, boolean active, String clientId) {
    OBContext.setAdminMode(false);
    try {
      String id = newId();
      NativeQuery<?> insert = OBDal.getInstance().getSession().createNativeQuery(
          "INSERT INTO c_bpartner (c_bpartner_id, ad_client_id, ad_org_id, isactive, createdby, "
              + "updatedby, value, name, isvendor, iscustomer, c_bp_group_id) "
              + "VALUES (:id, :client, :org, :active, :user, :user, :value, :name, :vendor, "
              + ":customer, :cat)");
      insert.setParameter("id", id);
      insert.setParameter("client", clientId);
      insert.setParameter("org", CLIENT_ID.equals(clientId) ? ORG_ID : SYSTEM);
      insert.setParameter("active", active ? "Y" : "N");
      insert.setParameter("user", TestConstants.Users.ADMIN);
      insert.setParameter("value", "esim-" + id);
      insert.setParameter("name", name);
      insert.setParameter("vendor", vendor ? "Y" : "N");
      insert.setParameter("customer", vendor ? "N" : "Y");
      insert.setParameter("cat", categoryIdOf(clientId));
      insert.executeUpdate();
      return id;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  /** A shared (system client) region, so every tenant can read it; rolled back with the test. */
  private String region(String name, String countryId, boolean active) {
    OBContext.setAdminMode(false);
    try {
      String id = newId();
      NativeQuery<?> insert = OBDal.getInstance().getSession().createNativeQuery(
          "INSERT INTO c_region (c_region_id, ad_client_id, ad_org_id, isactive, createdby, "
              + "updatedby, name, c_country_id) "
              + "VALUES (:id, :client, :org, :active, :user, :user, :name, :country)");
      insert.setParameter("id", id);
      insert.setParameter("client", SYSTEM);
      insert.setParameter("org", SYSTEM);
      insert.setParameter("active", active ? "Y" : "N");
      insert.setParameter("user", TestConstants.Users.ADMIN);
      insert.setParameter("name", name);
      insert.setParameter("country", countryId);
      insert.executeUpdate();
      return id;
    } finally {
      OBContext.restorePreviousMode();
    }
  }

  private static String newId() {
    return (String) OBDal.getInstance().getSession().createNativeQuery("SELECT get_uuid()")
        .uniqueResult();
  }

  private static String countryIdOf(String isoCode) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(
        "SELECT c_country_id FROM c_country WHERE countrycode = :code AND isactive = 'Y'");
    query.setParameter("code", isoCode);
    Object id = query.uniqueResult();
    assertNotNull("the database must have the country " + isoCode, id);
    return (String) id;
  }

  private static String categoryIdOf(String clientId) {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(
        "SELECT c_bp_group_id FROM c_bp_group WHERE ad_client_id = :c AND isactive = 'Y' "
            + "ORDER BY isdefault DESC, c_bp_group_id LIMIT 1");
    query.setParameter("c", clientId);
    Object id = query.uniqueResult();
    assertNotNull("client " + clientId + " must own a business partner category", id);
    return (String) id;
  }

  /** Any other client that can own a partner: the fixture the fence is proved against. */
  private static String otherClientId() {
    NativeQuery<?> query = OBDal.getInstance().getSession().createNativeQuery(
        "SELECT g.ad_client_id FROM c_bp_group g JOIN ad_client c ON c.ad_client_id = g.ad_client_id "
            + "WHERE g.ad_client_id NOT IN ('0', :fb) AND g.isactive = 'Y' AND c.isactive = 'Y' "
            + "ORDER BY g.ad_client_id LIMIT 1");
    query.setParameter("fb", CLIENT_ID);
    Object id = query.uniqueResult();
    assertNotNull("the tenant fence needs a second client with a business partner category", id);
    return (String) id;
  }
}
