package dev.bootshift.recipe;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code bootshift.recipe.*}. Versions are pinned so a run is reproducible (README section 6);
 * change them only with a note in {@code docs/phase-0.md}.
 *
 * @param rewritePluginVersion  {@code org.openrewrite.maven:rewrite-maven-plugin}
 * @param rewriteSpringVersion  {@code org.openrewrite.recipe:rewrite-spring}, resolved through the proxy at run time
 * @param timeout               per recipe step
 */
@ConfigurationProperties("bootshift.recipe")
public record RecipeProperties(
        @DefaultValue("6.46.1") String rewritePluginVersion,
        @DefaultValue("6.37.1") String rewriteSpringVersion,
        @DefaultValue("30m") Duration timeout) {

    /** Stored on the run, so a report says exactly which recipes produced its diff. */
    public String describe() {
        return "rewrite-maven-plugin " + rewritePluginVersion + ", rewrite-spring " + rewriteSpringVersion;
    }
}
