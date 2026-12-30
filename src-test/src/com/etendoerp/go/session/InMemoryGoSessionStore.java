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
 * All portions are Copyright (C) 2026 FUTIT SERVICES, S.L
 * All Rights Reserved.
 * Contributor(s): Futit Services S.L.
 * *************************************************************************
 */
package com.etendoerp.go.session;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * In-memory {@link GoSessionStore} for unit tests, so {@link GoSessionService} and the servlets that
 * use it run without a database. Support class: it holds no test.
 */
public final class InMemoryGoSessionStore implements GoSessionStore {

  final List<GoSessionRecord> records = new ArrayList<>();
  boolean rejectNextRotation;
  int touchCount;

  @Override
  public void save(GoSessionRecord sessionRecord) {
    records.add(sessionRecord);
  }

  @Override
  public void update(GoSessionRecord sessionRecord) {
    // Records are held by reference, so mutations are already visible; no-op for the fake.
  }

  @Override
  public synchronized boolean touchExpiresAt(String sessionId, Instant expectedExpiresAt,
      Instant nextExpiresAt) {
    touchCount++;
    GoSessionRecord sessionRecord = records.stream()
        .filter(candidate -> sessionId.equals(candidate.getId()))
        .findFirst()
        .orElse(null);
    if (sessionRecord == null || sessionRecord.isRevoked()
        || !expectedExpiresAt.equals(sessionRecord.getExpiresAt())) {
      return false;
    }
    if (!sessionRecord.getAbsoluteExpiresAt().isAfter(Instant.now())) {
      return false;
    }
    sessionRecord.setExpiresAt(nextExpiresAt);
    return true;
  }

  @Override
  public synchronized boolean rotateAtomically(GoSessionRecord current,
      GoSessionRecord successor) {
    if (rejectNextRotation) {
      rejectNextRotation = false;
      current.setRevoked(true);
      return false;
    }
    if (current.isRevoked()) {
      return false;
    }
    current.setRevoked(true);
    records.add(successor);
    return true;
  }

  @Override
  public GoSessionRecord findByTokenHash(String sessionTokenHash) {
    return records.stream()
        .filter(r -> sessionTokenHash != null && sessionTokenHash.equals(r.getSessionTokenHash()))
        .findFirst()
        .orElse(null);
  }

  @Override
  public GoSessionRecord findByRefreshTokenHash(String refreshTokenHash) {
    return records.stream()
        .filter(r -> refreshTokenHash != null && refreshTokenHash.equals(r.getRefreshTokenHash()))
        .findFirst()
        .orElse(null);
  }

  @Override
  public GoSessionRecord findByRotatedFromId(String sessionId) {
    return records.stream()
        .filter(r -> sessionId != null && sessionId.equals(r.getRotatedFromId()))
        .findFirst()
        .orElse(null);
  }

  @Override
  public synchronized int revokeAllActiveForAccount(String accountId) {
    return revokeActive(accountId, null);
  }

  @Override
  public synchronized int revokeAllActiveForAccountExcept(String accountId,
      String keepSessionId) {
    return revokeActive(accountId, keepSessionId);
  }

  private int revokeActive(String accountId, String keepSessionId) {
    int revoked = 0;
    for (GoSessionRecord candidate : records) {
      if (accountId != null && accountId.equals(candidate.getAccountId())
          && !candidate.isRevoked() && !candidate.getId().equals(keepSessionId)) {
        candidate.setRevoked(true);
        revoked++;
      }
    }
    return revoked;
  }
}
