/**
 * The scan stage: reads a working copy to decide whether Bootshift can upgrade it, and what a
 * reviewer must check by hand (README section 6, stage 3). Reads files only; never builds.
 */
@NullMarked
package dev.bootshift.scan;

import org.jspecify.annotations.NullMarked;
