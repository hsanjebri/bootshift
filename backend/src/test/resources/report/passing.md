## Spring Boot 3.5.16 → 4.1.2

**Result:** builds, with no new test failures

| | Baseline | After |
|---|---|---|
| Tests run | 212 | 212 |
| Failing | 1 | 1 (already failing at baseline) |
| Skipped | 0 | 0 |

### What changed
- Recipe commit `4c1f9e2`, `UpgradeSpringBoot_4_0`: 3 files (+6 −5)
- Recipe commit `9b2e7d4`, `UpgradeSpringBoot_4_1`: 1 file (+1 −1)
- Agent commits: none

<details><summary>Files in `4c1f9e2`</summary>

| File | Change | + | − |
|---|---|---|---|
| `pom.xml` | modify | 3 | 3 |
| `src/main/resources/application.properties` | modify | 2 | 1 |
| `src/main/java/com/example/Api.java` → `src/main/java/com/example/web/Api.java` | rename | 1 | 1 |

</details>

<details><summary>Files in `9b2e7d4`</summary>

| File | Change | + | − |
|---|---|---|---|
| `pom.xml` | modify | 1 | 1 |

</details>

### Review guards
Deterministic checks on the final diff, run in code.

| Severity | Rule | File | Finding |
|---|---|---|---|
| Info | `test-changed` | `src/test/java/com/example/ApiTest.java` | Changes a test. |
| Info | `dependency-added` | `pom.xml` | Adds dependency org.springframework.boot:spring-boot-jackson2. |

### Review by hand
Behavior changes the build cannot detect.

- **Jackson 3 writes dates as ISO strings**: Clients that parse timestamps may break. Seen in `src/main/java/com/example/Order.java`.

### Not verified
- Tests that use Testcontainers do not run in the sandbox.

### Run details
- Duration: 12m 34s
- Repair iterations: 0
- Model usage: none
- Bootshift: 0.1.0
- Recipes: rewrite-maven-plugin 6.46.1, rewrite-spring 6.37.1

Bootshift never merges a pull request. Review it like any other change.
