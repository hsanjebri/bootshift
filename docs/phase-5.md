# Phase 5: pull requests

**Goal (README section 19):** GitHub App auth, branch push, PR body, draft PRs and allowlist
enforcement.

**Done when:** a real PR opens on a test repo, explains every change and has CI passing.

**State:** built. The unit tests pass locally, and the database and API tests run in CI. A real
PR on a test repository has **not been opened yet**: that needs Docker for the sandbox builds and
the GitHub App installed on a test repository. So the phase is not marked done.

GitHub App auth (the manifest flow behind **Connect GitHub**) and the allowlist were pulled
forward into Phase 1.

## What was built

The work landed as three stacked pull requests, one feature each:

| Piece | Where | PR |
|---|---|---|
| Review guards: deterministic checks on the final diff | `backend/.../guard/ReviewGuards.java` | #1 |
| `guard_finding` table and Guards card on the run page | `V5__guard_findings.sql`, `run-detail-page` | #1 |
| PR title and body from the run report | `backend/.../report/PullRequestBody.java` | #2 |
| Push of the Bootshift branch, never forced | `backend/.../git/GitPush.java` | #3 |
| Scoped write token; open or update the PR | `backend/.../github/GitHubApp.java` | #3 |
| Push and PR stage, `pr_url`, `PULL_REQUEST_OPENED` | `backend/.../pipeline/RealMigrationPipeline.java` | #3 |
| PR link on the run page | `run-detail-page` | #3 |

## How a run ends now

After verify (README section 6, stages 7 and 8):

1. **Review guards** read every changed file before and after the run and record findings:
   - **Refused (`BLOCK`):** changes under `.github/`, `.git/` or the Maven wrapper; symlinks;
     new Maven repositories; build plugins that run code (`exec`, `antrun`, `gmavenplus`,
     `groovy`, `frontend`); and values that look like secrets. The value itself is never
     stored or echoed.
   - **Draft only (`DRAFT`):** a test deleted or moved out of the test sources, test methods
     removed, `@Disabled` or `@Ignore` added, or tests skipped.
   - **Review (`REVIEW`):** assertions removed, test methods replaced, unreadable files.
   - **Listed (`INFO`):** changed tests and new dependencies.
2. **Nothing is pushed** when a guard refuses the diff, GitHub is not connected, the repository
   left the allowlist since the run started, or the recipes changed nothing. The run ends as
   `DRAFT` with the reason.
3. Otherwise Bootshift renders the PR body, asks GitHub for a **fresh token limited to this one
   repository** (`contents: write`, `pull_requests: write`), pushes
   `bootshift/spring-boot-4`, and opens the PR:
   - **ready** (`PR_OPENED`) when nothing fails that passed at baseline and no guard asks for a
     draft;
   - **draft** (`DRAFT`) otherwise, with the reasons at the top of the body.
4. The run stores `pr_url`, emits `PULL_REQUEST_OPENED`, and the run page links to the PR.

Repair is still simulated until Phase 4: a run whose build does not pass goes through `REPAIR`
(labelled `[simulated]`) and then opens a draft PR that lists what is left.

## The PR body

It follows the format in README section 6:

- the versions, and a result line with tests run, failing and skipped before and after;
- new failures and failures the upgrade fixed;
- each recipe commit with its file count and a collapsible file table;
- the guard findings with their severity;
- "Review by hand" risks from the scanner, and what was not verified;
- run details: duration, Bootshift and recipe versions.

Snapshots of three cases (passing, new failures with a draft guard, not built) are in
`backend/src/test/resources/report/`. To update them after an intended change, run
`./mvnw test -Dtest=PullRequestBodyTest -Dsnapshots.update=true` and review the diff.

## Safety decisions

| Decision | Why |
|---|---|
| The token is requested only after the last sandbox build | No container can ever see it (README section 13) |
| One token per push, scoped to one repository, not cached | A leaked token can touch nothing else and expires within an hour |
| Only `refs/heads/bootshift/spring-boot-4` is pushed | Bootshift-only branch prefix; branch protection untouched |
| The push is never forced | A person's fixes on an earlier Bootshift branch are never overwritten; the run says to merge or close the earlier PR and delete the branch |
| The allowlist is checked again before the push | A repository removed during a run is not written to |
| An open PR from the same branch is updated, not duplicated | GitHub allows one PR per head and base |
| Its draft state is not changed | The REST API cannot turn a ready PR back into a draft; a reviewer's choice stands |
| Where drafts are refused, the PR is ready and titled `[Draft] …` | Private repositories on some GitHub plans do not support drafts |
| Repository text in the body is escaped | Paths, test names and messages cannot break tables, inject HTML or `@mention` anyone |
| The body is capped at 60,000 characters | GitHub rejects bodies over 65,536 |
| Bootshift never merges | README non-negotiable |

## Evidence

| Check | Result |
|---|---|
| `PullRequestBodyTest` (3 snapshots, escaping, size cap, durations) | Pass |
| `GitPushTest` (shallow clone push, re-push, no overwrite, other branch refused, no token on disk) | Pass |
| `GitHubAppTest` (token scope, open draft, update existing, draft fallback, errors without token) | Pass |
| `ReviewGuardsTest` (13 cases) | Pass |
| `ArchitectureTest`: `report` and `guard` cannot reach `github`, `run` or `pipeline` | Pass |
| CI on #1, #2 and #3: Backend (Java 25) and Frontend (Angular 22) | Pass |
| A real PR on a test repository | **Not run yet** |

## Limits and open items

- **Real PR still to open.** Run `simple-web` against a test repository with the app installed,
  check the PR explains every change, and record the result here.
- A test method renamed while the count stays the same is flagged for review, not forced to a
  draft. Without comparing method bodies, a rename looks the same as one test deleted and
  another added.
- If a recipe legitimately updates the Maven wrapper, the protected-path guard refuses the diff.
  Watch for this in the end-to-end run.
- A rerun after an earlier Bootshift PR was merged or closed needs the old branch deleted first,
  because the push is never forced.
- Agent commits, repair iterations and model usage show as none until Phase 4.
