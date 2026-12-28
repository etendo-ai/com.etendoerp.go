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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.openbravo.base.provider.OBProvider;
import org.openbravo.dal.core.OBContext;
import org.openbravo.dal.core.SessionHandler;
import org.openbravo.dal.service.OBCriteria;
import org.openbravo.dal.service.OBDal;
import org.openbravo.model.ad.access.User;
import org.openbravo.model.ad.system.Client;
import org.openbravo.model.common.enterprise.Organization;

import com.auth0.jwt.interfaces.Claim;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.etendoerp.go.auth.DalWarehouseResolver;
import com.etendoerp.go.auth.EnvironmentRequestAuthenticator;
import com.etendoerp.go.payment.TenantEnvironmentLifecycleService;
import com.etendoerp.go.schemaforge.data.SupportConversation;
import com.etendoerp.go.schemaforge.data.SupportMessage;
import com.etendoerp.go.session.GoSessionAuthenticator;
import com.etendoerp.go.session.GoSessionRoleReconciler;
import com.etendoerp.go.session.GoSessionService;
import com.etendoerp.go.session.JdbcGoSessionStore;
import com.smf.securewebservices.utils.SecureWebServicesUtils;

/**
 * Tests for {@link SupportConversationsServlet}.
 *
 * Exercises the servlet exclusively through its public {@code doGet}/{@code doPost}
 * contract. Persistence goes through a mocked {@link SupportConversationStore} handed to the
 * servlet's constructor, so no test touches the DAL or its statics — {@link SupportConversation}
 * and {@link SupportMessage} are AD-generated {@code BaseOBObject} entities that require a live
 * Openbravo model to back real getters/setters, so tests use plain Mockito mocks of the entity
 * classes (stubbing only the getters each handler actually reads) rather than instantiating them.
 * Outbound ADK/Jira calls are mocked via {@link SupportIntegrationClient} static mocks so tests
 * never touch the network.
 *
 * @covers com.etendoerp.go.support.SupportConversationsServlet
 */
class SupportConversationsServletTest {

  private static final String VALID_TOKEN = "Bearer valid-token";
  private static final String USER_ID = "100";
  private static final String ROLE_ID = "ROLE1";
  private static final String CLIENT_ID = "CLIENT1";
  private static final String ORG_ID = "ORG1";
  private static final String FIELD_MESSAGES_LITERAL = "messages";

  /** Unstubbed lookups answer {@code null} and unstubbed lists answer empty, as an empty table would. */
  private final SupportConversationStore store = mock(SupportConversationStore.class);

  /** Forces the servlet's fire-and-forget Jira background thread (see
   * {@link SupportConversationsServlet#backgroundTaskRunner}) onto the SAME thread as the
   * test, for every test in this class — not just the ones that currently exercise it —
   * so a future test can never again silently escape a {@code MockedStatic<SupportIntegrationClient>}
   * block and fire a real HTTP POST against whatever real Jira credentials happen to be
   * configured on the machine running the suite (confirmed incident: ticket SUP-5 in the
   * real Etendo Jira received months of unmocked "hola" / fake CSAT spam from exactly this
   * class before this seam existed). */
  @BeforeEach
  void forceSynchronousBackgroundTasks() {
    SupportConversationsServlet.backgroundTaskRunner = (threadName, task) -> task.run();
  }

  /** What the support attachment store was asked to keep in Etendo (it is faked: no storage in these tests). */
  private final List<Object[]> storedInEtendo = new java.util.ArrayList<>();
  private SupportAttachmentStore.Storer originalStorer;

  @BeforeEach
  void fakeEtendoAttachmentStore() {
    originalStorer = SupportAttachmentStore.storer;
    SupportAttachmentStore.storer = (chatId, orgId, files) -> {
      storedInEtendo.add(new Object[] { chatId, orgId, files });
      return files.size();
    };
  }

  @AfterEach
  void restoreEtendoAttachmentStore() {
    SupportAttachmentStore.storer = originalStorer;
  }

  @AfterEach
  void restoreRealBackgroundTasks() {
    SupportConversationsServlet.backgroundTaskRunner =
        (threadName, task) -> new Thread(task, threadName).start();
  }

  /** ETP-5270 — the pipeline now checks a JWT's role against {@code AD_User_Roles}; this class
   * mocks the DAL per test, so the role lookups are swapped for a fake that finds the role held.
   * Everything else is the production wiring. */
  @BeforeEach
  void useFakeRoleLookups() {
    SupportConversationsServlet.authenticator = new EnvironmentRequestAuthenticator(
        new GoSessionAuthenticator(new GoSessionService(new JdbcGoSessionStore())),
        new TenantEnvironmentLifecycleService(), new DalWarehouseResolver(),
        mock(GoSessionRoleReconciler.class));
  }

  @AfterEach
  void restoreRealRoleLookups() {
    SupportConversationsServlet.authenticator = new EnvironmentRequestAuthenticator();
  }

  private static HttpServletResponse mockResponse(StringWriter capture) throws Exception {
    HttpServletResponse response = mock(HttpServletResponse.class);
    when(response.getWriter()).thenReturn(new PrintWriter(capture));
    return response;
  }

  /** The webhook secret the tests configure; the requests carry it (an empty setting rejects every caller). */
  private static final String TEST_SECRET = "test-internal-secret";

  @BeforeEach
  void configureWebhookSecret() {
    previousWebhookSecret = SupportConversationsServlet.webhookSecret;
    SupportConversationsServlet.webhookSecret = TEST_SECRET;
  }

  @AfterEach
  void restoreWebhookSecret() {
    SupportConversationsServlet.webhookSecret = previousWebhookSecret;
  }

  private String previousWebhookSecret;

