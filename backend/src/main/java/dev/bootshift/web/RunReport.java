package dev.bootshift.web;

import java.util.List;

import org.jspecify.annotations.Nullable;

import dev.bootshift.build.BaselineComparison;
import dev.bootshift.build.BuildKind;
import dev.bootshift.build.BuildResultStore.StoredBuild;
import dev.bootshift.guard.GuardFinding;
import dev.bootshift.recipe.RecipeStore.StoredStep;
import dev.bootshift.scan.ScanReport;

/**
 * What a run found and changed so far (README section 6, stage 9): the scan, each recipe step,
 * and the latest build compared with the baseline. Parts the run has not reached are null or empty.
 */
record RunReport(@Nullable ScanReport scan, List<StoredStep> recipeSteps, @Nullable BaselineComparison comparison,
                 List<GuardFinding> guardFindings, boolean diffAvailable) {

    static RunReport of(@Nullable ScanReport scan, List<StoredStep> steps, List<StoredBuild> builds, List<GuardFinding> findings,
                        boolean diffAvailable) {
        StoredBuild baseline = builds.stream().filter(b -> b.kind() == BuildKind.BASELINE).findFirst().orElse(null);
        StoredBuild latest = builds.stream().filter(b -> b.kind() != BuildKind.BASELINE).reduce((a, b) -> b).orElse(null);
        BaselineComparison comparison = baseline == null || latest == null ? null : BaselineComparison.compare(baseline, latest);
        return new RunReport(scan, steps, comparison, findings, diffAvailable);
    }
}
