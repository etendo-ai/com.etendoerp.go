#!/usr/bin/env bash
# .githooks/lib/git-conventions.sh
#
# The Etendo commit, branch and PR title conventions (the rules Git Police enforced until it was
# removed), in one place: the commit-msg and pre-push hooks check them locally, and the
# git-conventions job of PR Guards (scripts/check-git-conventions.sh) checks them on the PR, where
# hooks cannot be skipped and the PR title is known (ETP-6619).
# com.etendoerp.go and etendo_schema_forge keep identical copies of this file and of the script.
#
#   commit_message_problem <message file>  why the message breaks the convention, or nothing
#   branch_problem <branch> <target>       why the branch breaks the convention, or nothing
#   pr_title_problem <title>               why the PR title breaks the convention, or nothing
#
# Commit: "Feature|Epic|Hotfix ABC-1234: …", or "Issue #42: …" with the Jira key in the body; the
# first line at most 80 characters. Branch: feature/, epic/ or hotfix/ plus the ticket (optionally
# "-Y26" for a backport, "#42-" for a hotfix with a GitHub issue), or mergeblock/* (the daily cut:
# mergeblock/ABC-1234, or the cut jobs' mergeblock/auto-… and mergeblock/manual-…). Only
# hotfix/* and mergeblock/* may target main (check-branch-policy in pr-guards.yml). PR title: the
# commit prefix, without the characters that broke Git Police's tooling (quotes, backslash, $ …).

GIT_CONVENTION_TICKET='[A-Z]{2,4}-[0-9]{1,4}'

commit_message_problem() {
  local file="$1" subject
  subject="$(grep -v '^#' "$file" | sed '/^[[:space:]]*$/d' | head -1)"
  case "$subject" in
    "Merge "*|"fixup! "*|"squash! "*|"amend! "*) return 0 ;;   # made by git, or squashed away
  esac
  if [ "${#subject}" -gt 80 ]; then
    echo "its first line has ${#subject} characters, the limit is 80"
  elif printf '%s' "$subject" | grep -qE "^(Feature|Epic|Hotfix) ${GIT_CONVENTION_TICKET}: [^ ]"; then
    return 0
  elif printf '%s' "$subject" | grep -qE '^Issue #[0-9]{1,6}: [^ ]'; then
    grep -v '^#' "$file" | awk 'seen { print } /[^[:space:]]/ && !seen { seen = 1 }' \
      | grep -qE "$GIT_CONVENTION_TICKET" \
      || echo "an 'Issue #N:' commit needs its Jira key (ETP-1234) in the body"
  else
    echo "its first line must start with 'Feature ETP-1234: ', 'Epic ETP-1234: ', 'Hotfix ETP-1234: ' or 'Issue #42: '"
  fi
}

branch_problem() {
  local branch="$1" target="$2" t="$GIT_CONVENTION_TICKET"
  case "$branch" in ""|main) return 0 ;; esac
  if [ "$target" = "main" ]; then
    case "$branch" in
      hotfix/*|mergeblock/*) ;;
      *) echo "$branch cannot target main: only hotfix/* and mergeblock/* can"; return 0 ;;
    esac
  fi
  [ "$branch" = develop ] && return 0
  printf '%s' "$branch" | grep -qE \
    "^(feature|epic)/${t}(-Y[0-9]{2})?$|^hotfix/(#[0-9]{1,6}-)?${t}(-Y[0-9]{2})?$|^mergeblock/.+$" \
    || echo "$branch is not feature/ETP-1234, epic/ETP-1234, hotfix/#42-ETP-1234 or mergeblock/ETP-1234"
}

# Characters a PR title must not hold: they broke the scripts that read titles (Git Police closed
# the PR for them). Matched as substrings, so the multibyte ones work in any locale.
GIT_CONVENTION_TITLE_BANNED=('"' "'" '`' '$' '\' $'\t' '°' '©' '®' '¿' '¡' '•')

pr_title_problem() {
  local title="$1" c
  for c in "${GIT_CONVENTION_TITLE_BANNED[@]}"; do
    case "$title" in
      *"$c"*) echo "it contains a character that is not allowed in a PR title: [${c/$'\t'/tab}]"; return 0 ;;
    esac
  done
  printf '%s' "$title" | grep -qE "^(Feature|Epic|Hotfix) ${GIT_CONVENTION_TICKET}: [^ ]|^Issue #[0-9]{1,6}: [^ ]" \
    || echo "it must start with 'Feature ETP-1234: ', 'Epic ETP-1234: ', 'Hotfix ETP-1234: ' or 'Issue #42: '"
}
