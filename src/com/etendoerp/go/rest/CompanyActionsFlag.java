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
package com.etendoerp.go.rest;

import com.etendoerp.go.featureflags.FeatureFlagContext;
import com.etendoerp.go.featureflags.GoFeatureFlags;
import com.etendoerp.go.common.GoAccountResolver;

/**
 * ETP-6733 — the one gate of the {@value GoFeatureFlags#FLAG_COMPANY_ACTIONS} flag. Retiring the
 * flag is a grep for this class; never evaluate the key anywhere else.
 * <p><b>Per account, per request.</b> Evaluated for the {@code ETGO_ACCOUNT} email of the caller:
 * the authenticated account of a {@code /sws/go} request, or the account of the request user
 * ({@link GoAccountResolver#currentAccountEmail()}) on the NEO webhooks. No account or a failed
 * lookup reads <b>off</b>. Never cached in a static: a targeting change applies to the next request.
 * <p><b>Toggle points.</b> {@code EtendoGoJwtServlet} refuses
 * {@code /company-invitations/mine/accept|decline} and {@code /companies/rename|leave};
 * {@code CompanyInvitationService.revokeInvitation} refuses the revoke, and
 * {@code CompanyInvitationService.resendInvitation} does not resend a {@code REVOKED} invitation.
 * Every refusal is {@code 403} with code {@value #CODE_FEATURE_DISABLED}. With the flag off the
 * invitation is accepted from its email link, as before ETP-6733. What is not gated: the member
 * filter (an unaccepted invitee is not a member), the seat rule of the user count and the HubSpot
 * invitee rule are fixes, not features.
 */
public final class CompanyActionsFlag {

  /** The {@code error.code} of the refusal a gated request answers while the flag is off. */
  public static final String CODE_FEATURE_DISABLED = "feature_disabled";

  /** The message of that refusal. */
  public static final String MESSAGE_DISABLED = "This action is not available for this account";

  private CompanyActionsFlag() {
  }

  /**
   * Whether the in-app company actions are offered to the given account. Never throws: an
   * unconfigured flag, an unreachable control plane and any evaluation error read {@code false}.
   *
   * @param accountEmail
   *     the {@code ETGO_ACCOUNT} email of the caller, or {@code null}
   * @return {@code true} only when the flag positively resolves true for that account
   */
  public static boolean isEnabledFor(String accountEmail) {
    return GoFeatureFlags.isEnabled(GoFeatureFlags.FLAG_COMPANY_ACTIONS,
        FeatureFlagContext.forAccount(accountEmail));
  }

  /**
   * {@link #isEnabledFor(String)} for the account of the user making the request.
   *
   * @return {@code true} only when the flag positively resolves true for that account
   */
  public static boolean isEnabledForCurrentUser() {
    return isEnabledFor(GoAccountResolver.currentAccountEmail());
  }
}
