#!/usr/bin/env bash
# scripts/sonar-base-branch.sh
#
# The base a PR-mode analysis compares against, before and after run-sonar.sh runs the scanner.
# run-sonar.sh passes the base as a bare name (sonar.pullrequest.base=develop): the server knows
# no origin/ prefix. SonarQube's GitScmProvider.resolveTargetRef resolves that name to
# refs/heads/<name> before refs/remotes/origin/<name>, so a stale local develop moved the merge base
# back and code already in develop counted as new (ETP-6067). Unless CIRCLECI=true: then it tries
# origin first. run-sonar.sh therefore runs the PR-mode scanner with CIRCLECI=true and without CI
# (ETP-6608; CI=true as well would make the scanner take the run for a CircleCI build), and the
# local branch no longer decides the merge base. --verify checks, after the scan, that it did not.
# Mirrored verbatim in etendo_schema_forge and com.etendoerp.go: edit it in one and sync.
#
# Usage: scripts/sonar-base-branch.sh <base-ref>
#   Before the scan. Prints the base Sonar will read: "==> Sonar base: <ref> @ <sha> (<date>)".
#   origin/<name>  Sonar reads origin/<name>; the local <name> is tidied up when it can be:
#                    no local branch, or the same commit   nothing to do
#                    only behind                           fast-forwarded to origin/<name>, as already
#                                                          fetched (git fetch from the repo itself)
#                    behind while checked out              left as it is, with a note: git cannot move
#                                                          a checked-out branch, and Sonar does not
#                                                          read it
#                    ahead or diverged                     left as it is, with a warning naming its
#                                                          extra commits: Sonar does not read it either,
#                                                          so it does not stop the push
#   anything else  (a commit, a local branch) left alone
#   Exit: 0 always for an origin/<name> that exists · 2 bad usage
#
# Usage: scripts/sonar-base-branch.sh --verify <base-ref> <scanner-log>
#   After the scan. For an origin/<name> base, compares every "Merge base sha1: <sha>" the scanner
#   logged (INFO in sonar-scanner-engine 25.1) with `git merge-base HEAD origin/<name>`. A missing
#   line or another commit means the scanner no longer reads origin first under CIRCLECI=true, so
#   the analysis may count code already in <name> as new.
#   Exit: 0 they match, or the base is not an origin branch · 1 they differ or the line is missing
#   · 2 bad usage

set -euo pipefail

usage() {
  echo "usage: $0 <base-ref>" >&2
  echo "       $0 --verify <base-ref> <scanner-log>" >&2
  exit 2
}
describe() { git log -1 --format='%h (%cs)' "$1"; }

verify() {
  local base_ref="$1" log="$2" name expected logged sha
  case "$base_ref" in
    origin/?*) ;;
    *)
      echo "==> Sonar merge base: not checked, $base_ref is not an origin branch"
      return 0
      ;;
  esac
  name="${base_ref#origin/}"
  expected="$(git merge-base HEAD "$base_ref" || echo none)"
  logged="$(grep -oE 'Merge base sha1: [0-9a-f]{40}' "$log" | sed 's/.*: //' | sort -u || true)"

  if [ -n "$logged" ] && [ "$logged" = "$expected" ]; then
    echo "==> Sonar merge base: $(describe "$expected"), the merge base of HEAD and $base_ref"
    return 0
  fi
  if [ -z "$logged" ]; then
    echo "ERROR: the scanner did not log 'Merge base sha1: <sha>', so there is no telling which $name it compared against."
  else
    for sha in $logged; do
      [ "$sha" = "$expected" ] && continue
      echo "ERROR: the scanner took $(describe "$sha" 2>/dev/null || echo "$sha") as the merge base, but the merge base of HEAD and $base_ref is $(describe "$expected" 2>/dev/null || echo "$expected")."
    done
  fi
  echo "run-sonar.sh runs it with CIRCLECI=true so that it reads $base_ref before the local $name (ETP-6608);"
  echo "this scanner no longer does, and the analysis may count code already in $name as new."
  echo "Until run-sonar.sh is fixed, bring the local $name level with $base_ref where it is checked out:"
  echo "  git merge --ff-only $base_ref"
  return 1
}

if [ "${1:-}" = "--verify" ]; then
  if [ $# -ne 3 ] || [ -z "$2" ] || [ ! -f "$3" ]; then usage; fi
  verify "$2" "$3"
  exit $?
fi

if [ $# -ne 1 ] || [ -z "$1" ]; then usage; fi
BASE_REF="$1"

case "$BASE_REF" in
  origin/?*) ;;
  *)
    echo "==> Sonar base: $BASE_REF @ $(describe "$BASE_REF")"
    exit 0
    ;;
esac

NAME="${BASE_REF#origin/}"
REMOTE="$(git rev-parse --verify "refs/remotes/$BASE_REF^{commit}")"
LOCAL="$(git rev-parse --verify --quiet "refs/heads/$NAME^{commit}" || true)"

if [ -z "$LOCAL" ]; then
  echo "==> Sonar base: $BASE_REF @ $(describe "$REMOTE") (no local $NAME, so Sonar reads origin's)"
  exit 0
fi
if [ "$LOCAL" = "$REMOTE" ]; then
  echo "==> Sonar base: $NAME @ $(describe "$REMOTE")"
  exit 0
fi

if git merge-base --is-ancestor "$LOCAL" "$REMOTE"; then
  # git fetch refuses to move a branch checked out in any worktree, and moves it only forward.
  if git fetch --quiet --no-tags --no-prune --no-write-fetch-head . "refs/remotes/$BASE_REF:refs/heads/$NAME" 2>/dev/null; then
    echo "==> Sonar base: $NAME @ $(describe "$REMOTE"), fast-forwarded from $(describe "$LOCAL")"
    exit 0
  fi
  echo "==> Sonar base: $BASE_REF @ $(describe "$REMOTE") (ETP-6608: Sonar reads origin's)"
  echo "    The local $NAME, at $(describe "$LOCAL"), is behind but checked out, so it stays as it is."
  exit 0
fi

echo "==> Sonar base: $BASE_REF @ $(describe "$REMOTE") (ETP-6608: Sonar reads origin's)"
echo "WARNING: the local $NAME, at $(describe "$LOCAL"), has $(git rev-list --count "$REMOTE..$LOCAL") commit(s) that $BASE_REF lacks."
echo "Sonar does not read them. Push them, or, when you do not need them, drop them with:"
echo "  git branch -f $NAME $BASE_REF"
exit 0
