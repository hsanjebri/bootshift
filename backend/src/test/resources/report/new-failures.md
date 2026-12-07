## Spring Boot 3.5.16 → 4.1.2

**Result:** builds, but 1 test fails that passed before

| | Baseline | After |
|---|---|---|
| Tests run | 40 | 39 |
| Failing | 0 | 1 (1 new) |
| Skipped | 0 | 0 |

**New failures:**
- `com.example.OrderApiTest#rejectsMissingQuantity` (test): Status expected:&lt;200&gt; but was:&lt;400&gt;

### Why this is a draft
- 1 test fails that passed before the upgrade.
- A review guard requires a draft; see Review guards.

### What changed
- Recipe commit `4c1f9e2`, `UpgradeSpringBoot_4_0`: 1 file (+3 −3)
- Recipe `UpgradeSpringBoot_4_1` did not finish (timed out)
- Agent commits: none

<details><summary>Files in `4c1f9e2`</summary>

| File | Change | + | − |
|---|---|---|---|
| `pom.xml` | modify | 3 | 3 |

</details>

### Review guards
Deterministic checks on the final diff, run in code.

| Severity | Rule | File | Finding |
|---|---|---|---|
| Draft only | `test-disabled` | `src/test/java/com/example/OrderApiTest.java` | Adds &#64;Disabled to a test. |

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
