#!/usr/bin/env bash
# scripts/check-git-conventions.sh
#
# The git-conventions job of PR Guards (ETP-6619): checks a PR's branch name, title and commit
# messages against .githooks/lib/git-conventions.sh, the same rules the commit-msg and pre-push
# hooks apply. It replaces Git Police, without its container or bot token, and never closes the PR:
# it only fails the check.
#
# Usage:
#   scripts/check-git-conventions.sh <base-ref> <head-ref> <branch> <target> <title>
#   scripts/check-git-conventions.sh origin/develop HEAD feature/ETP-1234 develop "Feature ETP-1234: …"
#
# Exit: 0 all good · 1 one or more problems (each printed as a GitHub ::error::)
#
# Skipped, as Git Police skipped them: the daily cut (mergeblock/*), whose commits were checked in
# their own PRs, and the main → develop back-merge (branch main).
# Stricter than the commit-msg hook: a commit that git squashes away locally (fixup!, squash!,
# amend!) or a non-merge commit titled "Merge …" fails, because on a PR it reaches the base branch
# as it is. Merge commits are found by their
# parent count, never by the word "Merge" in the message.

set -uo pipefail

BASE="${1:?usage: check-git-conventions.sh <base-ref> <head-ref> <branch> <target> <title>}"
HEAD_REF="${2:?}"
BRANCH="${3:?}"
TARGET="${4:?}"
TITLE="${5-}"

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../.githooks/lib/git-conventions.sh
. "$SCRIPT_DIR/../.githooks/lib/git-conventions.sh"

case "$BRANCH" in
  main|mergeblock/*)
    echo "Skipped: $BRANCH -> $TARGET is a back-merge or a daily cut; its commits were checked in their own PRs."
    exit 0
    ;;
esac

FAILED=0
fail() { echo "::error::$1"; FAILED=1; }

problem="$(branch_problem "$BRANCH" "$TARGET")"
if [ -n "$problem" ]; then
  fail "Branch: $problem. Open the PR from a branch named after its Jira task."
else
  echo "Branch OK: $BRANCH -> $TARGET"
fi

problem="$(pr_title_problem "$TITLE")"
if [ -n "$problem" ]; then
  fail "PR title '$TITLE': $problem. Edit the title; the check runs again on its own."
else
  echo "Title OK: $TITLE"
fi

MSG_FILE="$(mktemp)"
trap 'rm -f "$MSG_FILE"' EXIT
CHECKED=0
for sha in $(git rev-list --no-merges --reverse "${BASE}..${HEAD_REF}"); do
  git log -1 --format=%B "$sha" > "$MSG_FILE"
  subject="$(head -1 "$MSG_FILE")"
  CHECKED=$((CHECKED + 1))
  case "$subject" in
    "Merge "*|"fixup! "*|"squash! "*|"amend! "*)
      problem="git did not squash it away; rebase it into a real commit" ;;
    *)
      problem="$(commit_message_problem "$MSG_FILE")" ;;
  esac
  if [ -n "$problem" ]; then
    fail "Commit ${sha:0:12} '$subject': $problem. Reword it (git rebase -i, then reword)."
  fi
done
echo "Commits checked: $CHECKED (merge commits skipped)"

if [ "$FAILED" -ne 0 ]; then
  echo "The PR does not follow the Etendo conventions (.githooks/lib/git-conventions.sh)."
  exit 1
fi
echo "OK: branch, title and commits follow the Etendo conventions."
