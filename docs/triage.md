# Issue triage

How issues are handled. The target is a first response within 3 working days; there is no SLA ([support](../SUPPORT.md)).

## Labels

| Label | Meaning |
|---|---|
| `triage` | New, not looked at or not yet confirmed. Added by the issue forms. |
| `bug` | Something does not work as documented. |
| `quickstart` | A quickstart report from a tester. |
| `enhancement` | A feature request. |

The labels must exist in the repository for the forms to apply them.

## Flow

1. **Triage.** Read the report, ask for missing details, and check [known limitations](known-limitations.md) and existing issues.
2. **Confirmed.** The problem is reproduced or otherwise verified. Remove `triage`.
3. **Fix with a regression test.** Every bug fix gets a test that fails without the fix, and the docs are updated in the same change ([AGENTS.md](../AGENTS.md)).
4. **Released in version X.** Name the release that contains the fix in the issue, then close it.

A report that will not be fixed is closed with the reason; if it is a limitation, add it to [known limitations](known-limitations.md).

## Quickstart reports

Quickstart reports feed [docs/testers/results.md](testers/results.md). Copy only what the tester wrote, link the issue, and record what changed because of it. Never estimate or fill in a missing number.

## Security

Security reports do not go through issues. They follow [SECURITY.md](../SECURITY.md). If one is filed as a public issue, move it to a private report and remove the details.
