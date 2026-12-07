# Phase 3: scan and recipes

**Goal (README section 19):** project scanner, eligibility rules, the `RecipeEngine`, the recipe
commit, baseline comparison, and "Review by hand" detection.

**Done when:** a fixture goes from clone through recipe to a correct comparison report, with no AI
involved.

**State:** built. The unit and API tests pass locally or run in CI. The end-to-end check below
needs Docker and has **not run yet**, so the phase is not marked done.

## What was built

| Piece | Where |
|---|---|
| POM reader (StAX, no DTDs or external entities, 2 MB cap) | `backend/.../scan/Pom.java` |
| Scanner: eligibility, modules, starters, Docker tests, risks, difficulty | `backend/.../scan/ProjectScanner.java` |
| Recipe commits as `Bootshift`, never running repository hooks; size-capped diffs | `backend/.../git/WorkingCopy.java` |
| `rewrite:runNoFork` in the sandbox with pinned versions | `backend/.../recipe/RecipeEngine.java` |
| Comparison with the baseline by fingerprint | `backend/.../build/BaselineComparison.java` |
| Real scan, recipe and verify stages | `backend/.../pipeline/RealMigrationPipeline.java` |
| `scan_result`, `recipe_step` and `change` tables | `V4__scan_and_recipes.sql` |
| `GET /api/v1/runs/{id}/report` and `/diff` | `RunController`, `RunReport` |
| Scan, Recipes, Before and after, Review by hand cards and a diff viewer | `run-detail-page` |

## How a run goes now

1. Clone and baseline, as in Phase 2.
2. **Scan.** Refuses Gradle, Kotlin, Boot 4 or later, Boot below 3, Java below 17, and an
   unreadable POM, with a reason (`NOT_ELIGIBLE`). Boot 3.0 to 3.4 is allowed but marked
   experimental. Records modules, starters, Docker-based tests, risks and a difficulty.
3. **Recipes.** Two steps, each one Maven run in the sandbox and one commit:
   `org.openrewrite.java.spring.boot4.UpgradeSpringBoot_4_0` (rewrite-spring 6.37.1), then
   `dev.bootshift.UpgradeSpringBoot_4_1` from `recipe/bootshift-boot-4-1.yml`. The recipe list
   ships in the jar and is written to `.bootshift/rewrite.yml` only while its step runs. Recipes
   are resolved through the proxy; Bootshift bundles none (README section 3).
4. **Verify.** `mvn verify` again, compared with the baseline by fingerprint: new, fixed and still
   failing. A failure that existed at baseline does not count against the upgrade.
5. A clean comparison goes to `REVIEW` and ends at `PR_OPENED` (simulated until Phase 5).
   Anything else goes to `REPAIR` and ends as `DRAFT` (simulated until Phase 4).

## Evidence

- `ProjectScannerTest` (9): `simple-web` and `security-chain` are eligible with the expected
  versions, starters and risks; Gradle, Kotlin, Boot 4, Boot 2, Java 11, an unknown Boot version,
  an unreadable POM and a POM with a DOCTYPE are refused; Boot 3.4 is marked experimental.
- `WorkingCopyTest` (4): commits are authored by Bootshift with correct per-file stats,
  `target/` and `.bootshift/` are never committed, a failing `pre-commit` hook is not run, and long
  diffs are cut.
- `RecipeEngineTest` (5): exact Maven arguments and pinned versions; the recipe list exists only
  during its step; the jar's list matches `recipe/bootshift-boot-4-1.yml`.
- `BaselineComparisonTest` (4): old failures pass, new ones do not, compiler errors win, and an
  unfinished build never passes.
- `RecipeStoreTest`, `RunReportApiTest`: the V4 tables and the report API. These need Postgres
  (Testcontainers) and run in CI.
- Dashboard: `run-detail-page.spec.ts` and `report.model.spec.ts`.

**Still to run** (`RecipeEndToEndTest`, opt-in with `BOOTSHIFT_E2E=true`, needs Docker and the
dev proxy): `simple-web` through clone, baseline, scan, both recipe steps and verify. Phase 0 found
that the recipes leave one test failing in this fixture, so the expected result is
`NEW_FAILURES` with exactly one new `TEST` failure, the same number of tests run, and
`<version>4.1.2</version>` in the POM. Record the result here when it has run.

## Findings

- **A user-level `core.autocrlf=true` marked every file as changed.** JGit applies it at
  checkout, so on Windows the first recipe commit rewrote every line ending. The clone now checks
  out only after it sets `core.autocrlf=false` on the working copy.
- **A shallow clone's parent commit is not parsed.** Per-file stats compared against an
  unparsed parent and reported every file as added. The commit and its parent are now parsed with
  a `RevWalk` first.

## Data model change (README section 9)

`change.diff_stats` is split into `insertions` and `deletions`, with `commit_sha`, `old_path`
and `change_type` added, so a report can say which commit touched which file. Two tables are new:
`scan_result` and `recipe_step`. README section 9 is updated to match.

## Limits and open items

- Risk detection is a few source patterns (Jackson 3 dates and null primitives, Spring 7
  validation). It lists files to check; it does not prove a problem exists.
- A recipe step that fails stops the run as `FAILED`. Retrying a step is not supported.
- The diff is capped at 5 MB, and the dashboard shows the first 4,000 lines.
- "Not verified" lists Docker-based tests as a scan result. It does not yet list individual
  skipped tests from the build.