  private static HttpServletRequest mockRequestWithBody(String body) throws Exception {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getReader()).thenReturn(new BufferedReader(new StringReader(body == null ? "" : body)));
    when(request.getHeader("X-Internal-Secret")).thenReturn(TEST_SECRET);
    when(request.getHeader("X-Webhook-Secret")).thenReturn(TEST_SECRET);
    return request;
  }

  private static HttpServletRequest authenticatedRequest(String pathInfo, String body) throws Exception {
    HttpServletRequest request = mockRequestWithBody(body);
    when(request.getHeader("Authorization")).thenReturn(VALID_TOKEN);
    when(request.getPathInfo()).thenReturn(pathInfo);
    return request;
  }

  /** Stubs {@link SecureWebServicesUtils#decodeToken(String)} to resolve to {@link #USER_ID}
   * (plus {@link #ROLE_ID}/{@link #CLIENT_ID}/{@link #ORG_ID}, which {@code authenticate()} also
   * reads to switch {@code OBContext} and stamp new conversation rows). */
  private static MockedStatic<SecureWebServicesUtils> mockValidAuth() {
    DecodedJWT jwt = mock(DecodedJWT.class);
    Claim userClaim = mock(Claim.class);
    when(userClaim.asString()).thenReturn(USER_ID);
    when(jwt.getClaim("user")).thenReturn(userClaim);
    Claim roleClaim = mock(Claim.class);
    when(roleClaim.asString()).thenReturn(ROLE_ID);
    when(jwt.getClaim("role")).thenReturn(roleClaim);
    Claim clientClaim = mock(Claim.class);
    when(clientClaim.asString()).thenReturn(CLIENT_ID);
    when(jwt.getClaim("client")).thenReturn(clientClaim);
    Claim orgClaim = mock(Claim.class);
    when(orgClaim.asString()).thenReturn(ORG_ID);
    when(jwt.getClaim("organization")).thenReturn(orgClaim);
    MockedStatic<SecureWebServicesUtils> swsMock = mockStatic(SecureWebServicesUtils.class);
    swsMock.when(() -> SecureWebServicesUtils.decodeToken(anyString())).thenReturn(jwt);
    return swsMock;
  }

  /** Hands {@code conv}/{@code msg} back as the new rows the servlet mints before saving them. */
  private void stubNewRows(SupportConversation conv, SupportMessage msg) {
    if (conv != null) when(store.newConversation()).thenReturn(conv);
    if (msg != null) when(store.newMessage()).thenReturn(msg);
  }

  // The tests that go through the real DalSupportConversationStore (the servlet's default) mock the
  // DAL statics with these helpers; the ones with a stub store use stubNewRows and the store field.
  /** Wires {@code OBDal.getInstance()} to a mock so {@code OBContext.setAdminMode}-wrapped
   * handlers can run; individual tests stub {@code get}/{@code createCriteria} as needed.
   * Callers must keep an open {@code MockedStatic<OBContext>} for the duration of the call
   * under test so the real admin-mode calls become safe no-ops. */
  private static OBDal mockObDal(MockedStatic<OBDal> dalMock) throws Exception {
    OBDal obDal = mock(OBDal.class);
    dalMock.when(OBDal::getInstance).thenReturn(obDal);
    return obDal;
  }

  /** Wires an already-open {@code MockedStatic<SessionHandler>} so the mid-request
   * {@code SessionHandler.getInstance().commitAndStart()} call in {@code handleCreateConversation}
   * becomes a safe no-op. */
  private static MockedStatic<SessionHandler> mockSessionHandler() {
    SessionHandler sessionHandler = mock(SessionHandler.class);
    MockedStatic<SessionHandler> shMock = mockStatic(SessionHandler.class);
    shMock.when(SessionHandler::getInstance).thenReturn(sessionHandler);
    return shMock;
  }

  /** Wires an already-open {@code MockedStatic<OBProvider>} so {@code OBProvider.getInstance().get(...)}
   * hands back the given mock entities — production code calls this to mint new rows before saving
   * them. Callers must open {@code mockStatic(OBProvider.class)} themselves (in the same
   * try-with-resources as the other statics) so it's reliably closed — a helper that opens and
   * returns it is easy to leak across tests since the caller has no compile-time nudge to close it. */
  private static void stubProvider(MockedStatic<OBProvider> providerMock, SupportConversation conv, SupportMessage msg) {
    OBProvider provider = mock(OBProvider.class);
    providerMock.when(OBProvider::getInstance).thenReturn(provider);
    if (conv != null) when(provider.get(SupportConversation.class)).thenReturn(conv);
    if (msg != null) when(provider.get(SupportMessage.class)).thenReturn(msg);
  }

  @SuppressWarnings("unchecked")
  private static <T extends org.openbravo.base.structure.BaseOBObject> void mockCriteria(
      OBDal obDal, Class<T> clazz, List<T> results) {
    OBCriteria<T> crit = mock(OBCriteria.class);
    when(obDal.createCriteria(clazz)).thenReturn(crit);
    when(crit.add(any())).thenReturn(crit);
    when(crit.addOrderBy(anyString(), anyBoolean())).thenReturn(crit);
    when(crit.setMaxResults(anyInt())).thenReturn(crit);
    when(crit.list()).thenReturn(results);
    when(crit.uniqueResult()).thenReturn(results.isEmpty() ? null : results.get(0));
  }

  private static User mockUser(String id) {
    User user = mock(User.class);
    when(user.getId()).thenReturn(id);
    return user;
  }

  /** A conversation mock stubbed the way {@code belongsToUser}/{@code toConvSummaryJson} read it:
   * owned by {@link #USER_ID}, open, unread/rated false. Override specific getters per test. */
  private static SupportConversation mockConversation(String id) {
    SupportConversation conv = mock(SupportConversation.class);
    User user = mockUser(USER_ID);
    when(conv.getId()).thenReturn(id);
    when(conv.getUser()).thenReturn(user);
    when(conv.getStatus()).thenReturn("open");
    when(conv.getSubject()).thenReturn("Need help");
    when(conv.isUnread()).thenReturn(false);
    when(conv.isRated()).thenReturn(false);
    when(conv.getClient()).thenReturn(mock(Client.class));
    when(conv.getOrganization()).thenReturn(mock(Organization.class));
    return conv;
  }

  // -------------------------------------------------------------------------
  // doGet — authentication
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doGet — authentication")
  class DoGetAuth {

    @Test
    @DisplayName("Missing Authorization header returns 401")
    void missingAuthHeader() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = mock(HttpServletRequest.class);

      new SupportConversationsServlet(store).doGet(request, response);

      assertTrue(capture.toString().contains("Missing or invalid Authorization header"));
    }

    @Test
    @DisplayName("Authorization header without Bearer prefix returns 401")
    void nonBearerAuthHeader() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = mock(HttpServletRequest.class);
      when(request.getHeader("Authorization")).thenReturn("Basic abc123");

      new SupportConversationsServlet(store).doGet(request, response);

      assertTrue(capture.toString().contains("Missing or invalid Authorization header"));
    }

    @Test
    @DisplayName("Token that fails to decode returns 401")
    void invalidToken() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = mock(HttpServletRequest.class);
      when(request.getHeader("Authorization")).thenReturn(VALID_TOKEN);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockStatic(SecureWebServicesUtils.class)) {
        swsMock.when(() -> SecureWebServicesUtils.decodeToken(anyString()))
            .thenThrow(new RuntimeException("bad token"));

        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertTrue(capture.toString().contains("Invalid or expired token"));
    }

    @Test
    @DisplayName("Token decoding to a missing user claim returns 401")
    void missingUserClaim() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = mock(HttpServletRequest.class);
      when(request.getHeader("Authorization")).thenReturn(VALID_TOKEN);

      DecodedJWT jwt = mock(DecodedJWT.class);
      Claim claim = mock(Claim.class);
      when(claim.asString()).thenReturn(null);
      when(jwt.getClaim("user")).thenReturn(claim);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockStatic(SecureWebServicesUtils.class)) {
        swsMock.when(() -> SecureWebServicesUtils.decodeToken(anyString())).thenReturn(jwt);

        new SupportConversationsServlet(store).doGet(request, response);
      }

      // ETP-5455: the shared pipeline answers one message for any missing claim (was
      // "Invalid token: missing user claim"); still a 401, only the wording is unified.
      assertTrue(capture.toString().contains("Invalid token: missing required claims"));
    }

    @Test
    @DisplayName("Authenticated request to an unknown GET endpoint returns 404")
    void unknownEndpoint() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/something-else", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertTrue(capture.toString().contains("Unknown endpoint"));
    }

    @Test
    @DisplayName("Null pathInfo is treated as the root path and returns 404")
    void nullPathInfo() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest(null, null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertTrue(capture.toString().contains("Unknown endpoint"));
    }
  }

  // -------------------------------------------------------------------------
  // doGet — /capabilities
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doGet — capabilities")
  class DoGetCapabilities {

    @Test
    @DisplayName("Epic ETP-3504: publishes unifiedSupportCopilot and copilotNativeSupport, each as the core resolves it")
    void publishesBothCapabilities() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/capabilities", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
        mockObDal(dalMock);
        flagsMock.when(() -> SupportFeatureFlags.unifiedSupportCopilot(any(), any())).thenReturn(true);
        flagsMock.when(() -> SupportFeatureFlags.copilotNativeSupport(any(), any())).thenReturn(false);

        new SupportConversationsServlet().doGet(request, response);
      }

      org.codehaus.jettison.json.JSONObject out = new org.codehaus.jettison.json.JSONObject(capture.toString());
      assertEquals(true, out.getBoolean("unifiedSupportCopilot"));
      assertEquals(false, out.getBoolean("copilotNativeSupport"));
      assertEquals(false, out.getBoolean("supportRoadmapTool"), "explicit false when off");
    }

    @Test
    @DisplayName("Epic ETP-3504 (12-14): publishes supportRoadmapTool as the core resolves it")
    void publishesRoadmapToolCapability() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/capabilities", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
        mockObDal(dalMock);
        flagsMock.when(() -> SupportFeatureFlags.unifiedSupportCopilot(any(), any())).thenReturn(true);
        flagsMock.when(() -> SupportFeatureFlags.copilotNativeSupport(any(), any())).thenReturn(true);
        flagsMock.when(() -> SupportFeatureFlags.supportRoadmapTool(any(), any())).thenReturn(true);

        new SupportConversationsServlet().doGet(request, response);
      }

      assertEquals(true, new org.codehaus.jettison.json.JSONObject(capture.toString()).getBoolean("supportRoadmapTool"));
    }

    @Test
    @DisplayName("Epic ETP-3504 (12-14): publishes supportAnswerQuality, supportTurnLogging, supportStrongModel and supportCodeSearch, "
        + "each as the core resolves it, and explicit false when off")
    void publishesTheNewSupportCapabilities() throws Exception {
      for (boolean on : new boolean[] { false, true }) {
        StringWriter capture = new StringWriter();
        HttpServletResponse response = mockResponse(capture);
        HttpServletRequest request = authenticatedRequest("/capabilities", null);

        try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
             MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
             MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
             MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
          mockObDal(dalMock);
          flagsMock.when(() -> SupportFeatureFlags.supportAnswerQuality(any(), any())).thenReturn(on);
          flagsMock.when(() -> SupportFeatureFlags.supportTurnLogging(any(), any())).thenReturn(on);
          flagsMock.when(() -> SupportFeatureFlags.supportStrongModel(any(), any())).thenReturn(on);
          flagsMock.when(() -> SupportFeatureFlags.supportCodeSearch(any(), any())).thenReturn(on);
          flagsMock.when(() -> SupportFeatureFlags.supportUserFeatures(any(), any())).thenReturn(on);
          flagsMock.when(() -> SupportFeatureFlags.supportTicketFollowup(any(), any())).thenReturn(on);
          flagsMock.when(() -> SupportFeatureFlags.supportHumanTurns(any(), any())).thenReturn(on);

          new SupportConversationsServlet().doGet(request, response);
        }

        org.codehaus.jettison.json.JSONObject out = new org.codehaus.jettison.json.JSONObject(capture.toString());
        for (String key : new String[] { "supportAnswerQuality", "supportTurnLogging", "supportStrongModel", "supportCodeSearch",
            "supportUserFeatures", "supportTicketFollowup", "supportHumanTurns" }) {
          assertEquals(on, out.getBoolean(key), key);
        }
      }
    }
  }

  @Nested
  @DisplayName("Ticket follow-up routes")
  class TicketRoutes {

    private String route(boolean post, String path) throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest(path, "{}");
      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
        mockObDal(dalMock);
        SupportConversationsServlet servlet = new SupportConversationsServlet(store);
        if (post) {
          servlet.doPost(request, response);
        } else {
          servlet.doGet(request, response);
        }
        // The gate ran, so the route reached the ticket endpoint.
        flagsMock.verify(() -> SupportFeatureFlags.supportTicketFollowup(any(), any()));
      }
      verify(response).setStatus(404);
      return capture.toString();
    }

    @Test
    @DisplayName("GET /tickets and POST /tickets/{key}/comments reach the endpoint, which answers 404 with the flag off")
    void routes() throws Exception {
      assertTrue(route(false, "/tickets").contains("Unknown endpoint"));
      assertTrue(route(true, "/tickets/EGS-1/comments").contains("Unknown endpoint"));
    }
  }

  // -------------------------------------------------------------------------
  // doGet — /conversations (list)
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doGet — list conversations")
  class DoGetListConversations {

    @Test
    @DisplayName("Returns an empty array when the user has no conversations")
    void emptyList() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {

        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertEquals("{\"conversations\":[]}", capture.toString());
    }

    @Test
    @DisplayName("Returns conversations mapped from the result set")
    void withRows() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.getSubject()).thenReturn("Need help");
        when(conv.getStatus()).thenReturn("open");
        when(conv.isUnread()).thenReturn(true);
        when(conv.isRated()).thenReturn(false);
        when(store.listConversationsOfUser(any())).thenReturn(List.of(conv));

        new SupportConversationsServlet(store).doGet(request, response);
      }

      String out = capture.toString();
      assertTrue(out.contains("conv-1"));
      assertTrue(out.contains("Need help"));
      assertTrue(out.contains("\"unread\":true"));
    }

    @Test
    @DisplayName("Conversation summary includes jiraTicketKey when linked, so the frontend can search by "
        + "the ticket key a customer receives in the JSM notification email")
    void includesJiraTicketKeyWhenLinked() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        SupportConversation conv = mockConversation("conv-2");
        when(conv.getJiraTicketKey()).thenReturn("SUP-321");
        when(store.listConversationsOfUser(any())).thenReturn(List.of(conv));

        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertTrue(capture.toString().contains("\"jiraTicketKey\":\"SUP-321\""));
    }

    @Test
    @DisplayName("Conversation summary includes an empty jiraTicketKey string (never null/omitted) when "
        + "not linked to a Jira ticket")
    void emptyJiraTicketKeyWhenNotLinked() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        SupportConversation conv = mockConversation("conv-3");
        when(store.listConversationsOfUser(any())).thenReturn(List.of(conv));

        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertTrue(capture.toString().contains("\"jiraTicketKey\":\"\""));
    }

    @Test
    @DisplayName("Conversation summary reports assigneeKind \"human\" once escalated to a human "
        + "agent — regression: this field was missing entirely, so the frontend's "
        + "conversation?.assigneeKind === 'human' check always read undefined and the "
        + "\"talk to a human\" bar never hid after a ticket was actually escalated")
    void assigneeKindHumanWhenTakenOver() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        SupportConversation conv = mockConversation("conv-4");
        when(conv.isHumanTakeover()).thenReturn(true);
        when(store.listConversationsOfUser(any())).thenReturn(List.of(conv));

        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertTrue(capture.toString().contains("\"assigneeKind\":\"human\""));
    }

    @Test
    @DisplayName("Conversation summary reports assigneeKind \"ai\" when not under human takeover")
    void assigneeKindAiWhenNotTakenOver() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        SupportConversation conv = mockConversation("conv-5");
        when(conv.isHumanTakeover()).thenReturn(false);
        when(store.listConversationsOfUser(any())).thenReturn(List.of(conv));

        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertTrue(capture.toString().contains("\"assigneeKind\":\"ai\""));
    }

    @Test
    @DisplayName("A DB failure while listing returns 500")
    void dbFailure() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        when(store.findUser(USER_ID)).thenThrow(new RuntimeException("db down"));

        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertTrue(capture.toString().contains("Internal error"));
      verify(store).restoreTenantContext(any());
    }
  }

  // -------------------------------------------------------------------------
  // doGet — /conversations/:id/messages
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doGet — get messages")
  class DoGetMessages {

    @Test
    @DisplayName("Conversation not belonging to the user returns 404")
    void conversationNotFound() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        when(store.findConversation("conv-1")).thenReturn(null);

        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertTrue(capture.toString().contains("Conversation not found"));
    }

    @Test
    @DisplayName("Loads messages, marks conversation as read")
    void loadsMessages() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        SupportConversation conv = mockConversation("conv-1");
        when(store.findConversation("conv-1")).thenReturn(conv);

        SupportMessage msg = mock(SupportMessage.class);
        when(msg.getId()).thenReturn("msg-1");
        when(msg.getSender()).thenReturn("user");
        when(msg.getSenderName()).thenReturn("Tú");
        when(msg.getText()).thenReturn("Hola");
        when(store.listMessages("conv-1")).thenReturn(List.of(msg));

        new SupportConversationsServlet(store).doGet(request, response);

        verify(conv).setUnread(false);
        verify(store).saveConversation(conv);
      }

      String out = capture.toString();
      assertTrue(out.contains("msg-1"));
      assertTrue(out.contains("Hola"));
    }

    @Test
    @DisplayName("Malformed path with wrong segment count is not routed to get-messages (404)")
    void malformedPath() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertTrue(capture.toString().contains("Unknown endpoint"));
    }
  }

  // -------------------------------------------------------------------------
  // doGet — get attachment (new Jira attachment content proxy)
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doGet — get attachment")
  class DoGetAttachment {

    private SupportMessage mockMessageWithAttachments(String attachmentsJson, SupportConversation conv) {
      SupportMessage msg = mock(SupportMessage.class);
      when(msg.getAttachments()).thenReturn(attachmentsJson);
      when(msg.getConversation()).thenReturn(conv);
      return msg;
    }

    private ServletOutputStream mockOutputStream(ByteArrayOutputStream sink) {
      return new ServletOutputStream() {
        @Override
        public void write(int b) {
          sink.write(b);
        }

        @Override
        public boolean isReady() {
          return true;
        }

        @Override
        public void setWriteListener(WriteListener writeListener) {
          // Not needed for this synchronous test double.
        }
      };
    }

    @Test
    @DisplayName("Attachment id present in no message's attachments column: 404, no NPE")
    void attachmentNotFoundAnywhere() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/attachments/does-not-exist", null);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {

        new SupportConversationsServlet(store).doGet(request, response);
      }

      assertTrue(capture.toString().contains("Attachment not found"));
      verify(response).setStatus(HttpServletResponse.SC_NOT_FOUND);
    }

    @Test
    @DisplayName("Attachment owned by a conversation belonging to ANOTHER user is rejected; "
        + "the Jira content-fetch is never attempted")
    void attachmentOwnedByAnotherUserIsRejected() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/attachments/att-1", null);

      SupportConversation otherUsersConv = mock(SupportConversation.class);
      User otherUser = mockUser("someone-else");
      when(otherUsersConv.getUser()).thenReturn(otherUser);
      String attachmentsJson = "[{\"id\":\"att-1\",\"filename\":\"a.png\",\"mimeType\":\"image/png\"}]";
      SupportMessage msg = mockMessageWithAttachments(attachmentsJson, otherUsersConv);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportJiraWebhookHandler> jiraMock = mockStatic(SupportJiraWebhookHandler.class)) {
        when(store.listMessagesMentioningAttachment("att-1")).thenReturn(List.of(msg));

        new SupportConversationsServlet(store).doGet(request, response);

        jiraMock.verify(() -> SupportJiraWebhookHandler.fetchAttachmentContent(anyString()), never());
      }

      assertTrue(capture.toString().contains("Attachment not found"));
      verify(response).setStatus(HttpServletResponse.SC_NOT_FOUND);
    }

    @Test
    @DisplayName("Attachment owned by the requesting user's own conversation streams the correct Content-Type")
    void attachmentOwnedByRequestingUserStreams() throws Exception {
      HttpServletResponse response = mock(HttpServletResponse.class);
      HttpServletRequest request = authenticatedRequest("/attachments/att-1", null);

      SupportConversation ownConv = mock(SupportConversation.class);
      User owningUser = mockUser(USER_ID);
      when(ownConv.getUser()).thenReturn(owningUser);
      String attachmentsJson = "[{\"id\":\"att-1\",\"filename\":\"screenshot.png\",\"mimeType\":\"image/png\"}]";
      SupportMessage msg = mockMessageWithAttachments(attachmentsJson, ownConv);

      byte[] fileBytes = "fake-image-bytes".getBytes(StandardCharsets.UTF_8);
      @SuppressWarnings("unchecked")
      HttpResponse<InputStream> jiraResp = mock(HttpResponse.class);
      when(jiraResp.body()).thenReturn(new ByteArrayInputStream(fileBytes));

      ByteArrayOutputStream sink = new ByteArrayOutputStream();
      when(response.getOutputStream()).thenReturn(mockOutputStream(sink));

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportJiraWebhookHandler> jiraMock = mockStatic(SupportJiraWebhookHandler.class)) {
        when(store.listMessagesMentioningAttachment("att-1")).thenReturn(List.of(msg));
        jiraMock.when(() -> SupportJiraWebhookHandler.fetchAttachmentContent("att-1")).thenReturn(jiraResp);

        new SupportConversationsServlet(store).doGet(request, response);
      }

      verify(response).setContentType("image/png");
      verify(response).setStatus(HttpServletResponse.SC_OK);
      assertEquals("fake-image-bytes", sink.toString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("Jira content-fetch failure (null response) is surfaced as 404, not a 500/NPE")
    void jiraContentFetchFailureIsNotFound() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/attachments/att-1", null);

      SupportConversation ownConv = mock(SupportConversation.class);
      User owningUser = mockUser(USER_ID);
      when(ownConv.getUser()).thenReturn(owningUser);
      String attachmentsJson = "[{\"id\":\"att-1\",\"filename\":\"screenshot.png\",\"mimeType\":\"image/png\"}]";
      SupportMessage msg = mockMessageWithAttachments(attachmentsJson, ownConv);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportJiraWebhookHandler> jiraMock = mockStatic(SupportJiraWebhookHandler.class)) {
        when(store.listMessagesMentioningAttachment("att-1")).thenReturn(List.of(msg));
        jiraMock.when(() -> SupportJiraWebhookHandler.fetchAttachmentContent("att-1")).thenReturn(null);

        new SupportConversationsServlet(store).doGet(request, response);
      }

      verify(response).setStatus(HttpServletResponse.SC_NOT_FOUND);
    }
  }

  // -------------------------------------------------------------------------
  // doPost — authentication (non-internal routes)
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doPost — authentication")
  class DoPostAuth {

    @Test
    @DisplayName("Missing Authorization header on /conversations returns 401")
    void missingAuthHeader() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = mockRequestWithBody("{}");
      when(request.getPathInfo()).thenReturn("/conversations");

      new SupportConversationsServlet(store).doPost(request, response);

      assertTrue(capture.toString().contains("Missing or invalid Authorization header"));
    }

    @Test
    @DisplayName("Null pathInfo on POST falls through to unknown endpoint once authenticated")
    void nullPathInfo() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest(null, "{}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Unknown endpoint"));
    }
  }

  // -------------------------------------------------------------------------
  // doPost — internal / webhook routes (unauthenticated)
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doPost — internal routes")
  class DoPostInternalRoutes {

    @Test
    @DisplayName("/jira-webhook is dispatched without requiring Authorization")
    void jiraWebhookDispatched() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = mockRequestWithBody("");
      when(request.getPathInfo()).thenReturn("/jira-webhook");

      new SupportConversationsServlet(store).doPost(request, response);

      // No issueKey / empty body -> SupportJiraWebhookHandler ignores it, no auth error surfaces.
      assertTrue(capture.toString().contains("ignored"));
    }

    @Test
    @DisplayName("/internal/set-ticket links a conversation to a Jira key")
    void setTicketSuccess() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String body = "{\"conversationId\":\"conv-1\",\"jiraTicketKey\":\"SUP-1\"}";
      HttpServletRequest request = mockRequestWithBody(body);
      when(request.getPathInfo()).thenReturn("/internal/set-ticket");
      SupportConversation conv = mockConversation("conv-1");
      when(store.findConversation("conv-1")).thenReturn(conv);

      new SupportConversationsServlet(store).doPost(request, response);

      verify(conv).setJiraTicketKey("SUP-1");
      verify(store).saveConversation(conv);
      verify(store).restorePreviousMode();

      assertTrue(capture.toString().contains("\"status\":\"ok\""));
    }

    @Test
    @DisplayName("/internal/set-ticket ignores a DIFFERENT key when the conversation is already linked "
        + "to a ticket — regression: a duplicate ticket created for the same conversation (see "
        + "JIRA_TICKET_SYNC_MARKER_FORMAT's javadoc) used to silently repoint the conversation to "
        + "whichever ticket's set-ticket call landed last, orphaning the correct one")
    void setTicketIgnoresConflictingKeyWhenAlreadyLinked() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String body = "{\"conversationId\":\"conv-1\",\"jiraTicketKey\":\"SUP-2\"}";
      HttpServletRequest request = mockRequestWithBody(body);
      when(request.getPathInfo()).thenReturn("/internal/set-ticket");
      SupportConversation conv = mockConversation("conv-1");
      when(conv.getJiraTicketKey()).thenReturn("SUP-1");
      when(store.findConversation("conv-1")).thenReturn(conv);

      new SupportConversationsServlet(store).doPost(request, response);

      verify(store, never()).saveConversation(any());
      verify(conv, never()).setJiraTicketKey(any());

      assertTrue(capture.toString().contains("\"status\":\"ignored_already_linked\""));
      assertTrue(capture.toString().contains("\"existingKey\":\"SUP-1\""));
    }

    @Test
    @DisplayName("/internal/set-ticket accepts the SAME key again as a no-op success")
    void setTicketAcceptsSameKeyAgain() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String body = "{\"conversationId\":\"conv-1\",\"jiraTicketKey\":\"SUP-1\"}";
      HttpServletRequest request = mockRequestWithBody(body);
      when(request.getPathInfo()).thenReturn("/internal/set-ticket");
      SupportConversation conv = mockConversation("conv-1");
      when(conv.getJiraTicketKey()).thenReturn("SUP-1");
      when(store.findConversation("conv-1")).thenReturn(conv);

      new SupportConversationsServlet(store).doPost(request, response);

      assertTrue(capture.toString().contains("\"status\":\"ok\""));
    }

    @Test
    @DisplayName("/internal/set-ticket with missing fields returns 400")
    void setTicketMissingFields() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = mockRequestWithBody("{}");
      when(request.getPathInfo()).thenReturn("/internal/set-ticket");

      new SupportConversationsServlet(store).doPost(request, response);

      assertTrue(capture.toString().contains("conversationId and jiraTicketKey required"));
    }

    @Test
    @DisplayName("/internal/set-ticket for an unknown conversation returns 404")
    void setTicketNotFound() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String body = "{\"conversationId\":\"missing\",\"jiraTicketKey\":\"SUP-1\"}";
      HttpServletRequest request = mockRequestWithBody(body);
      when(request.getPathInfo()).thenReturn("/internal/set-ticket");
      when(store.findConversation("missing")).thenReturn(null);

      new SupportConversationsServlet(store).doPost(request, response);

      assertTrue(capture.toString().contains("Conversation not found"));
    }

    @Test
    @DisplayName("/internal/set-human-takeover marks the conversation")
    void setHumanTakeoverSuccess() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String body = "{\"conversationId\":\"conv-1\"}";
      HttpServletRequest request = mockRequestWithBody(body);
      when(request.getPathInfo()).thenReturn("/internal/set-human-takeover");
      SupportConversation conv = mockConversation("conv-1");
      when(store.findConversation("conv-1")).thenReturn(conv);

      new SupportConversationsServlet(store).doPost(request, response);

      verify(conv).setHumanTakeover(true);
      verify(store).saveConversation(conv);

      assertTrue(capture.toString().contains("\"status\":\"ok\""));
    }

    @Test
    @DisplayName("/internal/set-human-takeover without conversationId returns 400")
    void setHumanTakeoverMissingId() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = mockRequestWithBody("{}");
      when(request.getPathInfo()).thenReturn("/internal/set-human-takeover");

      new SupportConversationsServlet(store).doPost(request, response);

      assertTrue(capture.toString().contains("conversationId required"));
    }

    @Test
    @DisplayName("/internal/reset-human-takeover by conversationId resets the flag")
    void resetHumanTakeoverByConvId() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String body = "{\"conversationId\":\"conv-1\"}";
      HttpServletRequest request = mockRequestWithBody(body);
      when(request.getPathInfo()).thenReturn("/internal/reset-human-takeover");
      SupportConversation conv = mockConversation("conv-1");
      when(store.findConversation("conv-1")).thenReturn(conv);

      new SupportConversationsServlet(store).doPost(request, response);

      verify(conv).setHumanTakeover(false);
      verify(store).saveConversation(conv);

      assertTrue(capture.toString().contains("\"status\":\"ok\""));
    }

    @Test
    @DisplayName("/internal/reset-human-takeover by jiraTicketKey resets the flag")
    void resetHumanTakeoverByJiraKey() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String body = "{\"jiraTicketKey\":\"SUP-9\"}";
      HttpServletRequest request = mockRequestWithBody(body);
      when(request.getPathInfo()).thenReturn("/internal/reset-human-takeover");
      SupportConversation conv = mockConversation("conv-9");
      when(store.listConversationsByJiraKey("SUP-9")).thenReturn(List.of(conv));

      new SupportConversationsServlet(store).doPost(request, response);

      assertTrue(capture.toString().contains("\"status\":\"ok\""));
      verify(conv).setHumanTakeover(false);
      verify(store).saveConversation(conv);
    }

    @Test
    @DisplayName("/internal/reset-human-takeover with no identifiers returns 400")
    void resetHumanTakeoverMissingBoth() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = mockRequestWithBody("{}");
      when(request.getPathInfo()).thenReturn("/internal/reset-human-takeover");

      new SupportConversationsServlet(store).doPost(request, response);

      assertTrue(capture.toString().contains("conversationId or jiraTicketKey required"));
    }

    private int statusOf(String secretConfigured, String header, String path) throws Exception {
      SupportConversationsServlet.webhookSecret = secretConfigured;
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = mockRequestWithBody("{}");
      when(request.getPathInfo()).thenReturn(path);
      when(request.getHeader("X-Internal-Secret")).thenReturn(header);
      when(request.getHeader("X-Webhook-Secret")).thenReturn(header);

      new SupportConversationsServlet(store).doPost(request, response);

      return capture.toString().contains("Invalid secret") ? 401 : 200;
    }

    @Test
    @DisplayName("Webhook secret fails CLOSED: with no secret configured every caller is refused, whatever it sends")
    void noSecretConfiguredFailsClosed() throws Exception {
      for (String path : new String[] { "/internal/set-ticket", "/internal/set-human-takeover",
          "/internal/reset-human-takeover", "/jira-webhook" }) {
        assertEquals(401, statusOf("", "anything-or-nothing", path), path + " with an empty setting");
        assertEquals(401, statusOf("", "", path), path + " with an empty header");
        assertEquals(401, statusOf(null, null, path), path + " with nothing at all");
      }
    }

    @Test
    @DisplayName("Webhook secret configured: a wrong, truncated, longer or missing secret is refused; the right one passes")
    void secretIsChecked() throws Exception {
      for (String path : new String[] { "/internal/set-ticket", "/jira-webhook" }) {
        assertEquals(401, statusOf("s3cret", "wrong!", path));
        assertEquals(401, statusOf("s3cret", "s3cre", path));
        assertEquals(401, statusOf("s3cret", "s3cret-and-more", path));
        assertEquals(401, statusOf("s3cret", null, path));
        assertEquals(200, statusOf("s3cret", "s3cret", path), "the right secret gets past the check");
      }
    }

    @Test
    @DisplayName("secretMatches: constant-time comparison on bytes, empty configured value never matches")
    void secretMatchesUnit() {
      assertTrue(SupportConversationsServlet.secretMatches("abc", "abc"));
      assertFalse(SupportConversationsServlet.secretMatches("abc", "abd"));
      assertFalse(SupportConversationsServlet.secretMatches("abc", null));
      assertFalse(SupportConversationsServlet.secretMatches("", ""));
      assertFalse(SupportConversationsServlet.secretMatches(null, null));
      assertFalse(SupportConversationsServlet.secretMatches("", "x"));
      assertTrue(SupportConversationsServlet.secretMatches("clave-ñ", "clave-ñ"));
    }
  }

  // -------------------------------------------------------------------------
  // doPost — /conversations (create)
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doPost — create conversation")
  class DoPostCreateConversation {

    @Test
    @DisplayName("Missing message field with no attachments returns 400")
    void missingMessage() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", "{}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Message must have text or at least one attachment"));
    }

    @Test
    @DisplayName("Blank message with no attachments returns 400")
    void blankMessage() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", "{\"message\":\"   \"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Message must have text or at least one attachment"));
    }

    @Test
    @DisplayName("Blank message with a valid attachment is accepted (not 400)")
    void blankMessageWithAttachmentIsAccepted() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String body = "{\"message\":\"\",\"attachments\":[{\"mimeType\":\"image/png\",\"name\":\"screenshot.png\","
          + "\"data\":\"Zm9v\"}]}";
      HttpServletRequest request = authenticatedRequest("/conversations", body);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        User authUser = mockUser(USER_ID);
        when(store.findUser(USER_ID)).thenReturn(authUser);
        when(store.findClient(CLIENT_ID)).thenReturn(mock(Client.class));
        when(store.findOrganization(ORG_ID)).thenReturn(mock(Organization.class));

        SupportConversation conv = mockConversation("conv-attach-only");
        when(conv.getLastMessage()).thenReturn("Hola! ¿En qué puedo ayudarte?");
        when(store.findConversation("conv-attach-only")).thenReturn(conv);
        stubNewRows(conv, mock(SupportMessage.class));

        sicMock.when(() -> SupportIntegrationClient.getUserEmail(any(), anyString()))
            .thenReturn("user@example.com");
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(anyString(), anyString(), anyString(), any()))
            .thenReturn("Hola! ¿En qué puedo ayudarte?");

        new SupportConversationsServlet(store).doPost(request, response);
      }

      String out = capture.toString();
      assertTrue(out.contains("conv-attach-only"));
      assertTrue(!out.contains("must have text or at least one attachment"));
    }

    private static final String CHAT = "0123456789ABCDEF0123456789ABCDEF";

    /** Creates a case asking for {@link #CHAT} as its id; returns the id the case ended up with. */
    private String createWithRequestedId(boolean unified, boolean ownsTheCopilotChat) throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations",
          "{\"message\":\"hola\",\"conversationId\":\"" + CHAT + "\"}");
      SupportConversation conv = mockConversation("conv-req");
      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
           MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
           MockedStatic<SessionHandler> shMock = mockSessionHandler();
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class);
           MockedStatic<SupportCopilotTranscript> chatMock = mockStatic(SupportCopilotTranscript.class);
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        flagsMock.when(() -> SupportFeatureFlags.unifiedSupportCopilot(any(), any())).thenReturn(unified);
        chatMock.when(() -> SupportCopilotTranscript.chatBelongsToUser(anyString(), anyString()))
            .thenReturn(ownsTheCopilotChat);
        OBDal obDal = mockObDal(dalMock);
        User authUser = mockUser(USER_ID);
        when(obDal.get(User.class, USER_ID)).thenReturn(authUser);
        when(obDal.get(Client.class, CLIENT_ID)).thenReturn(mock(Client.class));
        when(obDal.get(Organization.class, ORG_ID)).thenReturn(mock(Organization.class));
        when(obDal.get(SupportConversation.class, "conv-req")).thenReturn(conv);
        stubProvider(providerMock, conv, mock(SupportMessage.class));
        mockCriteria(obDal, SupportMessage.class, Collections.emptyList());
        sicMock.when(() -> SupportIntegrationClient.getUserEmail(any(), anyString())).thenReturn("u@example.com");
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(anyString(), anyString(), anyString(), any()))
            .thenReturn("ok");

        new SupportConversationsServlet().doPost(request, response);

        if (unified) {
          chatMock.verify(() -> SupportCopilotTranscript.chatBelongsToUser(CHAT, USER_ID));
        } else {
          chatMock.verifyNoInteractions();
        }
      }
      ArgumentCaptor<String> id = ArgumentCaptor.forClass(String.class);
      verify(conv).setId(id.capture());
      return id.getValue();
    }

    @Test
    @DisplayName("A requested case id is honoured only when it is the user's OWN Copilot chat (etcop_conversation.external_id)")
    void requestedIdOfTheUsersOwnChat() throws Exception {
      assertEquals(CHAT, createWithRequestedId(true, true));
    }

    @Test
    @DisplayName("A requested id that is not a Copilot chat of this user (made up, or somebody else's) gets a fresh id")
    void requestedIdOfSomebodyElsesChatIsIgnored() throws Exception {
      String id = createWithRequestedId(true, false);
      assertTrue(!CHAT.equals(id) && id.matches("[0-9a-f]{32}"), id);
    }

    @Test
    @DisplayName("Unified flag off: the requested id is ignored without even looking at the Copilot chats")
    void requestedIdIgnoredWithTheFlagOff() throws Exception {
      String id = createWithRequestedId(false, true);
      assertTrue(!CHAT.equals(id) && id.matches("[0-9a-f]{32}"), id);
    }

    @Test
    @DisplayName("The user's own outgoing attachment is persisted as {filename, mimeType} "
        + "(no id) and shows up in the returned message list")
    void userMessageAttachmentsArePersisted() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String body = "{\"message\":\"\",\"attachments\":[{\"mimeType\":\"image/png\",\"name\":\"screenshot.png\","
          + "\"data\":\"Zm9v\"}]}";
      HttpServletRequest request = authenticatedRequest("/conversations", body);

      SupportMessage userMsg = mock(SupportMessage.class);
      when(userMsg.getAttachments())
          .thenReturn("[{\"filename\":\"screenshot.png\",\"mimeType\":\"image/png\"}]");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        User authUser = mockUser(USER_ID);
        when(store.findUser(USER_ID)).thenReturn(authUser);
        when(store.findClient(CLIENT_ID)).thenReturn(mock(Client.class));
        when(store.findOrganization(ORG_ID)).thenReturn(mock(Organization.class));

        SupportConversation conv = mockConversation("conv-attach-persist");
        when(conv.getLastMessage()).thenReturn("Hola! ¿En qué puedo ayudarte?");
        when(store.findConversation("conv-attach-persist")).thenReturn(conv);
        stubNewRows(conv, userMsg);
        when(store.listMessages(anyString())).thenReturn(List.of(userMsg));

        sicMock.when(() -> SupportIntegrationClient.getUserEmail(any(), anyString()))
            .thenReturn("user@example.com");
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(anyString(), anyString(), anyString(), any()))
            .thenReturn("Hola! ¿En qué puedo ayudarte?");

        new SupportConversationsServlet(store).doPost(request, response);

        ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
        verify(userMsg).setAttachments(stored.capture());
        // Parsed rather than substring-matched: org.json escapes '/' as '\/' when serializing,
        // so a raw-string check for "image/png" is brittle against that (valid, order-preserving)
        // quoting quirk. Parsing is immune to both escaping and key order.
        JSONArray storedAttachments = new JSONArray(stored.getValue());
        assertEquals(1, storedAttachments.length());
        JSONObject storedAttachment = storedAttachments.getJSONObject(0);
        assertEquals("screenshot.png", storedAttachment.getString("filename"));
        assertEquals("image/png", storedAttachment.getString("mimeType"));
        assertTrue(!storedAttachment.has("id"));
      }

      String out = capture.toString();
      JSONArray outAttachments = new JSONObject(out).getJSONArray(FIELD_MESSAGES_LITERAL)
          .getJSONObject(0).getJSONArray("attachments");
      assertEquals(1, outAttachments.length());
      JSONObject outAttachment = outAttachments.getJSONObject(0);
      assertEquals("screenshot.png", outAttachment.getString("filename"));
      assertEquals("image/png", outAttachment.getString("mimeType"));
    }

    @Test
    @DisplayName("Invalid JSON body returns 400")
    void invalidJsonBody() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", "not json");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Invalid JSON body"));
    }

    @ParameterizedTest
    @ValueSource(strings = { "{\"x\":[", "[[", "{\"a\":[}", "{\"a\":1}#" })
    @DisplayName("A body that breaks the JSON parser returns 400")
    void parserBreakingBody(String body) throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", body);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doPost(request, response);
      }

      verify(response).setStatus(HttpServletResponse.SC_BAD_REQUEST);
      assertTrue(capture.toString().contains("Invalid JSON body"));
    }

    @Test
    @DisplayName("Valid message creates a conversation and stores the AI reply")
    void createsConversation() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", "{\"message\":\"Necesito ayuda\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        User authUser = mockUser(USER_ID);
        when(store.findUser(USER_ID)).thenReturn(authUser);
        when(store.findClient(CLIENT_ID)).thenReturn(mock(Client.class));
        when(store.findOrganization(ORG_ID)).thenReturn(mock(Organization.class));

        SupportConversation conv = mockConversation("conv-new");
        when(conv.getSubject()).thenReturn("Necesito ayuda");
        when(conv.getLastMessage()).thenReturn("Hola! ¿En qué puedo ayudarte?");
        when(store.findConversation("conv-new")).thenReturn(conv);
        stubNewRows(conv, mock(SupportMessage.class));

        sicMock.when(() -> SupportIntegrationClient.getUserEmail(any(), anyString()))
            .thenReturn("user@example.com");
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(anyString(), anyString(), anyString(), any()))
            .thenReturn("Hola! ¿En qué puedo ayudarte?");

        new SupportConversationsServlet(store).doPost(request, response);

        verify(store).enterTenantAdminMode(USER_ID, ROLE_ID, CLIENT_ID, ORG_ID);
        verify(conv).setSubject("Necesito ayuda");
        verify(store).commitAndStart();
      }

      String out = capture.toString();
      assertTrue(out.contains("conv-new"));
      assertTrue(out.contains(FIELD_MESSAGES_LITERAL));
    }

    @Test
    @DisplayName("A null ADK reply falls back to the stub message")
    void adkFailureFallsBackToStub() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", "{\"message\":\"Hola\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        User authUser = mockUser(USER_ID);
        when(store.findUser(USER_ID)).thenReturn(authUser);
        when(store.findClient(CLIENT_ID)).thenReturn(mock(Client.class));
        when(store.findOrganization(ORG_ID)).thenReturn(mock(Organization.class));

        SupportConversation conv = mockConversation("conv-stub");
        when(conv.getLastMessage()).thenReturn(
            "Hola, soy ValerIA. En este momento no puedo conectarme con el servicio de IA. "
                + "Por favor intenta de nuevo en un momento.");
        when(store.findConversation("conv-stub")).thenReturn(conv);
        stubNewRows(conv, mock(SupportMessage.class));

        sicMock.when(() -> SupportIntegrationClient.getUserEmail(any(), anyString())).thenReturn(null);
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(anyString(), anyString(), anyString(), any()))
            .thenReturn(null);

        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("no puedo conectarme"));
    }

    @Test
    @DisplayName("A DB failure while creating a conversation returns 500")
    void dbFailure() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations", "{\"message\":\"Hola\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        when(store.findUser(USER_ID)).thenThrow(new RuntimeException("db down"));

        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Internal error"));
      verify(store).restoreTenantContext(any());
    }
  }

  // -------------------------------------------------------------------------
  // doPost — /conversations/:id/messages (send)
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doPost — send message")
  class DoPostSendMessage {

    @Test
    @DisplayName("Missing text field with no attachments returns 400")
    void missingText() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Message must have text or at least one attachment"));
    }

    @Test
    @DisplayName("Empty text with a valid attachment is accepted (not 400)")
    void emptyTextWithAttachmentIsAccepted() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String body = "{\"text\":\"\",\"attachments\":[{\"mimeType\":\"image/png\",\"name\":\"screenshot.png\","
          + "\"data\":\"Zm9v\"}]}";
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", body);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.isHumanTakeover()).thenReturn(false);
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, mock(SupportMessage.class));

        sicMock.when(() -> SupportIntegrationClient.sendToAdk(
                anyString(), anyString(), anyString(), any(), any(), any()))
            .thenReturn("Claro, veo tu adjunto");

        new SupportConversationsServlet(store).doPost(request, response);
      }

      String out = capture.toString();
      assertTrue(out.contains(FIELD_MESSAGES_LITERAL));
      assertTrue(!out.contains("must have text or at least one attachment"));
    }

    @Test
    @DisplayName("The user's own outgoing attachment on an existing conversation is persisted "
        + "as {filename, mimeType} (no id) and shows up in the returned message list")
    void userMessageAttachmentsArePersisted() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String body = "{\"text\":\"\",\"attachments\":[{\"mimeType\":\"image/png\",\"name\":\"screenshot.png\","
          + "\"data\":\"Zm9v\"}]}";
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", body);

      SupportMessage userMsg = mock(SupportMessage.class);
      when(userMsg.getAttachments())
          .thenReturn("[{\"filename\":\"screenshot.png\",\"mimeType\":\"image/png\"}]");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.isHumanTakeover()).thenReturn(false);
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, userMsg);
        when(store.listMessages(anyString())).thenReturn(List.of(userMsg));

        sicMock.when(() -> SupportIntegrationClient.sendToAdk(
                anyString(), anyString(), anyString(), any(), any(), any()))
            .thenReturn("Claro, veo tu adjunto");

        new SupportConversationsServlet(store).doPost(request, response);

        ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
        verify(userMsg).setAttachments(stored.capture());
        // Parsed rather than substring-matched: org.json escapes '/' as '\/' when serializing,
        // so a raw-string check for "image/png" is brittle against that (valid, order-preserving)
        // quoting quirk. Parsing is immune to both escaping and key order.
        JSONArray storedAttachments = new JSONArray(stored.getValue());
        assertEquals(1, storedAttachments.length());
        JSONObject storedAttachment = storedAttachments.getJSONObject(0);
        assertEquals("screenshot.png", storedAttachment.getString("filename"));
        assertEquals("image/png", storedAttachment.getString("mimeType"));
        assertTrue(!storedAttachment.has("id"));
      }

      String out = capture.toString();
      JSONArray outAttachments = new JSONObject(out).getJSONArray(FIELD_MESSAGES_LITERAL)
          .getJSONObject(0).getJSONArray("attachments");
      assertEquals(1, outAttachments.length());
      JSONObject outAttachment = outAttachments.getJSONObject(0);
      assertEquals("screenshot.png", outAttachment.getString("filename"));
      assertEquals("image/png", outAttachment.getString("mimeType"));
    }

    @Test
    @DisplayName("Conversation not belonging to user returns 404")
    void conversationNotFound() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{\"text\":\"hola\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        when(store.findConversation("conv-1")).thenReturn(null);

        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Conversation not found"));
    }

    @Test
    @DisplayName("Sending to a closed conversation returns 400")
    void closedConversation() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{\"text\":\"hola\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.getStatus()).thenReturn("closed");
        when(store.findConversation("conv-1")).thenReturn(conv);

        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Conversation is closed"));
    }

    @Test
    @DisplayName("Human takeover forwards the message to Jira without an AI reply")
    void humanTakeoverForwardsToJira() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{\"text\":\"hola\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.isHumanTakeover()).thenReturn(true);
        when(conv.getJiraTicketKey()).thenReturn("SUP-5");
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, mock(SupportMessage.class));
        // Live re-check still finds a real human assignee — stays on the forward-to-Jira path.
        sicMock.when(() -> SupportIntegrationClient.getTicketAssignee("SUP-5"))
            .thenReturn(new String[]{"agente@example.com", "Agente Soporte"});

        // backgroundTaskRunner is forced same-thread by forceSynchronousBackgroundTasks(),
        // so this static mock reliably intercepts postJiraComment() instead of a real
        // background thread escaping it and hitting the real Jira API.
        new SupportConversationsServlet(store).doPost(request, response);

        sicMock.verify(() -> SupportIntegrationClient.postJiraComment("SUP-5", "hola", false));
      }

      assertTrue(capture.toString().contains(FIELD_MESSAGES_LITERAL));
    }

    /**
     * A message on a taken-over case whose ticket is still on the bot, with {@code earlier} already in the chat;
     * {@code turnsOn} = support-human-turns. Returns the case, to check whether the takeover was given back.
     */
    private SupportConversation sendWithTicketOnTheBot(boolean turnsOn, List<SupportMessage> earlier)
        throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{\"text\":\"hola\"}");
      SupportConversation conv = mockConversation("conv-1");
      boolean[] takeover = { true };
      when(conv.isHumanTakeover()).thenAnswer(i -> takeover[0]);
      org.mockito.Mockito.doAnswer(i -> {
        takeover[0] = i.getArgument(0);
        return null;
      }).when(conv).setHumanTakeover(anyBoolean());
      when(conv.getJiraTicketKey()).thenReturn("SUP-5");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class);
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        flagsMock.when(() -> SupportFeatureFlags.supportHumanTurns(any(), any())).thenReturn(turnsOn);
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, mock(SupportMessage.class));
        when(store.listMessages("conv-1")).thenReturn(earlier);
        sicMock.when(() -> SupportIntegrationClient.getTicketAssignee("SUP-5"))
            .thenReturn(new String[]{null, "Information Etendo"});
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(
                anyString(), anyString(), anyString(), any(), any(), any()))
            .thenReturn("Claro, contame más");

        new SupportConversationsServlet(store).doPost(request, response);

        boolean kept = takeover[0];
        sicMock.verify(() -> SupportIntegrationClient.postJiraComment("SUP-5", "hola", false),
            org.mockito.Mockito.times(kept ? 1 : 0));
        sicMock.verify(() -> SupportIntegrationClient.sendToAdk(
            anyString(), anyString(), anyString(), any(), any(), any()), org.mockito.Mockito.times(kept ? 0 : 1));
      }
      assertTrue(capture.toString().contains(FIELD_MESSAGES_LITERAL));
      return conv;
    }

    private SupportMessage stored(String sender, String externalId) {
      SupportMessage msg = mock(SupportMessage.class);
      when(msg.getSender()).thenReturn(sender);
      when(msg.getExternalId()).thenReturn(externalId);
      return msg;
    }

    @Test
    @DisplayName("support-human-turns on: a ticket still on the bot does not end the takeover once a person replied "
        + "on it; the message goes to the ticket, not to the AI")
    void personReplyKeepsTheTakeover() throws Exception {
      SupportConversation conv = sendWithTicketOnTheBot(true, List.of(stored("human", "jira:SUP-5:c1")));

      verify(conv, never()).setHumanTakeover(anyBoolean());
    }

    @Test
    @DisplayName("support-human-turns on: with no person's reply on the CURRENT ticket (none at all, the reporter's "
        + "own, or one from the ticket before a reopen, even with a longer key) the bot assignee gives the chat back")
    void noPersonReplyGivesTheChatBack() throws Exception {
      for (List<SupportMessage> earlier : List.of(
          List.<SupportMessage>of(),
          List.of(stored("user", "jira:SUP-5:c1"), stored("system", null), stored("ai", null)),
          List.of(stored("human", "jira:SUP-4:c1"), stored("human", "jira:SUP-50:c1")))) {
        SupportConversation conv = sendWithTicketOnTheBot(true, earlier);

        verify(conv).setHumanTakeover(false);
      }
    }

    @Test
    @DisplayName("support-human-turns off: the bot assignee gives the chat back whoever replied, as before")
    void flagOffGivesTheChatBack() throws Exception {
      SupportConversation conv = sendWithTicketOnTheBot(false, List.of(stored("human", "jira:SUP-5:c1")));

      verify(conv).setHumanTakeover(false);
    }

    /** A message with a file while a person handles the case; {@code nativeOn} = copilot-native-support. */
    private void sendWithFileUnderTakeover(boolean nativeOn, String body) throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", body);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
           MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class);
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        flagsMock.when(() -> SupportFeatureFlags.copilotNativeSupport(any(), any())).thenReturn(nativeOn);
        OBDal obDal = mockObDal(dalMock);
        SupportConversation conv = mockConversation("conv-1");
        when(conv.isHumanTakeover()).thenReturn(true);
        when(conv.getJiraTicketKey()).thenReturn("SUP-5");
        when(obDal.get(SupportConversation.class, "conv-1")).thenReturn(conv);
        stubProvider(providerMock, null, mock(SupportMessage.class));
        mockCriteria(obDal, SupportMessage.class, Collections.emptyList());
        sicMock.when(() -> SupportIntegrationClient.getTicketAssignee("SUP-5"))
            .thenReturn(new String[]{"agente@example.com", "Agente Soporte"});

        new SupportConversationsServlet().doPost(request, response);
      }
      assertTrue(capture.toString().contains(FIELD_MESSAGES_LITERAL));
    }

    @Test
    @DisplayName("F4 (native support on): a file sent while a person handles the case is uploaded to the ticket, not only named in a comment")
    void humanTakeoverUploadsFilesWhenNative() throws Exception {
      SupportJiraEscalationTest.FakeJira jira = new SupportJiraEscalationTest.FakeJira().install();
      SupportJiraEscalationTest.FakeFiles files = new SupportJiraEscalationTest.FakeFiles().install();
      try {
        sendWithFileUnderTakeover(true, "{\"text\":\"aquí va\",\"attachments\":[{\"name\":\"extracto.csv\","
            + "\"mimeType\":\"text/csv\",\"data\":\"" + java.util.Base64.getEncoder().encodeToString(
                "a,b".getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "\"},"
            + "{\"name\":\"x.exe\",\"mimeType\":\"application/x-msdownload\",\"data\":\"TVo=\"}]}");

        assertEquals(1, files.uploads.size());
        assertTrue(files.uploads.get(0).url.endsWith("/rest/api/3/issue/SUP-5/attachments"));
        assertEquals("extracto.csv", files.uploads.get(0).filename);
        assertEquals("text/csv", files.uploads.get(0).mimeType);
      } finally {
        files.uninstall();
        jira.uninstall();
      }
    }

    @Test
    @DisplayName("Files kept in Etendo (native on): a file sent while a person handles the case is stored once as an "
        + "attachment of the case, only the valid ones, with the user's org; Jira failing does not matter")
    void humanTakeoverStoresFilesInEtendo() throws Exception {
      SupportJiraEscalationTest.FakeJira jira = new SupportJiraEscalationTest.FakeJira().install();
      SupportJiraEscalationTest.FakeFiles files = new SupportJiraEscalationTest.FakeFiles().install();
      try {
        files.statusByName.put("extracto.csv", 500);
        sendWithFileUnderTakeover(true, "{\"text\":\"aquí va\",\"attachments\":[{\"name\":\"extracto.csv\","
            + "\"mimeType\":\"text/csv\",\"data\":\"YSxi\"},"
            + "{\"name\":\"x.exe\",\"mimeType\":\"application/x-msdownload\",\"data\":\"TVo=\"}]}");

        assertEquals(1, storedInEtendo.size());
        assertEquals("conv-1", storedInEtendo.get(0)[0]);
        assertEquals(ORG_ID, storedInEtendo.get(0)[1]);
        @SuppressWarnings("unchecked")
        List<SupportJiraAttachments.FileToUpload> stored =
            (List<SupportJiraAttachments.FileToUpload>) storedInEtendo.get(0)[2];
        assertEquals(1, stored.size());
        assertEquals("extracto.csv", stored.get(0).name);
        // The Jira upload was attempted and failed: the storing was independent of it.
        assertEquals(1, files.uploads.size());
      } finally {
        files.uninstall();
        jira.uninstall();
      }
    }

    @Test
    @DisplayName("Files kept in Etendo (native off): nothing is stored, nothing changes")
    void humanTakeoverStoresNothingWhenNotNative() throws Exception {
      SupportJiraEscalationTest.FakeJira jira = new SupportJiraEscalationTest.FakeJira().install();
      SupportJiraEscalationTest.FakeFiles files = new SupportJiraEscalationTest.FakeFiles().install();
      try {
        sendWithFileUnderTakeover(false, "{\"text\":\"aquí va\",\"attachments\":[{\"name\":\"a.csv\","
            + "\"mimeType\":\"text/csv\",\"data\":\"YSxi\"}]}");

        assertTrue(storedInEtendo.isEmpty());
      } finally {
        files.uninstall();
        jira.uninstall();
      }
    }

    @Test
    @DisplayName("Files kept in Etendo: a storage failure never breaks sending the message")
    void humanTakeoverSurvivesStorageFailure() throws Exception {
      SupportJiraEscalationTest.FakeJira jira = new SupportJiraEscalationTest.FakeJira().install();
      SupportJiraEscalationTest.FakeFiles files = new SupportJiraEscalationTest.FakeFiles().install();
      try {
        SupportAttachmentStore.storer = (chatId, orgId, f) -> {
          throw new IllegalStateException("S3 down");
        };
        sendWithFileUnderTakeover(true, "{\"text\":\"aquí va\",\"attachments\":[{\"name\":\"a.csv\","
            + "\"mimeType\":\"text/csv\",\"data\":\"YSxi\"}]}");

        // The message went through and the file still reached the ticket.
        assertEquals(1, files.uploads.size());
      } finally {
        files.uninstall();
        jira.uninstall();
      }
    }

    @Test
    @DisplayName("F4 (native support off): nothing changes, the file is not uploaded from this path")
    void humanTakeoverDoesNotUploadWhenNotNative() throws Exception {
      SupportJiraEscalationTest.FakeJira jira = new SupportJiraEscalationTest.FakeJira().install();
      SupportJiraEscalationTest.FakeFiles files = new SupportJiraEscalationTest.FakeFiles().install();
      try {
        sendWithFileUnderTakeover(false, "{\"text\":\"aquí va\",\"attachments\":[{\"name\":\"a.csv\","
            + "\"mimeType\":\"text/csv\",\"data\":\"YSxi\"}]}");

        assertTrue(files.uploads.isEmpty());
      } finally {
        files.uninstall();
        jira.uninstall();
      }
    }

    @Test
    @DisplayName("Live assignee re-check clears human takeover when the ticket was reassigned "
        + "back to the bot ('Information Etendo') and lets the AI reply normally — regression: "
        + "this used to depend entirely on a Jira Automation webhook that isn't always "
        + "configured/reachable, so the conversation could stay stuck forever")
    void humanTakeoverClearsWhenReassignedBackToBot() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{\"text\":\"hola\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        SupportConversation conv = mockConversation("conv-1");
        // Mockito mocks don't link a setter call to a later getter read — sequential
        // thenReturn simulates that setHumanTakeover(false) below actually took effect: the
        // live re-check's OWN read (1st call) must still see the stale `true` to enter the
        // block at all, then the gate's read right after (2nd call) must see the corrected
        // `false` so it falls through to the normal AI path instead of forwarding to Jira.
        when(conv.isHumanTakeover()).thenReturn(true, false);
        when(conv.getJiraTicketKey()).thenReturn("SUP-5");
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, mock(SupportMessage.class));
        // "Information Etendo" has email visibility set to private — Jira omits emailAddress,
        // displayName is the only signal that survives.
        sicMock.when(() -> SupportIntegrationClient.getTicketAssignee("SUP-5"))
            .thenReturn(new String[]{null, "Information Etendo"});
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(
                anyString(), anyString(), anyString(), any(), any(), any()))
            .thenReturn("Claro, contame más");

        new SupportConversationsServlet(store).doPost(request, response);

        verify(conv).setHumanTakeover(false);
        sicMock.verify(() -> SupportIntegrationClient.postJiraComment(anyString(), anyString(), anyBoolean()), never());
      }

      assertTrue(capture.toString().contains(FIELD_MESSAGES_LITERAL));
    }

    @Test
    @DisplayName("Live assignee re-check SETS human takeover when a support agent reassigns the "
        + "ticket to themselves directly in Jira, bypassing the chat's own \"talk to a human\" "
        + "flow entirely — regression: there was no forward-direction detection at all outside "
        + "that flow, so a manual reassignment left the bot answering normally forever")
    void humanTakeoverSetsWhenManuallyReassignedToARealPersonInJira() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{\"text\":\"hola\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        SupportConversation conv = mockConversation("conv-1");
        // 1st read (the new live re-check) must see the stale `false` to reach the "else"
        // branch; the 2nd read (the original gate, right after setHumanTakeover(true) above
        // it) must see the corrected `true` so it forwards to Jira instead of calling the AI.
        when(conv.isHumanTakeover()).thenReturn(false, true);
        when(conv.getJiraTicketKey()).thenReturn("SUP-5");
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, mock(SupportMessage.class));
        sicMock.when(() -> SupportIntegrationClient.getTicketAssignee("SUP-5"))
            .thenReturn(new String[]{"agente@example.com", "Agente Soporte"});

        new SupportConversationsServlet(store).doPost(request, response);

        verify(conv).setHumanTakeover(true);
        sicMock.verify(() -> SupportIntegrationClient.postJiraComment("SUP-5", "hola", false));
        sicMock.verify(() -> SupportIntegrationClient.sendToAdk(
            anyString(), anyString(), anyString(), any(), any(), any()), never());
      }

      assertTrue(capture.toString().contains(FIELD_MESSAGES_LITERAL));
    }

    @Test
    @DisplayName("Unified flag OFF: send-message passes NO recreate-session action (behaviour as before the flag)")
    void sendMessageWithoutRecreateWhenFlagOff() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{\"text\":\"hola\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
           MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class);
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        flagsMock.when(() -> SupportFeatureFlags.unifiedSupportCopilot(any(), any())).thenReturn(false);
        OBDal obDal = mockObDal(dalMock);
        SupportConversation conv = mockConversation("conv-1");
        when(conv.isHumanTakeover()).thenReturn(false);
        when(obDal.get(SupportConversation.class, "conv-1")).thenReturn(conv);
        stubProvider(providerMock, null, mock(SupportMessage.class));
        mockCriteria(obDal, SupportMessage.class, Collections.emptyList());
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(
                anyString(), anyString(), anyString(), any(), any(), any()))
            .thenReturn("respuesta");

        new SupportConversationsServlet().doPost(request, response);

        sicMock.verify(() -> SupportIntegrationClient.sendToAdk(
            anyString(), eq("conv-1"), anyString(), any(), any(), org.mockito.ArgumentMatchers.isNull()));
      }
    }

    @Test
    @DisplayName("Send-message passes a recreate-session action that re-creates the ADK session")
    void sendMessagePassesRecreateSessionAction() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{\"text\":\"hola\"}");
      ArgumentCaptor<Runnable> recreateCaptor = ArgumentCaptor.forClass(Runnable.class);

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
           MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class);
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        flagsMock.when(() -> SupportFeatureFlags.unifiedSupportCopilot(any(), any())).thenReturn(true);
        OBDal obDal = mockObDal(dalMock);
        SupportConversation conv = mockConversation("conv-1");
        when(conv.isHumanTakeover()).thenReturn(false);
        when(obDal.get(SupportConversation.class, "conv-1")).thenReturn(conv);
        stubProvider(providerMock, null, mock(SupportMessage.class));
        mockCriteria(obDal, SupportMessage.class, Collections.emptyList());
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(
                anyString(), anyString(), anyString(), any(), any(), recreateCaptor.capture()))
            .thenReturn("respuesta");

        new SupportConversationsServlet().doPost(request, response);

        Runnable recreate = recreateCaptor.getValue();
        assertTrue(recreate != null);
        recreate.run();
        sicMock.verify(() -> SupportIntegrationClient.createAdkSession(
            anyString(), eq("conv-1"), anyString(), any(), any(), any(), any()));
      }
    }

    @Test
    @DisplayName("Normal (non-takeover) message gets an AI reply")
    void normalMessageGetsAiReply() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{\"text\":\"hola\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.isHumanTakeover()).thenReturn(false);
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, mock(SupportMessage.class));

        sicMock.when(() -> SupportIntegrationClient.sendToAdk(
                anyString(), anyString(), anyString(), any(), any(), any()))
            .thenReturn("Claro, contame más");

        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains(FIELD_MESSAGES_LITERAL));
    }

    @Test
    @DisplayName("Sending a message right after a reopen (no new ticket linked yet, but a previous one "
        + "recorded) prepends the VALERIA_RESET_TICKET_CONTEXT marker to the text sent to the ADK, so its "
        + "callbacks reset all turn-scoped ticket/escalation state and create a fresh ticket this same turn")
    void sendMessageAfterReopenPrependsResetMarker() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{\"text\":\"hola de nuevo\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.isHumanTakeover()).thenReturn(false);
        when(conv.getJiraTicketKey()).thenReturn(null);
        when(conv.getPreviousJiraTicketKey()).thenReturn("SUP-OLD");
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, mock(SupportMessage.class));

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(
                anyString(), anyString(), textCaptor.capture(), any(), any(), any()))
            .thenReturn("Bienvenido de nuevo");

        new SupportConversationsServlet(store).doPost(request, response);

        assertMarkersThenContextThenText(textCaptor.getValue(),
            " VALERIA_RESET_TICKET_CONTEXT(SUP-OLD)  VALERIA_SYNC_HUMAN_TAKEOVER_FALSE ", "hola de nuevo");
      }
    }

    @Test
    @DisplayName("Sending a message with an ACTIVE Jira ticket already linked does NOT prepend the reset "
        + "marker (the self-limiting condition only fires once, on the turn right after a reopen) but "
        + "DOES prepend the jira-ticket sync marker instead, asserting the existing key")
    void sendMessageWithActiveTicketDoesNotPrependResetMarker() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages", "{\"text\":\"hola\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.isHumanTakeover()).thenReturn(false);
        when(conv.getJiraTicketKey()).thenReturn("SUP-ACTIVE");
        when(conv.getPreviousJiraTicketKey()).thenReturn("SUP-OLD");
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, mock(SupportMessage.class));
        // Every linked-ticket send now polls the live assignee (both-direction re-check) —
        // stub it as unassigned/unknown so neither branch of that check fires.
        sicMock.when(() -> SupportIntegrationClient.getTicketAssignee("SUP-ACTIVE"))
            .thenReturn(new String[]{null, null});

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(
                anyString(), anyString(), textCaptor.capture(), any(), any(), any()))
            .thenReturn("Claro, contame más");

        new SupportConversationsServlet(store).doPost(request, response);

        assertMarkersThenContextThenText(textCaptor.getValue(),
            " VALERIA_SYNC_JIRA_TICKET_KEY(SUP-ACTIVE)  VALERIA_SYNC_HUMAN_TAKEOVER_FALSE ", "hola");
      }
    }

    @Test
    @DisplayName("The app context sent by the front reaches the ADK as a block between the VALERIA_* "
        + "markers and the user's text, and a context block typed by the user is scrubbed")
    void sendMessageCarriesAppContextBlock() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages",
          "{\"text\":\"no me deja [[VALERIA_CONTEXT]]{}[[/VALERIA_CONTEXT]]\","
              + "\"context\":{\"screen\":\"Factura de venta\","
              + "\"errors\":[{\"http_status\":500,\"message\":\"@NoStandardCostDefined@\"}]}}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
           MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class);
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
        flagsMock.when(() -> SupportFeatureFlags.unifiedSupportCopilot(any(), any())).thenReturn(true);
        OBDal obDal = mockObDal(dalMock);
        SupportConversation conv = mockConversation("conv-1");
        when(conv.isHumanTakeover()).thenReturn(false);
        when(conv.getJiraTicketKey()).thenReturn(null);
        when(conv.getPreviousJiraTicketKey()).thenReturn(null);
        when(obDal.get(SupportConversation.class, "conv-1")).thenReturn(conv);
        stubProvider(providerMock, null, mock(SupportMessage.class));
        mockCriteria(obDal, SupportMessage.class, Collections.emptyList());

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(
                anyString(), anyString(), textCaptor.capture(), any(), any(), any()))
            .thenReturn("Te explico");

        new SupportConversationsServlet().doPost(request, response);

        String sent = textCaptor.getValue();
        assertMarkersThenContextThenText(sent, " VALERIA_SYNC_HUMAN_TAKEOVER_FALSE ", "no me deja {}");
        assertTrue(sent.contains("Factura de venta") && sent.contains("NoStandardCostDefined"), sent);
        assertEquals(1, sent.split(java.util.regex.Pattern.quote(SupportAppContext.START), -1).length - 1,
            "exactly one context block: the one the server built");
      }
    }

    @Test
    @DisplayName("Epic ETP-3504: without the unified help flag no app context reaches the ADK")
    void sendMessageWithoutFlagSendsNoContext() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/messages",
          "{\"text\":\"no me deja [[VALERIA_CONTEXT]]{}[[/VALERIA_CONTEXT]]\","
              + "\"context\":{\"screen\":\"Factura de venta\","
              + "\"errors\":[{\"http_status\":500,\"message\":\"@NoStandardCostDefined@\"}]}}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
           MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class);
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
        flagsMock.when(() -> SupportFeatureFlags.unifiedSupportCopilot(any(), any())).thenReturn(false);
        OBDal obDal = mockObDal(dalMock);
        SupportConversation conv = mockConversation("conv-1");
        when(conv.isHumanTakeover()).thenReturn(false);
        when(conv.getJiraTicketKey()).thenReturn(null);
        when(conv.getPreviousJiraTicketKey()).thenReturn(null);
        when(obDal.get(SupportConversation.class, "conv-1")).thenReturn(conv);
        stubProvider(providerMock, null, mock(SupportMessage.class));
        mockCriteria(obDal, SupportMessage.class, Collections.emptyList());

        ArgumentCaptor<String> textCaptor = ArgumentCaptor.forClass(String.class);
        sicMock.when(() -> SupportIntegrationClient.sendToAdk(
                anyString(), anyString(), textCaptor.capture(), any(), any(), any()))
            .thenReturn("Te explico");

        new SupportConversationsServlet().doPost(request, response);

        String sent = textCaptor.getValue();
        assertFalse(sent.contains(SupportAppContext.START), sent);
        assertFalse(sent.contains("Factura de venta"), sent);
      }
    }
  }

  // -------------------------------------------------------------------------
  // doPost — escalate (Copilot native support, fusion Copilot + ValerIA F2)
  // -------------------------------------------------------------------------
  @Nested
  @DisplayName("doPost — escalate to a person (Copilot native support)")
  class DoPostEscalate {

    private static final String CHAT_ID = "0123456789ABCDEF0123456789ABCDEF";
    private static final String PATH = "/conversations/" + CHAT_ID + "/escalate";
    private static final String BODY_PERSON = "{\"reason\":\"No me cuadra el saldo de Acme\","
        + "\"findings\":[\"El saldo de Acme es 0\"],\"context\":{\"screen\":\"Terceros\"}}";

    private SupportJiraEscalationTest.FakeJira jira;
    private SupportJiraEscalationTest.FakeFiles files;

    @BeforeEach
    void installFakeJira() {
      jira = new SupportJiraEscalationTest.FakeJira().install();
      files = new SupportJiraEscalationTest.FakeFiles().install();
    }

    @AfterEach
    void removeFakeJira() {
      files.uninstall();
      jira.uninstall();
    }

    private String attachment(String name, String mime, String content) {
      return "{\"name\":\"" + name + "\",\"mimeType\":\"" + mime + "\",\"data\":\""
          + java.util.Base64.getEncoder().encodeToString(content.getBytes(java.nio.charset.StandardCharsets.UTF_8))
          + "\"}";
    }

    @Test
    @DisplayName("F4: the chat's files are uploaded to the NEW ticket after the escalation; the types that are not allowed "
        + "are skipped and the escalation still succeeds")
    void attachmentsGoToTheNewTicket() throws Exception {
      Run run = new Run();

      run.post("{\"reason\":\"No me cuadra el saldo\",\"attachments\":["
          + attachment("pantallazo.png", "image/png", "PNG") + ","
          + attachment("extracto.xlsx", SupportJiraAttachments.MIME_XLSX, "XLSX") + ","
          + attachment("virus.exe", "application/x-msdownload", "MZ") + "]}");

      verify(run.response).setStatus(200);
      assertEquals("EGS-77", run.json().getString("ticket"));
      assertEquals(2, files.uploads.size());
      assertTrue(files.uploads.get(0).url.endsWith("/rest/api/3/issue/EGS-77/attachments"));
      assertEquals("pantallazo.png", files.uploads.get(0).filename);
      assertEquals("image/png", files.uploads.get(0).mimeType);
      assertEquals("extracto.xlsx", files.uploads.get(1).filename);
      verify(run.created).setHumanTakeover(true);
    }

    @Test
    @DisplayName("Files kept in Etendo: the chat's valid files are stored once for the case with the user's org, "
        + "even when the Jira upload fails; the escalation is committed first")
    void attachmentsAreKeptInEtendoWhateverJiraDoes() throws Exception {
      files.statusByName.put("pantallazo.png", 500);
      Run run = new Run();

      run.post("{\"reason\":\"No me cuadra el saldo\",\"attachments\":["
          + attachment("pantallazo.png", "image/png", "PNG") + ","
          + attachment("virus.exe", "application/x-msdownload", "MZ") + "]}");

      verify(run.response).setStatus(200);
      assertEquals(1, storedInEtendo.size());
      assertEquals(CHAT_ID, storedInEtendo.get(0)[0]);
      assertEquals(ORG_ID, storedInEtendo.get(0)[1]);
      @SuppressWarnings("unchecked")
      List<SupportJiraAttachments.FileToUpload> stored =
          (List<SupportJiraAttachments.FileToUpload>) storedInEtendo.get(0)[2];
      assertEquals(1, stored.size());
      assertEquals("pantallazo.png", stored.get(0).name);
      // Committed at least twice: the case right after the ticket, then the stored files.
      verify(run.sessionHandler, org.mockito.Mockito.atLeast(3)).commitAndStart();
    }

    @Test
    @DisplayName("Files kept in Etendo: a storage failure keeps the escalation and the Jira upload; no files stores nothing")
    void storageFailureKeepsTheEscalation() throws Exception {
      SupportAttachmentStore.storer = (chatId, orgId, f) -> {
        throw new IllegalStateException("S3 down");
      };
      Run run = new Run();

      run.post("{\"reason\":\"x\",\"attachments\":[" + attachment("a.pdf", "application/pdf", "P") + "]}");

      verify(run.response).setStatus(200);
      assertEquals("EGS-77", run.json().getString("ticket"));
      verify(run.created).setHumanTakeover(true);
      assertEquals(1, files.uploads.size());

      storedInEtendo.clear();
      SupportAttachmentStore.storer = originalStorer;
      new Run().post(BODY_PERSON);
      assertTrue(storedInEtendo.isEmpty());
    }

    @Test
    @DisplayName("Files kept in Etendo (native off): the endpoint does not exist, nothing is stored")
    void nothingStoredWhenNativeOff() throws Exception {
      Run run = new Run();
      run.flagOn = false;

      run.post("{\"reason\":\"x\",\"attachments\":[" + attachment("a.pdf", "application/pdf", "P") + "]}");

      verify(run.response).setStatus(404);
      assertTrue(storedInEtendo.isEmpty());
    }

    @Test
    @DisplayName("Files kept in Etendo: a case already escalated stores the new files for ITS record")
    void alreadyEscalatedCaseStoresNewFiles() throws Exception {
      Run run = new Run();
      run.existing = openCase("EGS-5", true, "open");

      run.post("{\"reason\":\"x\",\"attachments\":[" + attachment("a.txt", "text/plain", "hola") + "]}");

      verify(run.response).setStatus(200);
      assertEquals(1, storedInEtendo.size());
      assertEquals(CHAT_ID, storedInEtendo.get(0)[0]);
    }

    @Test
    @DisplayName("F4: a failing upload never fails the escalation; with no attachments nothing is uploaded")
    void attachmentFailureKeepsTheEscalation() throws Exception {
      files.statusByName.put("a.pdf", 500);
      Run run = new Run();

      run.post("{\"reason\":\"x\",\"attachments\":[" + attachment("a.pdf", "application/pdf", "P") + "]}");

      verify(run.response).setStatus(200);
      verify(run.created).setHumanTakeover(true);
      assertEquals(1, files.uploads.size());

      files.uploads.clear();
      new Run().post(BODY_PERSON);
      assertTrue(files.uploads.isEmpty());
    }

    @Test
    @DisplayName("F4: a case already escalated uploads the new files to ITS ticket and answers alreadyEscalated, no new ticket")
    void attachmentsOnAnAlreadyEscalatedCase() throws Exception {
      Run run = new Run();
      run.existing = openCase("EGS-5", true, "open");

      run.post("{\"reason\":\"x\",\"attachments\":[" + attachment("a.txt", "text/plain", "hola") + "]}");

      verify(run.response).setStatus(200);
      assertEquals(true, run.json().getBoolean("alreadyEscalated"));
      assertTrue(jira.calls.stream().noneMatch(c -> c.url.endsWith("/rest/servicedeskapi/request")));
      assertEquals(1, files.uploads.size());
      assertTrue(files.uploads.get(0).url.endsWith("/issue/EGS-5/attachments"));
    }

    @Test
    @DisplayName("support-human-turns on: a suggestion or a bug from a taken-over chat gets its own new ticket, the case "
        + "(ticket, takeover) is left alone")
    void reportFromATakenOverChatGetsItsOwnTicket() throws Exception {
      for (String kind : new String[] { "suggestion", "bug" }) {
        jira.calls.clear();
        Run run = new Run();
        run.roadmapFlag = true;
        run.humanTurnsFlag = true;
        run.existing = openCase("EGS-5", true, "open");

        run.post("{\"reason\":\"Otra cosa\",\"kind\":\"" + kind + "\"}");

        verify(run.response).setStatus(200);
        assertEquals("EGS-77", run.json().getString("ticket"), kind);
        assertEquals(false, run.json().getBoolean("alreadyEscalated"), kind);
        verify(run.existing, never()).setJiraTicketKey(any());
        verify(run.existing, never()).setHumanTakeover(anyBoolean());
      }
    }

    @Test
    @DisplayName("support-human-turns: asking for a person with one already there still answers alreadyEscalated; "
        + "with the flag off so does a report, as before")
    void alreadyEscalatedFromATakenOverChat() throws Exception {
      for (String[] c : new String[][] { { "on", "person" }, { "off", "suggestion" }, { "off", "bug" } }) {
        jira.calls.clear();
        Run run = new Run();
        run.roadmapFlag = true;
        run.humanTurnsFlag = "on".equals(c[0]);
        run.existing = openCase("EGS-5", true, "open");

        run.post("{\"reason\":\"x\",\"kind\":\"" + c[1] + "\"}");

        verify(run.response).setStatus(200);
        assertEquals("EGS-5", run.json().getString("ticket"), c[1]);
        assertEquals(true, run.json().getBoolean("alreadyEscalated"), c[1]);
        assertTrue(jira.calls.stream().noneMatch(call -> call.url.endsWith("/rest/servicedeskapi/request")), c[1]);
      }
    }

    /** Everything the handler touches, wired: flag, auth, DAL, entity factory, email, transcript. */
    private class Run {
      final StringWriter capture = new StringWriter();
      HttpServletResponse response;
      boolean flagOn = true;
      SupportConversation existing;
      SupportConversation created = mockConversation(CHAT_ID);
      OBDal dal;
      /** The message the background job adds to the chat. */
      final SupportMessage message = mock(SupportMessage.class);
      /** Runs after the request, still inside the static mocks (the background job). */
      Runnable drain = () -> { };
      /** When the chat's newest assistant reply was saved (null: none). */
      java.util.Date replyTime;
      List<String> transcript = List.of("Cliente: hola", "Asistente: dime");
      String email = "ana@cliente.test";
      String path = PATH;
      final SessionHandler sessionHandler = mock(SessionHandler.class);
      /** What {@code OBDal.get(Copilot chat)} knows: stubbed per test. */
      boolean unifiedFlag = false;
      boolean roadmapFlag = false;
      boolean verifyFlag = false;
      boolean humanTurnsFlag = false;
      long contentLength = 0;

      Run() throws Exception {
        response = mockResponse(capture);
        when(created.isHumanTakeover()).thenReturn(false);
      }

      void post(String body) throws Exception {
        HttpServletRequest request = authenticatedRequest(path, body);
        when(request.getContentLengthLong()).thenReturn(contentLength);
        try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
             MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
             MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
             MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
             MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class);
             MockedStatic<SupportCopilotTranscript> trMock = mockStatic(SupportCopilotTranscript.class);
             MockedStatic<SessionHandler> shMock = mockStatic(SessionHandler.class);
             MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
          shMock.when(SessionHandler::getInstance).thenReturn(sessionHandler);
          flagsMock.when(() -> SupportFeatureFlags.copilotNativeSupport(any(), any())).thenReturn(flagOn);
          flagsMock.when(() -> SupportFeatureFlags.unifiedSupportCopilot(any(), any())).thenReturn(unifiedFlag);
          flagsMock.when(() -> SupportFeatureFlags.supportRoadmapTool(any(), any())).thenReturn(roadmapFlag);
          flagsMock.when(() -> SupportFeatureFlags.supportJiraCreateVerify(any(), any())).thenReturn(verifyFlag);
          flagsMock.when(() -> SupportFeatureFlags.supportHumanTurns(any(), any())).thenReturn(humanTurnsFlag);
          OBDal obDal = mockObDal(dalMock);
          dal = obDal;
          User authUser = mockUser(USER_ID);
          Client authClient = mock(Client.class);
          Organization authOrg = mock(Organization.class);
          when(obDal.get(User.class, USER_ID)).thenReturn(authUser);
          when(obDal.get(Client.class, CLIENT_ID)).thenReturn(authClient);
          when(obDal.get(Organization.class, ORG_ID)).thenReturn(authOrg);
          when(obDal.get(SupportConversation.class, CHAT_ID)).thenReturn(existing);
          stubProvider(providerMock, created, message);
          sicMock.when(() -> SupportIntegrationClient.getUserEmail(any(), anyString())).thenReturn(email);
          trMock.when(() -> SupportCopilotTranscript.read(anyString(), anyString())).thenReturn(transcript);
          trMock.when(() -> SupportCopilotTranscript.lastAssistantTime(anyString())).thenReturn(replyTime);
          new SupportConversationsServlet().doPost(request, response);
          drain.run();
        }
      }

      JSONObject json() throws Exception {
        return new JSONObject(capture.toString());
      }
    }

    private SupportConversation openCase(String key, boolean takeover, String status) {
      SupportConversation conv = mockConversation(CHAT_ID);
      when(conv.getJiraTicketKey()).thenReturn(key);
      when(conv.isHumanTakeover()).thenReturn(takeover);
      when(conv.getStatus()).thenReturn(status);
      return conv;
    }

    /** A case whose ticket key getter follows its setter, as the real entity does. */
    private SupportConversation trackedCase(String key, String status) {
      SupportConversation conv = openCase(key, false, status);
      String[] current = { key };
      when(conv.getJiraTicketKey()).thenAnswer(i -> current[0]);
      org.mockito.Mockito.doAnswer(i -> {
        current[0] = i.getArgument(0);
        return null;
      }).when(conv).setJiraTicketKey(any());
      return conv;
    }

    /** The Jira transport with a hook: sees every call before the fake answers it. */
    private SupportJiraEscalation.Transport hook(java.util.function.Consumer<String> onUrl, long createDelayMs) {
      SupportJiraEscalation.Transport fake = SupportJiraEscalation.transport;
      return (method, url, body, experimental, timeout) -> {
        onUrl.accept(url);
        if (createDelayMs > 0 && url.endsWith("/rest/servicedeskapi/request")) {
          try {
            Thread.sleep(createDelayMs);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
        return fake.exec(method, url, body, experimental, timeout);
      };
    }

    @Test
    @DisplayName("Webhook race: the ticket key and the takeover are saved AND committed right after the ticket is created, "
        + "before the comments, the transition and the assignment (Jira's webhook must find the case)")
    void ticketLinkedAndCommittedBeforeTheRestOfTheSteps() throws Exception {
      System.setProperty("support.jira.escalation.assignee", "712020:agent");
      Run run = new Run();
      List<String> seen = new java.util.ArrayList<>();
      SupportJiraEscalation.Transport original = SupportJiraEscalation.transport;
      SupportJiraEscalation.transport = hook(url -> {
        if (url.contains("/comment") || url.contains("/transitions") || url.contains("/assignee")) {
          boolean keySet = !org.mockito.Mockito.mockingDetails(run.created).getInvocations().stream()
              .filter(i -> i.getMethod().getName().equals("setJiraTicketKey")).toList().isEmpty();
          boolean takeover = !org.mockito.Mockito.mockingDetails(run.created).getInvocations().stream()
              .filter(i -> i.getMethod().getName().equals("setHumanTakeover")).toList().isEmpty();
          long commits = org.mockito.Mockito.mockingDetails(run.sessionHandler).getInvocations().stream()
              .filter(i -> i.getMethod().getName().equals("commitAndStart")).count();
          seen.add((keySet && takeover && commits >= 1 ? "OK " : "TOO-EARLY ") + url);
        }
      }, 0);
      try {
        run.post(BODY_PERSON);
      } finally {
        SupportJiraEscalation.transport = original;
      }

      verify(run.response).setStatus(200);
      assertTrue(seen.size() >= 3, "comments, transition and assignment were made: " + seen);
      for (String line : seen) {
        assertTrue(line.startsWith("OK "), line);
      }
      verify(run.created).setJiraTicketKey("EGS-77");
      verify(run.sessionHandler, org.mockito.Mockito.atLeast(2)).commitAndStart();
    }

    @Test
    @DisplayName("Concurrency: two parallel escalations of the same chat open ONE ticket; the second answers alreadyEscalated")
    void parallelEscalationsOpenOneTicket() throws Exception {
      // A shared, stateful case, like the database row both requests see.
      java.util.concurrent.atomic.AtomicReference<String> key = new java.util.concurrent.atomic.AtomicReference<>();
      java.util.concurrent.atomic.AtomicBoolean takeover = new java.util.concurrent.atomic.AtomicBoolean(false);
      SupportConversation shared = mockConversation(CHAT_ID);
      when(shared.getJiraTicketKey()).thenAnswer(i -> key.get());
      when(shared.isHumanTakeover()).thenAnswer(i -> takeover.get());
      org.mockito.Mockito.doAnswer(i -> {
        key.set(i.getArgument(0));
        return null;
      }).when(shared).setJiraTicketKey(anyString());
      org.mockito.Mockito.doAnswer(i -> {
        takeover.set(i.getArgument(0));
        return null;
      }).when(shared).setHumanTakeover(anyBoolean());

      SupportJiraEscalation.Transport original = SupportJiraEscalation.transport;
      SupportJiraEscalation.transport = hook(url -> { }, 400);  // the create is slow: the race window
      java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
      try {
        List<Run> runs = new java.util.ArrayList<>();
        List<java.util.concurrent.Future<?>> done = new java.util.ArrayList<>();
        java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
        for (int i = 0; i < 2; i++) {
          Run run = new Run();
          run.existing = shared;
          runs.add(run);
          done.add(pool.submit(() -> {
            start.await();
            run.post(BODY_PERSON);
            return null;
          }));
        }
        start.countDown();
        for (java.util.concurrent.Future<?> f : done) {
          f.get(30, java.util.concurrent.TimeUnit.SECONDS);
        }

        assertEquals(1, jira.to("/rest/servicedeskapi/request").size(), "ONE ticket for the chat");
        int already = 0;
        for (Run run : runs) {
          verify(run.response).setStatus(200);
          assertEquals("EGS-77", run.json().getString("ticket"));
          if (run.json().getBoolean("alreadyEscalated")) {
            already++;
          }
        }
        assertEquals(1, already, "exactly one of the two answers alreadyEscalated");
      } finally {
        SupportJiraEscalation.transport = original;
        pool.shutdownNow();
      }
    }

    @Test
    @DisplayName("Concurrency: if the chat's lock stays taken past the wait, the request gets 409 escalation_in_progress "
        + "and no ticket is opened")
    void lockTimeoutIs409() throws Exception {
      long previousWait = SupportConversationsServlet.escalationLockWaitMs;
      SupportConversationsServlet.escalationLockWaitMs = 100;
      java.util.concurrent.locks.ReentrantLock lock = SupportConversationsServlet.escalationLock(CHAT_ID);
      java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
      java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
      Thread holder = new Thread(() -> {
        lock.lock();
        held.countDown();
        try {
          release.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        } finally {
          lock.unlock();
        }
      });
      holder.start();
      held.await();
      try {
        Run run = new Run();
        run.post(BODY_PERSON);

        verify(run.response).setStatus(409);
        assertEquals("escalation_in_progress", run.json().getString("error"));
        assertTrue(jira.calls.isEmpty());
      } finally {
        release.countDown();
        holder.join();
        SupportConversationsServlet.escalationLockWaitMs = previousWait;
      }
    }

    @Test
    @DisplayName("Body size: an escalation announcing more than 30 MB is a 413 before anything is read or asked of Jira")
    void escalationBodyTooLarge() throws Exception {
      Run run = new Run();
      run.contentLength = SupportConversationsServlet.MAX_BODY_CHARS_WITH_FILES + 1L;

      run.post(BODY_PERSON);

      verify(run.response).setStatus(413);
      assertTrue(jira.calls.isEmpty());
    }

    @Test
    @DisplayName("Findings are labelled as reported by the assistant, unverified, in the Jira description and the internal note")
    void findingsAreLabelledAsUnverified() throws Exception {
      Run run = new Run();

      run.post(BODY_PERSON);

      verify(run.response).setStatus(200);
      String description = new org.codehaus.jettison.json.JSONObject(jira.calls.get(0).body)
          .getJSONObject("requestFieldValues").getString("description");
      assertTrue(description.contains("sin verificar"), description);
      assertTrue(!description.contains("Comprobado"), description);
      String note = jira.to("/comment").stream().map(c -> c.body).filter(b -> b.contains("sin verificar"))
          .findFirst().orElse("");
      assertTrue(note.contains("El saldo de Acme es 0"), "the finding is still in the note");
      assertTrue(!note.contains("Comprobado en los datos"), note);
    }

    @Test
    @DisplayName("Flag off: 404 as if the endpoint did not exist, and not a single Jira call")
    void flagOff() throws Exception {
      Run run = new Run();
      run.flagOn = false;

      run.post(BODY_PERSON);

      verify(run.response).setStatus(404);
      assertTrue(jira.calls.isEmpty());
      verify(run.created, never()).setHumanTakeover(true);
    }

    @Test
    @DisplayName("Bad requests: a chat id that is not 32 hex, no reason, an unknown kind — 400")
    void badRequests() throws Exception {
      Run badId = new Run();
      badId.path = "/conversations/not-a-chat-id/escalate";
      badId.post(BODY_PERSON);
      verify(badId.response).setStatus(400);

      Run run = new Run();
      run.post("{\"reason\":\"x\"}");
      verify(run.response).setStatus(200);

      Run noReason = new Run();
      noReason.post("{\"kind\":\"person\"}");
      verify(noReason.response).setStatus(400);
      assertTrue(noReason.capture.toString().contains("reason"));

      Run blank = new Run();
      blank.post("{\"reason\":\"   \"}");
      verify(blank.response).setStatus(400);

      Run badKind = new Run();
      badKind.post("{\"reason\":\"x\",\"kind\":\"admin\"}");
      verify(badKind.response).setStatus(400);

      assertEquals(1, jira.to("/rest/servicedeskapi/request").size(), "only the valid one created a ticket");
    }

    @Test
    @DisplayName("A case that belongs to somebody else is a 404, never touched")
    void notOwner() throws Exception {
      Run run = new Run();
      run.existing = mockConversation(CHAT_ID);
      User other = mockUser("someone-else");
      when(run.existing.getUser()).thenReturn(other);

      run.post(BODY_PERSON);

      verify(run.response).setStatus(404);
      assertTrue(jira.calls.isEmpty());
      verify(run.existing, never()).setHumanTakeover(true);
    }

    @Test
    @DisplayName("Idempotent: ticket + human takeover + open answers 200 {ticket, alreadyEscalated:true}, no Jira call")
    void alreadyEscalated() throws Exception {
      Run run = new Run();
      run.existing = openCase("EGS-5", true, "open");

      run.post(BODY_PERSON);

      verify(run.response).setStatus(200);
      JSONObject out = run.json();
      assertEquals("EGS-5", out.getString("ticket"));
      assertEquals(true, out.getBoolean("alreadyEscalated"));
      assertTrue(jira.calls.isEmpty());
      verify(run.existing, never()).setJiraTicketKey(anyString());
    }

    @Test
    @DisplayName("system_failure without a real error in the context: 400 {error:not_a_system_failure}, no ticket")
    void systemFailureGuardRefuses() throws Exception {
      Run run = new Run();
      run.post("{\"reason\":\"x\",\"kind\":\"system_failure\",\"context\":{\"errors\":["
          + "{\"http_status\":500,\"message\":\"@NoOrderDocType@\"}]}}");

      verify(run.response).setStatus(400);
      assertEquals("not_a_system_failure", run.json().getString("error"));
      assertTrue(jira.calls.isEmpty());
      verify(run.created, never()).setHumanTakeover(true);

      Run noContext = new Run();
      noContext.post("{\"reason\":\"x\",\"kind\":\"system_failure\"}");
      verify(noContext.response).setStatus(400);
      assertEquals("not_a_system_failure", noContext.json().getString("error"));
    }

    @Test
    @DisplayName("system_failure with a real error is accepted and opens a Bug request")
    void systemFailureGuardAllows() throws Exception {
      Run run = new Run();
      run.post("{\"reason\":\"Se rompe al guardar\",\"kind\":\"system_failure\",\"context\":{\"errors\":["
          + "{\"http_status\":500,\"message\":\"NullPointerException en X\",\"request_id\":\"r-1\"}]}}");

      verify(run.response).setStatus(200);
      assertEquals("248", new org.codehaus.jettison.json.JSONObject(jira.calls.get(0).body)
          .getString("requestTypeId"));
    }

    @Test
    @DisplayName("Roadmap tool flag off: suggestion and bug are unknown kinds (400, no ticket), as before")
    void userKindsRefusedWithoutTheRoadmapFlag() throws Exception {
      for (String kind : new String[] { "suggestion", "bug" }) {
        Run run = new Run();
        run.post("{\"reason\":\"Que admita ARS\",\"kind\":\"" + kind + "\"}");
        verify(run.response).setStatus(400);
        assertEquals("Field kind must be \"person\" or \"system_failure\"",
            run.json().getJSONObject("error").getString("message"));
      }
      assertTrue(jira.to("/rest/servicedeskapi/request").isEmpty());
    }

    @Test
    @DisplayName("Roadmap tool flag on: a suggestion opens a support-type ticket and keeps the case with the agent (no human takeover), "
        + "even with no error in the context, and without any ticket-on-escalation-only flag (that one only governs ValerIA)")
    void suggestionOpensASupportTicket() throws Exception {
      Run run = new Run();
      run.roadmapFlag = true;

      run.post("{\"reason\":\"Que las cuentas financieras admitan ARS\",\"kind\":\"suggestion\"}");

      verify(run.response).setStatus(200);
      assertEquals("EGS-77", run.json().getString("ticket"));
      assertEquals(false, run.json().getBoolean("alreadyEscalated"));
      org.codehaus.jettison.json.JSONObject created = new org.codehaus.jettison.json.JSONObject(jira.calls.get(0).body);
      assertEquals("247", created.getString("requestTypeId"));
      assertTrue(created.getJSONObject("requestFieldValues").getString("summary").startsWith("[Sugerencia de producto]"));
      // An idea is a ticket, not a hand-off: the case follows it (so Jira's comments and closure reach the chat)
      // but there is no takeover, and the ticket is not moved to "Work in progress" nor assigned, so nothing
      // can read it as a person handling the chat.
      verify(run.created).setJiraTicketKey("EGS-77");
      verify(run.created, never()).setHumanTakeover(true);
      assertTrue(jira.to("/transitions").isEmpty());
      assertTrue(jira.to("/assignee").isEmpty());
    }

    @Test
    @DisplayName("Roadmap tool flag on: a bug the user reports opens a Bug-type ticket with no error in the context (system_failure "
        + "would be refused here)")
    void userReportedBugOpensABugTicket() throws Exception {
      Run run = new Run();
      run.roadmapFlag = true;

      run.post("{\"reason\":\"El asistente se contradice\",\"kind\":\"bug\"}");

      verify(run.response).setStatus(200);
      org.codehaus.jettison.json.JSONObject created = new org.codehaus.jettison.json.JSONObject(jira.calls.get(0).body);
      assertEquals("248", created.getString("requestTypeId"));
      assertTrue(created.getJSONObject("requestFieldValues").getString("summary")
          .startsWith("[Fallo reportado por el usuario]"));
      verify(run.created).setJiraTicketKey("EGS-77");
      verify(run.created, never()).setHumanTakeover(true);
      assertTrue(jira.to("/transitions").isEmpty());
      assertTrue(jira.to("/assignee").isEmpty());

      Run failure = new Run();
      failure.roadmapFlag = true;
      failure.post("{\"reason\":\"x\",\"kind\":\"system_failure\"}");
      verify(failure.response).setStatus(400);
      assertEquals("not_a_system_failure", failure.json().getString("error"));
    }

    @Test
    @DisplayName("A suggestion or a bug on a case that already has a ticket never reuses it: it gets its own new ticket and the case "
        + "(ticket, takeover) is left alone")
    void suggestionOnACaseWithoutTakeoverStaysWithTheAgent() throws Exception {
      Run run = new Run();
      run.roadmapFlag = true;
      run.existing = openCase("EGS-5", false, "open");

      run.post("{\"reason\":\"Otra idea\",\"kind\":\"suggestion\"}");

      verify(run.response).setStatus(200);
      assertEquals("EGS-77", run.json().getString("ticket"));
      assertEquals(1, jira.to("/rest/servicedeskapi/request").size(), "its own ticket");
      verify(run.existing, never()).setJiraTicketKey(anyString());
      verify(run.existing, never()).setHumanTakeover(anyBoolean());
      assertTrue(jira.to("/issueLink").isEmpty(), "not linked to the case's ticket either");

      Run bug = new Run();
      bug.roadmapFlag = true;
      bug.existing = openCase("EGS-5", false, "open");
      bug.post("{\"reason\":\"Se contradice\",\"kind\":\"bug\"}");
      verify(bug.response).setStatus(200);
      assertEquals("EGS-77", bug.json().getString("ticket"));
      assertEquals(2, jira.to("/rest/servicedeskapi/request").size(), "the bug is another ticket");
      verify(bug.existing, never()).setJiraTicketKey(anyString());
    }


    @Test
    @DisplayName("A suggestion on a chat whose case has no ticket yet links the ticket and the reporter to that case, "
        + "keeps it open and does NOT hand it to a person (the Jira webhook finds the chat by that key)")
    void suggestionLinksTheCaseWithoutTakeover() throws Exception {
      Run run = new Run();
      run.roadmapFlag = true;
      run.existing = trackedCase(null, "open");

      run.post("{\"reason\":\"Otra idea\",\"kind\":\"suggestion\"}");

      verify(run.response).setStatus(200);
      verify(run.existing).setJiraTicketKey("EGS-77");
      verify(run.existing).setJiraReporterAccountId("acc-reporter");
      verify(run.existing, never()).setHumanTakeover(anyBoolean());
      verify(run.existing, never()).setStatus(anyString());
      assertTrue(jira.to("/transitions").isEmpty() && jira.to("/assignee").isEmpty());
    }

    @Test
    @DisplayName("A suggestion on a closed case without ticket reopens it for the new ticket (so the comments show up)")
    void suggestionReopensAClosedCaseWithoutTicket() throws Exception {
      Run run = new Run();
      run.roadmapFlag = true;
      run.existing = openCase(null, false, "closed");

      run.post("{\"reason\":\"Otra idea\",\"kind\":\"suggestion\"}");

      verify(run.existing).setStatus("open");
      verify(run.existing).setJiraTicketKey("EGS-77");
    }

    @Test
    @DisplayName("Flag on (async): the job links a suggestion's ticket to the chat's EXISTING case (key + reporter), "
        + "no takeover, and the notice still goes to the chat")
    void asyncSuggestionLinksTheExistingCase() throws Exception {
      Run run = verified();
      run.existing = trackedCase(null, "open");

      postAndRunJobs(run, IDEA, false);

      verify(run.response).setStatus(202);
      verify(run.existing).setJiraTicketKey("EGS-77");
      verify(run.existing).setJiraReporterAccountId("acc-reporter");
      verify(run.existing, never()).setHumanTakeover(true);
      verify(run.message).setText("Abrimos el caso EGS-77 con tu sugerencia. Gracias.");
    }

    @Test
    @DisplayName("Flag on (async): a ticket found by the retry's search (no early link) is linked at the end, bug included")
    void asyncRecoveredTicketIsLinked() throws Exception {
      jira.createStatus = -1;
      jira.searchReplies.add(new SupportJiraEscalation.Reply(200, "{\"issues\":[{\"key\":\"EGS-680\"}]}"));
      Run run = verified();
      run.existing = trackedCase(null, "open");

      postAndRunJobs(run, "{\"reason\":\"El asistente se contradice\",\"kind\":\"bug\"}", false);

      verify(run.existing).setJiraTicketKey("EGS-680");
      verify(run.existing, never()).setHumanTakeover(true);
    }

    @Test
    @DisplayName("Flag on (async): a case that already follows another ticket keeps it; the new suggestion is left unlinked "
        + "and the reporter is not touched")
    void asyncSuggestionDoesNotOverwriteAnotherTicket() throws Exception {
      Run run = verified();
      run.existing = openCase("EGS-5", false, "open");

      postAndRunJobs(run, IDEA, false);

      verify(run.existing, never()).setJiraTicketKey(anyString());
      verify(run.existing, never()).setJiraReporterAccountId(anyString());
      verify(run.existing, never()).setHumanTakeover(anyBoolean());
      verify(run.message).setText("Abrimos el caso EGS-77 con tu sugerencia. Gracias.");
    }

    // --- flag support-jira-create-verify: accepted at once, the ticket is made in the background ---

    private final List<Runnable> queued = new java.util.ArrayList<>();
    private final List<Runnable> queuedLater = new java.util.ArrayList<>();
    private final List<Long> laterDelays = new java.util.ArrayList<>();
    private int jiraCallsAtAccept = -1;
    private SupportEscalationJob.Dispatcher previousDispatcher;
    private java.util.function.LongConsumer previousSleeper;
    private java.util.function.LongSupplier previousJobClock;
    private long previousWait;

    @BeforeEach
    void backgroundJobsUnderTestControl() {
      SupportEscalationJob.reset();
      previousDispatcher = SupportEscalationJob.dispatcher;
      previousSleeper = SupportEscalationJob.sleeper;
      previousJobClock = SupportEscalationJob.clock;
      SupportEscalationJob.sleeper = ms -> { };
      previousWait = SupportEscalationJob.turnWaitMs;
      SupportEscalationJob.turnWaitMs = 0; // the tests that wait for the turn set it
      SupportJiraEscalation.sleeper = ms -> { };
      // Mockito's static mocks are thread-local: the job runs on the test's thread, inside Run.post, once the reply is out.
      SupportEscalationJob.dispatcher = new SupportEscalationJob.Dispatcher() {
        @Override
        public void run(String name, Runnable task) {
          jiraCallsAtAccept = jira.calls.size();
          queued.add(task);
        }

        @Override
        public void later(String name, long delayMs, Runnable task) {
          laterDelays.add(delayMs);
          queuedLater.add(task);
        }
      };
    }

    @AfterEach
    void restoreBackgroundJobs() {
      SupportEscalationJob.dispatcher = previousDispatcher;
      SupportEscalationJob.sleeper = previousSleeper;
      SupportEscalationJob.clock = previousJobClock;
      SupportEscalationJob.turnWaitMs = previousWait;
      SupportEscalationJob.reset();
    }

    private Run verified() throws Exception {
      Run run = new Run();
      run.roadmapFlag = true;
      run.verifyFlag = true;
      return run;
    }

    private static final String IDEA = "{\"reason\":\"Que el agente pueda consultar el roadmap\",\"kind\":\"suggestion\"}";

    private void postAndRunJobs(Run run, String body, boolean alsoLater) throws Exception {
      run.drain = () -> {
        while (!queued.isEmpty()) {
          queued.remove(0).run();
        }
        while (alsoLater && !queuedLater.isEmpty()) {
          queuedLater.remove(0).run();
        }
      };
      run.post(body);
    }

    @Test
    @DisplayName("Flag on: the escalation is accepted at once (202 pending + request id) BEFORE any Jira call; then the ticket is made, "
        + "the chat gets 'Abrimos el caso EGS-77 con tu sugerencia' from the system, and the case is not handed over")
    void acceptedAtOnceThenTheTicketAndTheNotice() throws Exception {
      Run run = verified();

      postAndRunJobs(run, IDEA, false);

      verify(run.response).setStatus(202);
      assertEquals("pending", run.json().getString("status"));
      assertTrue(run.json().getString("requestId").length() > 10);
      assertEquals(0, jiraCallsAtAccept, "no Jira call before the reply");
      assertEquals(1, jira.to("/rest/servicedeskapi/request").size());
      verify(run.message).setText("Abrimos el caso EGS-77 con tu sugerencia. Gracias.");
      verify(run.message).setSender("system");
      verify(run.message).setConversation(run.created);
      // The new case is saved BEFORE the message that refers to it (real run: transient-instance error otherwise).
      List<Object> saved = new java.util.ArrayList<>();
      org.mockito.Mockito.mockingDetails(run.dal).getInvocations().stream()
          .filter(i -> i.getMethod().getName().equals("save")).forEach(i -> saved.add(i.getArguments()[0]));
      assertTrue(saved.indexOf(run.created) >= 0 && saved.indexOf(run.created) < saved.indexOf(run.message));
      verify(run.created, org.mockito.Mockito.atLeastOnce()).setHumanTakeover(false);
      verify(run.created, never()).setHumanTakeover(true);
      verify(run.created).setJiraTicketKey("EGS-77");
      verify(run.created, org.mockito.Mockito.atLeastOnce()).setUnread(true);
      assertTrue(jira.to("/transitions").isEmpty() && jira.to("/assignee").isEmpty());
    }

    @Test
    @DisplayName("Flag on: a bug says 'para revisar el fallo'; a person hand-off links the case, hands the chat over and says a person will answer here")
    void noticePerKindAndPersonHandOff() throws Exception {
      Run bug = verified();
      postAndRunJobs(bug, "{\"reason\":\"El asistente se contradice\",\"kind\":\"bug\"}", false);
      verify(bug.response).setStatus(202);
      verify(bug.message).setText("Abrimos el caso EGS-77 para revisar el fallo.");

      Run person = verified();
      postAndRunJobs(person, BODY_PERSON, false);
      verify(person.response).setStatus(202);
      verify(person.created).setJiraTicketKey("EGS-77");
      verify(person.created).setHumanTakeover(true);
      verify(person.message).setText("Abrimos el caso EGS-77. Una persona del equipo te responderá en este chat.");
      assertEquals(1, jira.to("/transitions").size());
    }

    @Test
    @DisplayName("Flag on: Jira's create times out but made the ticket: the search by reference finds it, ONE create call, and the notice has its key")
    void timeoutThenTheSearchFindsTheTicket() throws Exception {
      jira.createStatus = -1;
      jira.searchReplies.add(new SupportJiraEscalation.Reply(200, "{\"issues\":[{\"key\":\"EGS-680\"}]}"));
      Run run = verified();

      postAndRunJobs(run, IDEA, false);

      verify(run.response).setStatus(202);
      assertEquals(1, jira.to("/rest/servicedeskapi/request").size(), "no duplicate");
      assertEquals(1, jira.to("/search/jql").size());
      verify(run.message).setText("Abrimos el caso EGS-680 con tu sugerencia. Gracias.");
      assertTrue(queuedLater.isEmpty() && laterDelays.isEmpty(), "nothing to retry");
    }

    @Test
    @DisplayName("Flag on: a first attempt that finds nothing is retried; the retry looks for the ticket BEFORE creating another "
        + "(the late-indexed one is found: still one create call)")
    void retryLooksBeforeCreating() throws Exception {
      jira.createStatus = -1;
      for (int i = 0; i < SupportJiraEscalation.RECOVERY_SEARCHES; i++) {
        jira.searchReplies.add(new SupportJiraEscalation.Reply(200, "{\"issues\":[]}"));
      }
      jira.searchReplies.add(new SupportJiraEscalation.Reply(200, "{\"issues\":[{\"key\":\"EGS-690\"}]}"));
      Run run = verified();

      postAndRunJobs(run, IDEA, false);

      assertEquals(1, jira.to("/rest/servicedeskapi/request").size(), "the retry did not create a second ticket");
      verify(run.message).setText("Abrimos el caso EGS-690 con tu sugerencia. Gracias.");
      verify(run.message, never()).setText(SupportEscalationJob.MSG_FAILED);
    }

    @Test
    @DisplayName("Flag on: every attempt fails: ONE failure message, a late retry is scheduled, and when that fails too nothing more is "
        + "said (an ERROR is logged) and the same request can be sent again; a late retry that works adds the notice with the key")
    void allAttemptsFail() throws Exception {
      jira.createStatus = -1;
      Run run = verified();

      postAndRunJobs(run, IDEA, false);

      verify(run.message, org.mockito.Mockito.times(1)).setText(SupportEscalationJob.MSG_FAILED);
      assertEquals(List.of(SupportEscalationJob.lateRetryMs), laterDelays);
      assertEquals(SupportEscalationJob.attemptBackoffMs.length, jira.to("/rest/servicedeskapi/request").size(),
          "one create per attempt");
      assertEquals("pending", run.json().getString("status"));

      // The late retry fails as well: no second failure message, and the request is forgotten.
      runLateRetry();
      verify(run.message, org.mockito.Mockito.times(1)).setText(SupportEscalationJob.MSG_FAILED);
      assertEquals(null, SupportEscalationJob.rememberedRequest(CHAT_ID, "suggestion", "Que el agente pueda consultar el roadmap"));
    }

    @Test
    @DisplayName("Flag on: the notice waits until the turn that asked for the escalation has saved its reply, then is stamped AFTER it "
        + "(never above the agent's answer); if the reply was saved later than the ticket, the stamp is reply + 1 ms")
    void noticeSortsAfterTheReplyOfItsTurn() throws Exception {
      SupportEscalationJob.turnWaitMs = 60_000L;
      Run run = verified(); // no reply saved yet
      postAndRunJobs(run, IDEA, false);
      verify(run.response).setStatus(202);
      verify(run.message, never()).setText(anyString());
      assertEquals(List.of(SupportEscalationJob.turnPollMs), laterDelays, "waits and polls again");
      assertEquals(1, jira.to("/rest/servicedeskapi/request").size(), "the ticket itself is not delayed");

      // The turn ends: its reply is saved a little after the ticket was made (and after "now": a skewed or slow clock).
      java.util.Date reply = new java.util.Date(System.currentTimeMillis() + 10 * 60_000L);
      Run later = new Run();
      later.flagOn = false;
      later.replyTime = reply;
      later.drain = () -> {
        while (!queuedLater.isEmpty()) {
          queuedLater.remove(0).run();
        }
      };
      later.post(IDEA);
      verify(later.message).setText("Abrimos el caso EGS-77 con tu sugerencia. Gracias.");
      org.mockito.ArgumentCaptor<java.util.Date> stamp = org.mockito.ArgumentCaptor.forClass(java.util.Date.class);
      verify(later.message).setMessageDate(stamp.capture());
      assertEquals(reply.getTime() + 1, stamp.getValue().getTime(), "one millisecond after the reply");
    }

    @Test
    @DisplayName("Flag on: when the reply is already saved the notice is posted at once, stamped now (not before the reply); "
        + "a chat that never saves a reply gets its notice after the wait, not never")
    void noticeWhenTheReplyIsSavedOrNeverComes() throws Exception {
      SupportEscalationJob.turnWaitMs = 60_000L;
      Run saved = verified();
      saved.replyTime = new java.util.Date(System.currentTimeMillis() + 1_000L); // saved right after the request
      postAndRunJobs(saved, IDEA, false);
      verify(saved.message).setText("Abrimos el caso EGS-77 con tu sugerencia. Gracias.");
      assertTrue(laterDelays.isEmpty());

      // Never saved: after turnWaitMs of polls the notice goes out anyway.
      queued.clear();
      Run never = verified();
      postAndRunJobs(never, "{\"reason\":\"otra idea distinta\",\"kind\":\"suggestion\"}", false);
      verify(never.message, never()).setText(anyString());
      SupportEscalationJob.turnWaitMs = SupportEscalationJob.turnPollMs * 2;
      Run carrier = new Run();
      carrier.flagOn = false;
      carrier.drain = () -> {
        int guard = 0;
        while (!queuedLater.isEmpty() && guard++ < 50) {
          queuedLater.remove(0).run();
        }
      };
      carrier.post(IDEA);
      verify(carrier.message).setText("Abrimos el caso EGS-77 con tu sugerencia. Gracias.");
    }

    /** Runs the scheduled late retry inside the static mocks (a harmless refused request carries it). */
    private Run runLateRetry() throws Exception {
      Run carrier = new Run();
      carrier.flagOn = false;
      carrier.drain = () -> {
        while (!queuedLater.isEmpty()) {
          queuedLater.remove(0).run();
        }
      };
      carrier.post(IDEA);
      return carrier;
    }

    @Test
    @DisplayName("Flag on: when every attempt failed, a late retry that works adds the notice with the key (the failure was said once)")
    void lateRetrySucceeds() throws Exception {
      jira.createStatus = -1;
      Run run = verified();
      postAndRunJobs(run, IDEA, false);
      verify(run.message, org.mockito.Mockito.times(1)).setText(SupportEscalationJob.MSG_FAILED);

      jira.createStatus = 201;
      Run late = runLateRetry();

      verify(late.message).setText("Abrimos el caso EGS-77 con tu sugerencia. Gracias.");
      verify(run.message, org.mockito.Mockito.times(1)).setText(SupportEscalationJob.MSG_FAILED);
    }

    @Test
    @DisplayName("Flag on: the same escalation repeated within minutes starts no second job and gets the same request id; another reason, "
        + "another kind or the window gone starts a new one; flag off never dedupes")
    void repeatedEscalationIsNotStartedTwice() throws Exception {
      long[] now = { 1_000_000L };
      SupportEscalationJob.clock = () -> now[0];
      Run first = verified();
      postAndRunJobs(first, IDEA, false);
      String id = first.json().getString("requestId");
      assertEquals(1, jira.to("/rest/servicedeskapi/request").size());

      now[0] += 60_000;
      Run again = verified();
      postAndRunJobs(again, "{\"reason\":\"  que el agente pueda  consultar el ROADMAP \",\"kind\":\"suggestion\"}", false);
      verify(again.response).setStatus(202);
      assertEquals(id, again.json().getString("requestId"));
      assertEquals(1, jira.to("/rest/servicedeskapi/request").size(), "no second ticket");
      verify(again.message, never()).setText(anyString());

      Run other = verified();
      postAndRunJobs(other, "{\"reason\":\"Que el agente pueda consultar el roadmap\",\"kind\":\"bug\"}", false);
      assertEquals(2, jira.to("/rest/servicedeskapi/request").size());

      now[0] += SupportEscalationJob.WINDOW_MS + 1;
      Run late = verified();
      postAndRunJobs(late, IDEA, false);
      assertEquals(3, jira.to("/rest/servicedeskapi/request").size());

      Run off = new Run();
      off.roadmapFlag = true;
      off.post(IDEA);
      verify(off.response).setStatus(200);
      assertEquals(4, jira.to("/rest/servicedeskapi/request").size(), "flag off: synchronous, nothing deduplicated");
    }

    @Test
    @DisplayName("Flag on: Jira not configured is still an immediate 503 ticket_unavailable (nothing to retry)")
    void notConfiguredIsStillRefusedAtOnce() throws Exception {
      jira.useConfig(JiraConfig.of(null, null, null));
      Run run = verified();

      postAndRunJobs(run, IDEA, false);

      verify(run.response).setStatus(503);
      assertEquals("ticket_unavailable", run.json().getString("error"));
      assertTrue(queued.isEmpty());
    }

    @Test
    @DisplayName("A real escalation to a person on a case that has a ticket and no takeover reuses it and hands the chat over")
    void personEscalationAfterASuggestionHandsOver() throws Exception {
      Run run = new Run();
      run.roadmapFlag = true;
      run.existing = openCase("EGS-5", false, "open");

      run.post(BODY_PERSON);

      verify(run.response).setStatus(200);
      assertEquals("EGS-5", run.json().getString("ticket"));
      assertTrue(jira.to("/rest/servicedeskapi/request").isEmpty(), "no second ticket");
      verify(run.existing).setHumanTakeover(true);
    }

    @Test
    @DisplayName("Kinds person and system_failure keep handing the chat to a person, with the roadmap flag on or off")
    void realSupportKeepsTheHandOff() throws Exception {
      for (boolean roadmap : new boolean[] { false, true }) {
        Run run = new Run();
        run.roadmapFlag = roadmap;
        run.post(BODY_PERSON);
        verify(run.response).setStatus(200);
        verify(run.created).setHumanTakeover(true);
      }
    }

    @Test
    @DisplayName("Roadmap tool flag on: the insisting user does not get a second ticket, the first one is answered alreadyEscalated")
    void insistingUserGetsNoSecondTicket() throws Exception {
      Run run = new Run();
      run.roadmapFlag = true;
      run.existing = openCase("EGS-5", true, "open");

      run.post("{\"reason\":\"Que admita ARS\",\"kind\":\"suggestion\"}");

      verify(run.response).setStatus(200);
      assertEquals(true, run.json().getBoolean("alreadyEscalated"));
      assertTrue(jira.to("/rest/servicedeskapi/request").isEmpty());
    }

    @Test
    @DisplayName("Happy path: ticket created, conversation + internal note posted, transitioned, assigned, and the case "
        + "keeps the ticket, the reporter and the human takeover; 200 {ticket, alreadyEscalated:false}")
    void happyPath() throws Exception {
      System.setProperty("support.jira.escalation.assignee", "712020:agent");
      Run run = new Run();

      run.post(BODY_PERSON);

      verify(run.response).setStatus(200);
      JSONObject out = run.json();
      assertEquals("EGS-77", out.getString("ticket"));
      assertEquals(false, out.getBoolean("alreadyEscalated"));
      // The case is created for the user with the Copilot chat's id and keeps the ticket and the takeover.
      verify(run.created).setId(CHAT_ID);
      verify(run.created).setNewOBObject(true);
      verify(run.created).setJiraTicketKey("EGS-77");
      verify(run.created).setJiraReporterAccountId("acc-reporter");
      verify(run.created).setHumanTakeover(true);
      verify(run.created).setStatus("open");
      verify(run.created).setLastMessage("No me cuadra el saldo de Acme");
      // Jira: on behalf of the customer, public conversation, internal note with the findings.
      org.codehaus.jettison.json.JSONObject create =
          new org.codehaus.jettison.json.JSONObject(jira.calls.get(0).body);
      assertEquals("ana@cliente.test", create.getString("raiseOnBehalfOf"));
      assertEquals("No me cuadra el saldo de Acme", create.getJSONObject("requestFieldValues").getString("summary"));
      List<SupportJiraEscalationTest.FakeJira.Call> comments = jira.to("/comment");
      assertEquals(2, comments.size());
      assertTrue(comments.get(0).body.contains("Conversación con el asistente")
          && comments.get(0).body.contains("Cliente: hola"));
      assertTrue(comments.get(1).body.contains("El saldo de Acme es 0")
          && comments.get(1).body.contains("Terceros"));
      assertEquals(1, jira.to("/transitions").size());
      assertEquals(1, jira.to("/assignee").size());
      assertTrue(jira.to("/issueLink").isEmpty());
    }

    @Test
    @DisplayName("Jira failing to create the ticket: 503 {error:ticket_unavailable} and NO human takeover, no ticket on the case")
    void jiraCreateFails() throws Exception {
      jira.createStatus = 500;
      Run run = new Run();

      run.post(BODY_PERSON);

      verify(run.response).setStatus(503);
      assertEquals("ticket_unavailable", run.json().getString("error"));
      verify(run.created, never()).setHumanTakeover(true);
      verify(run.created, never()).setJiraTicketKey(anyString());
      assertEquals(1, jira.calls.size(), "nothing after the failed creation");
    }

    @Test
    @DisplayName("Jira not configured: 503 {error:ticket_unavailable}, no takeover, no call")
    void jiraNotConfigured() throws Exception {
      jira.useConfig(JiraConfig.of(null, null, null));
      Run run = new Run();

      run.post(BODY_PERSON);

      verify(run.response).setStatus(503);
      assertEquals("ticket_unavailable", run.json().getString("error"));
      verify(run.created, never()).setHumanTakeover(true);
      assertTrue(jira.calls.isEmpty());
    }

    @Test
    @DisplayName("A reopened case (previous ticket kept, none current) links the new ticket to the previous one")
    void previousTicketIsLinked() throws Exception {
      Run run = new Run();
      run.existing = openCase(null, false, "open");
      when(run.existing.getPreviousJiraTicketKey()).thenReturn("EGS-5");

      run.post(BODY_PERSON);

      verify(run.response).setStatus(200);
      List<SupportJiraEscalationTest.FakeJira.Call> links = jira.to("/issueLink");
      assertEquals(1, links.size());
      assertTrue(links.get(0).body.contains("\"EGS-77\"") && links.get(0).body.contains("\"EGS-5\""));
      verify(run.existing).setJiraTicketKey("EGS-77");
      verify(run.existing).setHumanTakeover(true);
    }

    @Test
    @DisplayName("A closed case with a ticket is reopened first: the old ticket becomes the previous one and is linked")
    void closedCaseIsReopened() throws Exception {
      Run run = new Run();
      run.existing = openCase("EGS-5", true, "closed");

      run.post(BODY_PERSON);

      verify(run.response).setStatus(200);
      assertEquals(1, jira.to("/rest/servicedeskapi/request").size());
      assertEquals(1, jira.to("/issueLink").size());
      verify(run.existing).setPreviousJiraTicketKey("EGS-5");
      verify(run.existing).setJiraTicketKey("EGS-77");
      verify(run.existing).setStatus("open");
    }

    @Test
    @DisplayName("A case with a ticket but handed back to the bot reuses that ticket instead of opening a second one")
    void handedBackCaseReusesTicket() throws Exception {
      Run run = new Run();
      run.existing = openCase("EGS-5", false, "open");

      run.post(BODY_PERSON);

      verify(run.response).setStatus(200);
      assertEquals("EGS-5", run.json().getString("ticket"));
      assertTrue(jira.to("/rest/servicedeskapi/").isEmpty());
      assertEquals(1, jira.to("EGS-5/transitions").size());
      verify(run.existing).setHumanTakeover(true);
    }

    @Test
    @DisplayName("The reason is cut to 500 characters and the user needs an email to open a ticket")
    void reasonCapAndEmail() throws Exception {
      Run run = new Run();
      run.post("{\"reason\":\"" + "r".repeat(900) + "\"}");
      verify(run.response).setStatus(200);
      verify(run.created).setLastMessage("r".repeat(120) + "…");
      assertEquals(255, new org.codehaus.jettison.json.JSONObject(jira.calls.get(0).body)
          .getJSONObject("requestFieldValues").getString("summary").length());

      Run noEmail = new Run();
      noEmail.email = null;
      noEmail.post(BODY_PERSON);
      verify(noEmail.response).setStatus(400);
      verify(noEmail.created, never()).setHumanTakeover(true);
    }
  }

  /** markers, then (optionally) the app context block, then the user's text — in that order. */
  private static void assertMarkersThenContextThenText(String sent, String markers, String text) {
    assertTrue(sent.startsWith(markers), sent);
    assertTrue(sent.endsWith(text), sent);
    String middle = sent.substring(markers.length(), sent.length() - text.length());
    assertTrue(middle.isEmpty()
        || (middle.startsWith(SupportAppContext.START + "\n") && middle.endsWith(SupportAppContext.END + "\n")),
        "only the app context block may sit between the markers and the text: " + sent);
  }

  // -------------------------------------------------------------------------
  // RESET_TICKET_CONTEXT_MARKER_FORMAT
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("RESET_TICKET_CONTEXT_MARKER_FORMAT")
  class ResetTicketContextMarkerFormat {

    @Test
    @DisplayName("Formats the exact marker string the ADK's callbacks.py _RESET_MARKER_RE regex expects")
    void producesExpectedMarkerString() {
      String result = String.format(SupportConversationsServlet.RESET_TICKET_CONTEXT_MARKER_FORMAT, "SUP-42");
      assertEquals(" VALERIA_RESET_TICKET_CONTEXT(SUP-42) ", result);
    }
  }

  // -------------------------------------------------------------------------
  // HUMAN_TAKEOVER_SYNC_MARKER
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("HUMAN_TAKEOVER_SYNC_MARKER")
  class HumanTakeoverSyncMarker {

    @Test
    @DisplayName("Is the exact marker string the ADK's callbacks.py _HUMAN_TAKEOVER_SYNC_MARKER_RE regex expects")
    void producesExpectedMarkerString() {
      assertEquals(" VALERIA_SYNC_HUMAN_TAKEOVER_FALSE ", SupportConversationsServlet.HUMAN_TAKEOVER_SYNC_MARKER);
    }
  }

  // -------------------------------------------------------------------------
  // JIRA_TICKET_SYNC_MARKER_FORMAT
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("JIRA_TICKET_SYNC_MARKER_FORMAT")
  class JiraTicketSyncMarkerFormat {

    @Test
    @DisplayName("Formats the exact marker string the ADK's callbacks.py _JIRA_TICKET_SYNC_MARKER_RE regex expects")
    void producesExpectedMarkerString() {
      String result = String.format(SupportConversationsServlet.JIRA_TICKET_SYNC_MARKER_FORMAT, "EGS-287");
      assertEquals(" VALERIA_SYNC_JIRA_TICKET_KEY(EGS-287) ", result);
    }
  }

  // -------------------------------------------------------------------------
  // doPost — /conversations/:id/rating
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doPost — submit rating")
  class DoPostSubmitRating {

    @Test
    @DisplayName("Missing score field returns 400")
    void missingScore() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/rating", "{}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Missing required field: score"));
    }

    @Test
    @DisplayName("Score out of range returns 400")
    void scoreOutOfRange() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/rating", "{\"score\":9}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("must be between 1 and 5"));
    }

    @Test
    @DisplayName("Conversation not found returns 404")
    void conversationNotFound() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/rating", "{\"score\":4}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        when(store.findConversation("conv-1")).thenReturn(null);

        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Conversation not found"));
    }

    @Test
    @DisplayName("Valid rating is stored and forwarded to Jira as feedback")
    void validRating() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest(
          "/conversations/conv-1/rating", "{\"score\":5,\"comment\":\"Genial!\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportIntegrationClient> sicMock = mockStatic(SupportIntegrationClient.class)) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.getJiraTicketKey()).thenReturn("SUP-5");
        when(store.findConversation("conv-1")).thenReturn(conv);
        sicMock.when(() -> SupportIntegrationClient.buildFeedbackComment(5, "Genial!"))
            .thenReturn("⭐ Valoración de satisfacción: 5/5\n\nComentario del cliente: Genial!");

        // backgroundTaskRunner is forced same-thread by forceSynchronousBackgroundTasks(),
        // so these static mocks reliably intercept postJiraComment()/postJiraCsatLabel()
        // instead of a real background thread escaping them and hitting the real Jira API.
        new SupportConversationsServlet(store).doPost(request, response);

        verify(conv).setRatingScore(5L);
        verify(store).saveConversation(conv);

        sicMock.verify(() -> SupportIntegrationClient.postJiraComment(
            "SUP-5", "⭐ Valoración de satisfacción: 5/5\n\nComentario del cliente: Genial!", true));
        sicMock.verify(() -> SupportIntegrationClient.postJiraCsatLabel("SUP-5", 5));
      }

      assertTrue(capture.toString().contains("\"status\":\"success\""));
    }
  }

  // -------------------------------------------------------------------------
  // doPost — /conversations/:id/close and /reopen
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doPost — rename / delete conversation")
  class DoPostRenameDelete {

    private MockedStatic<SupportFeatureFlags> flags;
    private boolean unified = true;

    @BeforeEach
    void openFlags() {
      flags = mockStatic(SupportFeatureFlags.class);
      flags.when(() -> SupportFeatureFlags.unifiedSupportCopilot(any(), any())).thenAnswer(i -> unified);
    }

    @AfterEach
    void closeFlags() {
      flags.close();
    }

    @Test
    @DisplayName("Unified flag OFF: rename and delete are 404 as if the routes did not exist, and touch nothing")
    void renameAndDeleteGatedByTheFlag() throws Exception {
      unified = false;
      for (String action : new String[] { "rename", "delete" }) {
        StringWriter capture = new StringWriter();
        HttpServletResponse response = mockResponse(capture);
        HttpServletRequest request = authenticatedRequest("/conversations/conv-1/" + action,
            "{\"subject\":\"Nuevo\"}");
        SupportConversation conv;
        try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
             MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
             MockedStatic<OBDal> dalMock = mockStatic(OBDal.class)) {
          OBDal obDal = mockObDal(dalMock);
          conv = mockConversation("conv-1");
          when(obDal.get(SupportConversation.class, "conv-1")).thenReturn(conv);

          new SupportConversationsServlet().doPost(request, response);
        }
        verify(response).setStatus(404);
        assertTrue(capture.toString().contains("Unknown endpoint"), action);
        verify(conv, never()).setSubject(anyString());
        verify(conv, never()).setActive(anyBoolean());
      }
    }

    @Test
    @DisplayName("Renaming trims the subject, caps it at 60 chars and saves")
    void renameSuccess() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      String longSubject = "  " + "x".repeat(80) + "  ";
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/rename",
          "{\"subject\":\"" + longSubject + "\"}");
      SupportConversation conv;

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class)) {
        OBDal obDal = mockObDal(dalMock);
        conv = mockConversation("conv-1");
        when(obDal.get(SupportConversation.class, "conv-1")).thenReturn(conv);

        new SupportConversationsServlet().doPost(request, response);
      }

      verify(conv).setSubject("x".repeat(60));
      assertTrue(capture.toString().contains(FIELD_CONVERSATION_LITERAL));
    }

    @Test
    @DisplayName("Renaming a conversation that isn't the user's returns 404")
    void renameNotFound() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/rename", "{\"subject\":\"Hola\"}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class)) {
        OBDal obDal = mockObDal(dalMock);
        when(obDal.get(SupportConversation.class, "conv-1")).thenReturn(null);

        new SupportConversationsServlet().doPost(request, response);
      }

      assertTrue(capture.toString().contains("Conversation not found"));
    }

    @Test
    @DisplayName("Deleting soft-deletes (setActive(false))")
    void deleteSuccess() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/delete", "{}");
      SupportConversation conv;

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class)) {
        OBDal obDal = mockObDal(dalMock);
        conv = mockConversation("conv-1");
        when(conv.getStatus()).thenReturn("open");
        when(conv.isHumanTakeover()).thenReturn(false);
        when(obDal.get(SupportConversation.class, "conv-1")).thenReturn(conv);

        new SupportConversationsServlet().doPost(request, response);
      }

      verify(conv).setActive(false);
      assertTrue(capture.toString().contains("success"));
    }

    @Test
    @DisplayName("Deleting a case a person is handling (human takeover, open) is refused with 409")
    void deleteRefusedWhileHandledByPerson() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/delete", "{}");
      SupportConversation conv;

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class)) {
        OBDal obDal = mockObDal(dalMock);
        conv = mockConversation("conv-1");
        when(conv.getStatus()).thenReturn("open");
        when(conv.isHumanTakeover()).thenReturn(true);
        when(obDal.get(SupportConversation.class, "conv-1")).thenReturn(conv);

        new SupportConversationsServlet().doPost(request, response);
      }

      verify(conv, never()).setActive(false);
      verify(response).setStatus(409);
    }
  }

  @Nested
  @DisplayName("doPost — close / reopen conversation")
  class DoPostCloseReopen {

    @Test
    @DisplayName("Unified flag OFF: reopening does NOT reset the rating (behaviour as before the flag); the rest is the same")
    void reopenKeepsTheRatingWithTheFlagOff() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/reopen", "{}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
           MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
           MockedStatic<OBProvider> providerMock = mockStatic(OBProvider.class);
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
        flagsMock.when(() -> SupportFeatureFlags.unifiedSupportCopilot(any(), any())).thenReturn(false);
        OBDal obDal = mockObDal(dalMock);
        SupportConversation conv = mockConversation("conv-1");
        when(conv.getStatus()).thenReturn("closed");
        when(conv.getJiraTicketKey()).thenReturn("SUP-100");
        when(obDal.get(SupportConversation.class, "conv-1")).thenReturn(conv);
        stubProvider(providerMock, null, mock(SupportMessage.class));
        mockCriteria(obDal, SupportMessage.class, Collections.emptyList());

        new SupportConversationsServlet().doPost(request, response);

        verify(conv).setPreviousJiraTicketKey("SUP-100");
        verify(conv).setJiraTicketKey(null);
        verify(conv).setHumanTakeover(false);
        verify(conv).setStatus("open");
        verify(conv, never()).setRated(anyBoolean());
        verify(conv, never()).setRatingScore(any());
        verify(conv, never()).setRatingComment(any());
      }
    }

    @Test
    @DisplayName("Closing a conversation the user owns succeeds")
    void closeSuccess() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/close", "{}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.getStatus()).thenReturn("closed");
        when(store.findConversation("conv-1")).thenReturn(conv);

        new SupportConversationsServlet(store).doPost(request, response);

        verify(conv).setStatus("closed");
        verify(store).saveConversation(conv);
      }

      assertTrue(capture.toString().contains(FIELD_CONVERSATION_LITERAL));
    }

    @Test
    @DisplayName("Closing a conversation that doesn't belong to the user returns 404")
    void closeNotFound() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/close", "{}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        when(store.findConversation("conv-1")).thenReturn(null);

        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Conversation not found"));
    }

    @Test
    @DisplayName("Reopening a conversation succeeds and adds a system message")
    void reopenSuccess() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/reopen", "{}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.getStatus()).thenReturn("open");
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, mock(SupportMessage.class));

        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains(FIELD_MESSAGES_LITERAL));
    }

    @Test
    @DisplayName("Reopening a conversation with an existing Jira ticket unlinks it: previousJiraTicketKey "
        + "is set to the old key, jiraTicketKey is cleared, and humanTakeover is reset to false — so the "
        + "ADK creates a fresh ticket on the next turn instead of continuing to comment on the resolved one "
        + "(and, with the unified flag on, the rating is reset)")
    void reopenUnlinksOldJiraTicketAndResetsTakeover() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/reopen", "{}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
           MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
        flagsMock.when(() -> SupportFeatureFlags.unifiedSupportCopilot(any(), any())).thenReturn(true);
        SupportConversation conv = mockConversation("conv-1");
        when(conv.getStatus()).thenReturn("closed");
        when(conv.getJiraTicketKey()).thenReturn("SUP-100");
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, mock(SupportMessage.class));

        new SupportConversationsServlet(store).doPost(request, response);

        verify(conv).setPreviousJiraTicketKey("SUP-100");
        verify(conv).setJiraTicketKey(null);
        verify(conv).setHumanTakeover(false);
        verify(conv).setStatus("open");
        // Rating reset so the next ticket gets its own satisfaction survey
        verify(conv).setRated(false);
        verify(conv).setRatingScore(null);
        verify(conv).setRatingComment(null);
      }

      assertTrue(capture.toString().contains(FIELD_MESSAGES_LITERAL));
    }

    @Test
    @DisplayName("Reopening a conversation with NO existing Jira ticket does not touch previousJiraTicketKey "
        + "(nothing to preserve) but still resets humanTakeover and status")
    void reopenWithNoJiraTicketDoesNotSetPrevious() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/reopen", "{}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        SupportConversation conv = mockConversation("conv-1");
        when(conv.getStatus()).thenReturn("closed");
        when(conv.getJiraTicketKey()).thenReturn(null);
        when(store.findConversation("conv-1")).thenReturn(conv);
        stubNewRows(null, mock(SupportMessage.class));

        new SupportConversationsServlet(store).doPost(request, response);

        verify(conv, never()).setPreviousJiraTicketKey(anyString());
        verify(conv).setHumanTakeover(false);
        verify(conv).setStatus("open");
      }

      assertTrue(capture.toString().contains(FIELD_MESSAGES_LITERAL));
    }

    @Test
    @DisplayName("Unknown action on a conversation returns 404")
    void unknownAction() throws Exception {
      StringWriter capture = new StringWriter();
      HttpServletResponse response = mockResponse(capture);
      HttpServletRequest request = authenticatedRequest("/conversations/conv-1/archive", "{}");

      try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
        new SupportConversationsServlet(store).doPost(request, response);
      }

      assertTrue(capture.toString().contains("Unknown endpoint"));
    }
  }

  @Test
  @DisplayName("Body size: a route without files (rating) refuses a body over 1 MB with 413, before touching the database")
  void bodyOverOneMegabyteIsRefused() throws Exception {
    StringWriter capture = new StringWriter();
    HttpServletResponse response = mockResponse(capture);
    HttpServletRequest request = authenticatedRequest("/conversations/conv-1/rating",
        "{\"score\":5,\"comment\":\"" + "x".repeat(SupportConversationsServlet.MAX_BODY_CHARS + 10) + "\"}");

    try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
         MockedStatic<OBDal> dalMock = mockStatic(OBDal.class)) {
      OBDal obDal = mockObDal(dalMock);

      new SupportConversationsServlet().doPost(request, response);

      verify(obDal, never()).get(eq(SupportConversation.class), anyString());
    }

    verify(response).setStatus(413);
  }

  @Test
  @DisplayName("Body size: the same rating body just under 1 MB is parsed (400/404/200 from the handler, never 413)")
  void bodyUnderOneMegabyteIsRead() throws Exception {
    StringWriter capture = new StringWriter();
    HttpServletResponse response = mockResponse(capture);
    HttpServletRequest request = authenticatedRequest("/conversations/conv-1/rating", "{\"comment\":\"x\"}");

    try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth()) {
      new SupportConversationsServlet().doPost(request, response);
    }

    assertTrue(capture.toString().contains("score"), "reached the handler: " + capture);
  }

  private static final String FIELD_CONVERSATION_LITERAL = "conversation";

  // -------------------------------------------------------------------------
  // newId
  // -------------------------------------------------------------------------

  @Test
  @DisplayName("newId returns a 32-character lowercase hex string with no dashes")
  void newIdReturnsHexUuid() {
    String id = SupportConversationsServlet.newId();

    assertTrue(id.matches("[0-9a-f]{32}"));
  }

  @Test
  @DisplayName("newId returns a different value on each call")
  void newIdIsUnique() {
    assertTrue(!SupportConversationsServlet.newId().equals(SupportConversationsServlet.newId()));
  }

  @org.junit.jupiter.api.Test
  @org.junit.jupiter.api.DisplayName("A Copilot chat id becomes the support case id; anything else is ignored")
  void requestedConversationIdAcceptsOnlyTheNewIdShape() {
    org.junit.jupiter.api.Assertions.assertEquals("0123456789ABCDEF0123456789ABCDEF",
        SupportConversationsServlet.requestedConversationId(" 0123456789abcdef0123456789ABCDEF "));
    org.junit.jupiter.api.Assertions.assertNull(SupportConversationsServlet.requestedConversationId(null));
    org.junit.jupiter.api.Assertions.assertNull(
        SupportConversationsServlet.requestedConversationId("0123456789-abcdef0123456789abcde"));
    org.junit.jupiter.api.Assertions.assertNull(
        SupportConversationsServlet.requestedConversationId("x' or '1'='1"));
    org.junit.jupiter.api.Assertions.assertEquals(32, SupportConversationsServlet.newId().length());
  }

  // -------------------------------------------------------------------------
  // doPost — diagnostics (Copilot native support, fusion Copilot + ValerIA F3)
  // -------------------------------------------------------------------------
  @Nested
  @DisplayName("doPost — /diagnostics (Copilot native support)")
  class DoPostDiagnostics {

    private static final String PATH = "/diagnostics";
    private static final String RID = "a1b2c3d4-e5f6-4890-abcd-ef1234567890";
    private static final String BODY = "{\"question\":\"Por qué falla el coste del producto\","
        + "\"context\":{\"screen\":\"Productos\",\"errors\":[{\"message\":\"No standard cost defined\","
        + "\"path\":\"/sws/neo/product\",\"request_id\":\"" + RID + "\"}]}}";

    private SupportDiagnosticsTest.FakeHttp fake;
    private SupportDiagnostics.Http previousHttp;
    private java.util.function.Supplier<SupportDiagnosticsConfig> previousConfig;
    private java.util.List<SupportKnownErrors.Entry> previousTable;

    @BeforeEach
    void installFakes() {
      fake = new SupportDiagnosticsTest.FakeHttp();
      previousHttp = SupportDiagnostics.http;
      previousConfig = SupportDiagnostics.configSource;
      previousTable = SupportKnownErrors.entries.get();
      SupportDiagnostics.http = fake;
      SupportDiagnostics.configSource = () -> SupportDiagnosticsTest.ALL_ON;
      SupportKnownErrors.entries.set(SupportKnownErrors.load("{\"errors\":[{\"id\":\"cost\","
          + "\"match\":\"no standard cost\",\"explicacion\":\"Falta el coste.\",\"que_hacer\":\"Defínelo.\"}]}"));
      SupportGithubInsights.resetCache();
      SupportBackendLogs.clearCache();
      SupportDiagnostics.resetRateLimit();
      fake.responder = c -> {
        if (c.url.contains("/graphql")) {
          return SupportDiagnosticsTest.ok("{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"nodes\":["
              + "{\"content\":{\"title\":\"Costes por almacén\"},\"fieldValueByName\":{\"name\":\"Todo\"}}]}}}}}");
        }
        if (c.url.contains("/search/issues")) {
          return SupportDiagnosticsTest.ok("{\"items\":[{\"title\":\"Falla el coste\"}]}");
        }
        return SupportDiagnosticsTest.ok("{\"data\":[{\"attributes\":{\"attributes\":{\"level\":\"ERROR\","
            + "\"logger\":{\"name\":\"a.CostService\"},\"etendo\":{\"msg\":\"Sin coste\"}}}}]}");
      };
    }

    @AfterEach
    void removeFakes() {
      SupportDiagnostics.http = previousHttp;
      SupportDiagnostics.configSource = previousConfig;
      SupportKnownErrors.entries.set(previousTable);
      SupportGithubInsights.resetCache();
      SupportBackendLogs.clearCache();
      SupportDiagnostics.resetRateLimit();
    }

    private class Run {
      final StringWriter capture = new StringWriter();
      HttpServletResponse response;
      boolean flagOn = true;
      boolean roadmapFlag = false;
      String serverName = "app.etendo.ai";

      Run() throws Exception {
        response = mockResponse(capture);
      }

      void post(String body) throws Exception {
        HttpServletRequest request = authenticatedRequest(PATH, body);
        when(request.getServerName()).thenReturn(serverName);
        try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
             MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
             MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
             MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
          flagsMock.when(() -> SupportFeatureFlags.copilotNativeSupport(any(), any())).thenReturn(flagOn);
          flagsMock.when(() -> SupportFeatureFlags.supportRoadmapTool(any(), any())).thenReturn(roadmapFlag);
          OBDal obDal = mockObDal(dalMock);
          User authUser = mockUser(USER_ID);
          Client authClient = mock(Client.class);
          Organization authOrg = mock(Organization.class);
          when(obDal.get(User.class, USER_ID)).thenReturn(authUser);
          when(obDal.get(Client.class, CLIENT_ID)).thenReturn(authClient);
          when(obDal.get(Organization.class, ORG_ID)).thenReturn(authOrg);
          new SupportConversationsServlet().doPost(request, response);
        }
      }

      JSONObject json() throws Exception {
        return new JSONObject(capture.toString());
      }
    }

    @Test
    @DisplayName("Flag off: 404 as if the endpoint did not exist, and not a single outbound call")
    void flagOff() throws Exception {
      Run run = new Run();
      run.flagOn = false;

      run.post(BODY);

      verify(run.response).setStatus(404);
      assertTrue(fake.calls.isEmpty());
      assertFalse(run.capture.toString().contains("roadmap"));
    }

    @Test
    @DisplayName("Flag on: 200 with roadmap, issues, known errors and the server log, from the question and the context")
    void flagOn() throws Exception {
      Run run = new Run();

      run.post(BODY);

      verify(run.response).setStatus(200);
      JSONObject out = run.json();
      assertEquals("Costes por almacén", out.getJSONArray("roadmap").getJSONObject(0).getString("titulo"));
      assertEquals("lo estamos evaluando", out.getJSONArray("roadmap").getJSONObject(0).getString("estado"));
      assertEquals("Falla el coste", out.getJSONArray("issues").getJSONObject(0).getString("titulo"));
      assertEquals("Falta el coste.", out.getJSONArray("knownErrors").getJSONObject(0).getString("explicacion"));
      assertEquals("Defínelo.", out.getJSONArray("knownErrors").getJSONObject(0).getString("queHacer"));
      assertEquals("- Petición 1:\n  - ERROR en CostService: «Sin coste»", out.getString("serverLog"));
      String issuesUrl = fake.to("/search/issues").get(0).decodedUrl();
      assertTrue(issuesUrl.contains("coste") && issuesUrl.contains("producto"), issuesUrl);
      assertFalse(run.capture.toString().contains(RID), "the request id never leaves");
    }

    @Test
    @DisplayName("skipRoadmap with the roadmap-tool flag on: GitHub is not asked, the rest still works")
    void skipRoadmapWithTheToolFlag() throws Exception {
      Run run = new Run();
      run.roadmapFlag = true;

      run.post("{\"question\":\"Por qué falla el coste del producto\",\"skipRoadmap\":true,\"context\":{\"errors\":["
          + "{\"message\":\"No standard cost defined\",\"path\":\"/sws/neo/product\",\"request_id\":\"" + RID + "\"}]}}");

      verify(run.response).setStatus(200);
      assertTrue(fake.to("/graphql").isEmpty() && fake.to("/search/issues").isEmpty());
      assertEquals(0, run.json().getJSONArray("roadmap").length());
      assertEquals(0, run.json().getJSONArray("issues").length());
      assertEquals(1, run.json().getJSONArray("knownErrors").length());
    }

    @Test
    @DisplayName("skipRoadmap without the roadmap-tool flag is ignored: the old behaviour cannot be switched by a body field")
    void skipRoadmapIgnoredWithoutTheToolFlag() throws Exception {
      Run run = new Run();

      run.post("{\"question\":\"Por qué falla el coste del producto\",\"skipRoadmap\":true}");

      verify(run.response).setStatus(200);
      assertFalse(fake.to("/graphql").isEmpty());
      assertEquals(1, run.json().getJSONArray("roadmap").length());
    }

    @Test
    @DisplayName("Rate limit: the 11th call of the same user within a minute is a 429 and costs no outbound call")
    void rateLimited() throws Exception {
      for (int i = 0; i < SupportDiagnostics.RATE_LIMIT; i++) {
        Run ok = new Run();
        ok.post(BODY);
        verify(ok.response).setStatus(200);
      }
      int callsBefore = fake.calls.size();

      Run limited = new Run();
      limited.post(BODY);

      verify(limited.response).setStatus(429);
      verify(limited.response).setHeader(eq("Retry-After"), anyString());
      assertEquals(callsBefore, fake.calls.size(), "refused before GitHub or Datadog are asked");
    }

    @Test
    @DisplayName("Body size: a diagnostics body over 1 MB is a 413 (nothing parsed, nothing asked)")
    void bodyTooLarge() throws Exception {
      Run run = new Run();

      run.post("{\"question\":\"" + "x".repeat(SupportConversationsServlet.MAX_BODY_CHARS + 10) + "\"}");

      verify(run.response).setStatus(413);
      assertTrue(fake.calls.isEmpty());
    }

    @Test
    @DisplayName("The server log is read only for the configured environments (here: localhost is not one)")
    void logOnlyInProduction() throws Exception {
      Run run = new Run();
      run.serverName = "localhost";

      run.post(BODY);

      verify(run.response).setStatus(200);
      assertFalse(run.json().has("serverLog"));
      assertTrue(fake.to("/api/v2/logs/events/search").isEmpty());
      assertEquals(1, run.json().getJSONArray("knownErrors").length(), "the rest still works");
    }

    @Test
    @DisplayName("Fail-soft: every part failing is still a 200 with empty parts")
    void failSoft() throws Exception {
      fake.responder = c -> new SupportDiagnostics.Reply(500, "");
      SupportKnownErrors.entries.set(java.util.List.of());
      Run run = new Run();

      run.post(BODY);

      verify(run.response).setStatus(200);
      JSONObject out = run.json();
      assertEquals(0, out.getJSONArray("roadmap").length());
      assertEquals(0, out.getJSONArray("issues").length());
      assertEquals(0, out.getJSONArray("knownErrors").length());
      assertFalse(out.has("serverLog"));
    }

    @Test
    @DisplayName("No question and no context: 200, empty parts; a body that is not JSON: 400")
    void emptyAndBad() throws Exception {
      Run empty = new Run();
      empty.post("{}");
      verify(empty.response).setStatus(200);
      assertEquals(0, empty.json().getJSONArray("issues").length());
      assertTrue(fake.calls.isEmpty());

      Run bad = new Run();
      bad.post("not json");
      verify(bad.response).setStatus(400);
    }
  }
  // -------------------------------------------------------------------------
  // doPost — roadmap (check_roadmap tool, Epic ETP-3504 12-14, flag support-roadmap-tool)
  // -------------------------------------------------------------------------
  @Nested
  @DisplayName("doPost — /roadmap (check_roadmap tool)")
  class DoPostRoadmap {

    private static final String PATH = "/roadmap";
    private static final String BODY = "{\"topic\":\"cuentas financieras en todas las monedas (ARS)\"}";

    private SupportDiagnosticsTest.FakeHttp fake;
    private SupportDiagnostics.Http previousHttp;
    private java.util.function.Supplier<SupportDiagnosticsConfig> previousConfig;

    @BeforeEach
    void installFakes() {
      fake = new SupportDiagnosticsTest.FakeHttp();
      previousHttp = SupportDiagnostics.http;
      previousConfig = SupportDiagnostics.configSource;
      SupportDiagnostics.http = fake;
      SupportDiagnostics.configSource = () -> SupportDiagnosticsTest.ALL_ON;
      SupportRoadmap.resetCache();
      SupportDiagnostics.resetRateLimit();
      fake.responder = c -> {
        if (c.url.contains("/graphql")) {
          return SupportDiagnosticsTest.ok("{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"pageInfo\":"
              + "{\"hasNextPage\":false,\"endCursor\":null},\"nodes\":[{\"content\":{\"title\":\"Multimoneda en cuentas "
              + "bancarias\",\"body\":\"Cuentas en cualquier moneda\"},\"fieldValues\":{\"nodes\":[{\"name\":\"Planned\","
              + "\"field\":{\"name\":\"Status\"}}]}}]}}}}}");
        }
        return SupportDiagnosticsTest.ok("{\"items\":[]}");
      };
    }

    @AfterEach
    void removeFakes() {
      SupportDiagnostics.http = previousHttp;
      SupportDiagnostics.configSource = previousConfig;
      SupportRoadmap.resetCache();
      SupportDiagnostics.resetRateLimit();
    }

    private class Run {
      final StringWriter capture = new StringWriter();
      HttpServletResponse response;
      boolean flagOn = true;
      /** Flag support-user-features: the items matched to a product flag say whether it is on for the user. */
      boolean userFeatures = false;
      /** The BFF's shared secret header ({@link SupportBffAuth#HEADER}); null: the browser's own call, without it. */
      String secret = "bff-secret";

      Run() throws Exception {
        response = mockResponse(capture);
      }

      void post(String body) throws Exception {
        HttpServletRequest request = authenticatedRequest(PATH, body);
        when(request.getHeader(SupportBffAuth.HEADER)).thenReturn(secret);
        try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
             MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
             MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
             MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
          flagsMock.when(() -> SupportFeatureFlags.supportRoadmapTool(any(), any())).thenReturn(flagOn);
          flagsMock.when(() -> SupportFeatureFlags.supportUserFeatures(any(), any())).thenReturn(userFeatures);
          OBDal obDal = mockObDal(dalMock);
          User authUser = mockUser(USER_ID);
          Client authClient = mock(Client.class);
          Organization authOrg = mock(Organization.class);
          when(obDal.get(User.class, USER_ID)).thenReturn(authUser);
          when(obDal.get(Client.class, CLIENT_ID)).thenReturn(authClient);
          when(obDal.get(Organization.class, ORG_ID)).thenReturn(authOrg);
          new SupportConversationsServlet().doPost(request, response);
        }
      }

      JSONObject json() throws Exception {
        return new JSONObject(capture.toString());
      }
    }

    @Test
    @DisplayName("Flag off: 404 as if the endpoint did not exist, and not a single outbound call")
    void flagOff() throws Exception {
      Run run = new Run();
      run.flagOn = false;

      run.post(BODY);

      verify(run.response).setStatus(404);
      assertTrue(fake.calls.isEmpty());
    }

    @Test
    @DisplayName("Only the AI BFF may call it: without its shared secret (the browser's own call) or with a wrong one it is a 403 "
        + "and not a single outbound call; with no secret configured in the core the endpoint does not exist (404)")
    void onlyTheBffMayCall() throws Exception {
      Run missing = new Run();
      missing.secret = null;
      missing.post(BODY);
      verify(missing.response).setStatus(403);

      Run wrong = new Run();
      wrong.secret = "bff-secre";
      wrong.post(BODY);
      verify(wrong.response).setStatus(403);
      Run longer = new Run();
      longer.secret = "bff-secret-and-more";
      longer.post(BODY);
      verify(longer.response).setStatus(403);
      assertTrue(fake.calls.isEmpty());

      SupportDiagnostics.configSource = () -> SupportDiagnosticsConfig.builder().githubToken("ghp_secret")
          .githubRepo("etendo-ai/etendo-ai").roadmapOwner("etendo-ai").roadmapNumber(1).build();
      Run unset = new Run();
      unset.post(BODY);
      verify(unset.response).setStatus(404);
      assertTrue(fake.calls.isEmpty());
    }

    @Test
    @DisplayName("Flag on: 200 with the matching item, its status in plain language and the lookup status")
    void flagOn() throws Exception {
      Run run = new Run();

      run.post(BODY);

      verify(run.response).setStatus(200);
      JSONObject out = run.json();
      assertEquals("found", out.getString("status"));
      assertEquals("Multimoneda en cuentas bancarias", out.getJSONArray("items").getJSONObject(0).getString("titulo"));
      assertEquals("planificado", out.getJSONArray("items").getJSONObject(0).getString("estado"));
    }

    @Test
    @DisplayName("Flag support-user-features: the items matched to a product flag carry flag and enabledForUser (by key or by name); "
        + "off, the answer has neither")
    void itemsCarryTheUsersFeatures() throws Exception {
      SupportUserFeatures.Catalog original = SupportUserFeatures.catalog.get();
      java.util.function.BiFunction<String, String, SupportUserFeatures.Evaluator> originalEvaluators = SupportUserFeatures.evaluators.get();
      SupportUserFeatures.evaluators.set((email, client) -> key -> "sepa-remittances".equals(key));
      fake.responder = c -> c.url.contains("/graphql")
          ? SupportDiagnosticsTest.ok("{\"data\":{\"organization\":{\"projectV2\":{\"items\":{\"pageInfo\":"
              + "{\"hasNextPage\":false,\"endCursor\":null},\"nodes\":["
              + "{\"content\":{\"title\":\"Remesas de cobros y pagos\",\"body\":\"Generar remesas para el banco\"},\"fieldValues\":{\"nodes\":[{\"name\":\"In progress\",\"field\":{\"name\":\"Status\"}}]}},"
              + "{\"content\":{\"title\":\"Historial de Movimiento por Producto (ETP-5908)\",\"body\":\"Movimientos de un producto\"},\"fieldValues\":{\"nodes\":[{\"name\":\"Beta\",\"field\":{\"name\":\"Status\"}}]}}"
              + "]}}}}}")
          : SupportDiagnosticsTest.ok("{\"items\":[]}");
      try {
        Run on = new Run();
        on.userFeatures = true;
        on.post("{\"topic\":\"remesas de cobros\"}");
        verify(on.response).setStatus(200);
        JSONObject remittances = on.json().getJSONArray("items").getJSONObject(0);
        assertEquals("sepa-remittances", remittances.getString("flag"));
        assertTrue(remittances.getBoolean("enabledForUser"));

        SupportRoadmap.resetCache();
        SupportDiagnostics.resetRateLimit();
        Run movements = new Run();
        movements.userFeatures = true;
        movements.post("{\"topic\":\"historial de movimientos de un producto\"}");
        JSONObject history = movements.json().getJSONArray("items").getJSONObject(0);
        assertEquals("product-movements-tab", history.getString("flag"));
        assertFalse(history.getBoolean("enabledForUser"));

        SupportRoadmap.resetCache();
        SupportDiagnostics.resetRateLimit();
        Run off = new Run();
        off.post("{\"topic\":\"remesas de cobros\"}");
        JSONObject plain = off.json().getJSONArray("items").getJSONObject(0);
        assertFalse(plain.has("flag"));
        assertFalse(plain.has("enabledForUser"));
      } finally {
        SupportUserFeatures.evaluators.set(originalEvaluators);
        SupportUserFeatures.catalog.set(original);
      }
    }

    @Test
    @DisplayName("Rate limit, the one of /diagnostics: the 11th call of the same user within a minute is a 429 and costs no call")
    void rateLimited() throws Exception {
      for (int i = 0; i < SupportDiagnostics.RATE_LIMIT; i++) {
        Run ok = new Run();
        ok.post(BODY);
        verify(ok.response).setStatus(200);
      }
      int callsBefore = fake.calls.size();

      Run limited = new Run();
      limited.post(BODY);

      verify(limited.response).setStatus(429);
      verify(limited.response).setHeader(eq("Retry-After"), anyString());
      assertEquals(callsBefore, fake.calls.size());
    }

    @Test
    @DisplayName("Bad requests: no topic, a blank topic and a body that is not JSON are 400; a failing GitHub is still a 200 unavailable")
    void badRequestsAndFailSoft() throws Exception {
      Run none = new Run();
      none.post("{}");
      verify(none.response).setStatus(400);

      Run blank = new Run();
      blank.post("{\"topic\":\"   \"}");
      verify(blank.response).setStatus(400);

      Run bad = new Run();
      bad.post("not json");
      verify(bad.response).setStatus(400);
      assertTrue(fake.calls.isEmpty());

      fake.responder = c -> new SupportDiagnostics.Reply(500, "");
      Run down = new Run();
      down.post(BODY);
      verify(down.response).setStatus(200);
      assertEquals("unavailable", down.json().getString("status"));
    }
  }

  // -------------------------------------------------------------------------
  // doPost — /features
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doPost — /features (my_features tool)")
  class DoPostFeatures {

    private static final String PATH = "/features";

    private SupportDiagnostics.Http previousHttp;
    private java.util.function.Supplier<SupportDiagnosticsConfig> previousConfig;
    private java.util.function.BiFunction<String, String, SupportUserFeatures.Evaluator> previousEvaluators;

    @BeforeEach
    void installFakes() {
      previousHttp = SupportDiagnostics.http;
      previousConfig = SupportDiagnostics.configSource;
      previousEvaluators = SupportUserFeatures.evaluators.get();
      SupportDiagnostics.http = new SupportDiagnosticsTest.FakeHttp();
      SupportDiagnostics.configSource = () -> SupportDiagnosticsTest.ALL_ON;
      SupportUserFeatures.evaluators.set((email, client) -> key -> "sepa-remittances".equals(key));
      SupportDiagnostics.resetRateLimit();
    }

    @AfterEach
    void removeFakes() {
      SupportDiagnostics.http = previousHttp;
      SupportDiagnostics.configSource = previousConfig;
      SupportUserFeatures.evaluators.set(previousEvaluators);
      SupportDiagnostics.resetRateLimit();
    }

    private class Run {
      final StringWriter capture = new StringWriter();
      HttpServletResponse response;
      boolean flagOn = true;
      String secret = "bff-secret";

      Run() throws Exception {
        response = mockResponse(capture);
      }

      void post() throws Exception {
        HttpServletRequest request = authenticatedRequest(PATH, "{}");
        when(request.getHeader(SupportBffAuth.HEADER)).thenReturn(secret);
        try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
             MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
             MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
             MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
          flagsMock.when(() -> SupportFeatureFlags.supportUserFeatures(any(), any())).thenReturn(flagOn);
          OBDal obDal = mockObDal(dalMock);
          User authUser = mockUser(USER_ID);
          Client authClient = mock(Client.class);
          Organization authOrg = mock(Organization.class);
          when(obDal.get(User.class, USER_ID)).thenReturn(authUser);
          when(obDal.get(Client.class, CLIENT_ID)).thenReturn(authClient);
          when(obDal.get(Organization.class, ORG_ID)).thenReturn(authOrg);
          new SupportConversationsServlet().doPost(request, response);
        }
      }

      JSONObject json() throws Exception {
        return new JSONObject(capture.toString());
      }
    }

    @Test
    @DisplayName("Flag off: 404 as if the endpoint did not exist")
    void flagOff() throws Exception {
      Run run = new Run();
      run.flagOn = false;
      run.post();
      verify(run.response).setStatus(404);
    }

    @Test
    @DisplayName("Only the AI BFF may call it: no secret or a wrong one is a 403; with no secret configured in the core it is a 404")
    void onlyTheBffMayCall() throws Exception {
      Run missing = new Run();
      missing.secret = null;
      missing.post();
      verify(missing.response).setStatus(403);

      Run wrong = new Run();
      wrong.secret = "bff-secre";
      wrong.post();
      verify(wrong.response).setStatus(403);

      SupportDiagnostics.configSource = () -> SupportDiagnosticsConfig.builder().githubToken("ghp_secret")
          .githubRepo("etendo-ai/etendo-ai").roadmapOwner("etendo-ai").roadmapNumber(1).build();
      Run unset = new Run();
      unset.post();
      verify(unset.response).setStatus(404);
    }

    @Test
    @DisplayName("Flag on: 200 with the state of every product flag (key, enabled, jira, title) and nothing else")
    void flagOn() throws Exception {
      Run run = new Run();
      run.post();

      verify(run.response).setStatus(200);
      JSONObject out = run.json();
      assertEquals(1, out.length());
      org.json.JSONArray features = out.getJSONArray("features");
      assertEquals(SupportUserFeatures.catalog.get().features.size(), features.length());
      boolean remittances = false;
      for (int i = 0; i < features.length(); i++) {
        JSONObject f = features.getJSONObject(i);
        assertFalse(f.getString("key").startsWith("support-"));
        if ("sepa-remittances".equals(f.getString("key"))) {
          remittances = f.getBoolean("enabled");
        } else {
          assertFalse(f.getBoolean("enabled"), f.getString("key"));
        }
      }
      assertTrue(remittances);
    }

    @Test
    @DisplayName("Rate limit, the one of /roadmap: the 11th call of the same user within a minute is a 429")
    void rateLimited() throws Exception {
      for (int i = 0; i < SupportDiagnostics.RATE_LIMIT; i++) {
        Run ok = new Run();
        ok.post();
        verify(ok.response).setStatus(200);
      }
      Run limited = new Run();
      limited.post();
      verify(limited.response).setStatus(429);
      verify(limited.response).setHeader(eq("Retry-After"), anyString());
    }
  }

  // -------------------------------------------------------------------------
  // doPost — /code-search
  // -------------------------------------------------------------------------

  @Nested
  @DisplayName("doPost — code search")
  class DoPostCodeSearch {

    private static final String PATH = "/code-search";
    private static final String BODY = "{\"query\":\"FinancialAccount currency\"}";

    private SupportDiagnosticsTest.FakeHttp fake;
    private SupportDiagnostics.Http previousHttp;
    private java.util.function.Supplier<SupportDiagnosticsConfig> previousConfig;

    @BeforeEach
    void installFakes() {
      fake = new SupportDiagnosticsTest.FakeHttp();
      previousHttp = SupportDiagnostics.http;
      previousConfig = SupportDiagnostics.configSource;
      SupportDiagnostics.http = fake;
      SupportDiagnostics.configSource = () -> SupportDiagnosticsTest.ALL_ON;
      SupportDiagnostics.resetRateLimit();
      SupportCodeSearch.reset();
      fake.responder = c -> SupportDiagnosticsTest.ok("{\"items\":[{\"path\":\"src/FinancialAccountService.java\","
          + "\"repository\":{\"full_name\":\"etendo-ai/com.etendoerp.go\"},\"text_matches\":[{\"fragment\":"
          + "\"String[] CURRENCIES = {\\\"EUR\\\", \\\"USD\\\", \\\"GBP\\\"};\"}]}]}");
    }

    @AfterEach
    void removeFakes() {
      SupportDiagnostics.http = previousHttp;
      SupportDiagnostics.configSource = previousConfig;
      SupportDiagnostics.resetRateLimit();
      SupportCodeSearch.reset();
    }

    private class Run {
      final StringWriter capture = new StringWriter();
      HttpServletResponse response;
      boolean flagOn = true;
      /** The BFF's shared secret header ({@link SupportBffAuth#HEADER}); null: the browser's own call, without it. */
      String secret = "bff-secret";

      Run() throws Exception {
        response = mockResponse(capture);
      }

      void post(String body) throws Exception {
        HttpServletRequest request = authenticatedRequest(PATH, body);
        when(request.getHeader(SupportBffAuth.HEADER)).thenReturn(secret);
        try (MockedStatic<SecureWebServicesUtils> swsMock = mockValidAuth();
             MockedStatic<OBContext> ctxMock = mockStatic(OBContext.class);
             MockedStatic<OBDal> dalMock = mockStatic(OBDal.class);
             MockedStatic<SupportFeatureFlags> flagsMock = mockStatic(SupportFeatureFlags.class)) {
          flagsMock.when(() -> SupportFeatureFlags.supportCodeSearch(any(), any())).thenReturn(flagOn);
          OBDal obDal = mockObDal(dalMock);
          User authUser = mockUser(USER_ID);
          Client authClient = mock(Client.class);
          Organization authOrg = mock(Organization.class);
          when(obDal.get(User.class, USER_ID)).thenReturn(authUser);
          when(obDal.get(Client.class, CLIENT_ID)).thenReturn(authClient);
          when(obDal.get(Organization.class, ORG_ID)).thenReturn(authOrg);
          new SupportConversationsServlet().doPost(request, response);
        }
      }

      JSONObject json() throws Exception {
        return new JSONObject(capture.toString());
      }
    }

    @Test
    @DisplayName("Flag off: 404 as if the endpoint did not exist, and not a single outbound call")
    void flagOff() throws Exception {
      Run run = new Run();
      run.flagOn = false;

      run.post(BODY);

      verify(run.response).setStatus(404);
      assertTrue(fake.calls.isEmpty());
    }

    @Test
    @DisplayName("Only the AI BFF may call it: without its shared secret (the browser's own call) or with a wrong one it is a 403 "
        + "and not a single outbound call; with no secret configured in the core the endpoint does not exist (404)")
    void onlyTheBffMayCall() throws Exception {
      Run missing = new Run();
      missing.secret = null;
      missing.post(BODY);
      verify(missing.response).setStatus(403);

      Run wrong = new Run();
      wrong.secret = "bff-secre";
      wrong.post(BODY);
      verify(wrong.response).setStatus(403);
      Run longer = new Run();
      longer.secret = "bff-secret-and-more";
      longer.post(BODY);
      verify(longer.response).setStatus(403);
      assertTrue(fake.calls.isEmpty());

      SupportDiagnostics.configSource = () -> SupportDiagnosticsConfig.builder().githubToken("ghp_secret")
          .githubRepo("etendo-ai/etendo-ai").roadmapOwner("etendo-ai").roadmapNumber(1).build();
      Run unset = new Run();
      unset.post(BODY);
      verify(unset.response).setStatus(404);
      assertTrue(fake.calls.isEmpty());
    }

    @Test
    @DisplayName("Flag on: 200 with repo, path and a fragment, from the org-restricted code search")
    void flagOn() throws Exception {
      Run run = new Run();

      run.post(BODY);

      verify(run.response).setStatus(200);
      JSONObject out = run.json();
      assertEquals("found", out.getString("status"));
      assertEquals("src/FinancialAccountService.java", out.getJSONArray("results").getJSONObject(0).getString("path"));
      assertTrue(fake.to("/search/code").get(0).decodedUrl().contains("org:etendo-ai"));
    }

    @Test
    @DisplayName("Structured input: {terms, area} is searched (Spanish terms folded to English) and 200 found; empty terms are a 400; query still works")
    void structuredTerms() throws Exception {
      Run run = new Run();
      run.post("{\"terms\":[\"factura\",\"numero\",\"secuencia\"],\"area\":\"invoice\"}");
      verify(run.response).setStatus(200);
      assertEquals("found", run.json().getString("status"));
      assertTrue(fake.to("/search/code").get(0).decodedUrl().contains("q=invoice documentno sequence org:etendo-ai"),
          fake.to("/search/code").get(0).decodedUrl());

      Run empty = new Run();
      empty.post("{\"terms\":[],\"area\":\"invoice\"}");
      verify(empty.response).setStatus(400);

      Run old = new Run();
      old.post(BODY);
      verify(old.response).setStatus(200);
    }

    @Test
    @DisplayName("Rate limit, the one of /diagnostics: the 11th call of the same user within a minute is a 429 and costs no call")
    void rateLimited() throws Exception {
      for (int i = 0; i < SupportDiagnostics.RATE_LIMIT; i++) {
        Run ok = new Run();
        ok.post(BODY);
        verify(ok.response).setStatus(200);
      }
      int callsBefore = fake.calls.size();

      Run limited = new Run();
      limited.post(BODY);

      verify(limited.response).setStatus(429);
      assertEquals(callsBefore, fake.calls.size());
    }

    @Test
    @DisplayName("Bad requests are 400; a GitHub that refuses the token (403) is a 200 unavailable, never an error")
    void badRequestsAndFailSoft() throws Exception {
      Run none = new Run();
      none.post("{}");
      verify(none.response).setStatus(400);

      Run blank = new Run();
      blank.post("{\"query\":\"  \"}");
      verify(blank.response).setStatus(400);

      Run bad = new Run();
      bad.post("not json");
      verify(bad.response).setStatus(400);
      assertTrue(fake.calls.isEmpty());

      fake.responder = c -> new SupportDiagnostics.Reply(403, "{\"message\":\"Resource not accessible\"}");
      Run down = new Run();
      down.post(BODY);
      verify(down.response).setStatus(200);
      assertEquals("unavailable", down.json().getString("status"));
    }
  }
}
