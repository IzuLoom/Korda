package io.github.izuloom.korda.release.junit;

import io.github.izuloom.korda.release.Level;
import io.github.izuloom.korda.release.Mode;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * Declares a single release-tagged Jupiter test method bound to a protected release verification
 * scenario identifier.
 *
 * <p>Annotated methods must be non-static, non-private, {@code void}-returning, and accept exactly
 * one {@link io.github.izuloom.korda.release.ReleaseContext} parameter. Parameterized, templated,
 * dynamic, and inherited-ambiguous declarations are rejected during discovery. Only the three
 * {@code -1} sentinel defaults represent absent optional settings; explicit {@code durationSeconds}
 * values are converted to ISO-8601 durations before resolving through
 * {@link io.github.izuloom.korda.release.ReleasePlan#resolve}.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Test
@Tag("release")
@ExtendWith(ReleaseExtension.class)
public @interface ReleaseScenario {

    /**
     * Returns the stable scenario identifier unique within the launch target.
     *
     * @return required scenario identifier matching REL-1.1 syntax
     */
    String id();

    /**
     * Returns the cumulative operation budget level applied when explicit iterations are omitted.
     *
     * @return scenario level, defaulting to {@link Level#NORMAL}
     */
    Level level() default Level.NORMAL;

    /**
     * Returns the completion mode governing count and duration thresholds.
     *
     * @return scenario mode, defaulting to {@link Mode#COUNT}
     */
    Mode mode() default Mode.COUNT;

    /**
     * Returns the explicit operation count override, or {@code -1} when omitted.
     *
     * @return positive iteration count or {@code -1} sentinel
     */
    long iterations() default -1;

    /**
     * Returns the active scenario duration in whole seconds, or {@code -1} when omitted.
     *
     * @return positive duration in seconds or {@code -1} sentinel
     */
    long durationSeconds() default -1;

    /**
     * Returns the worker concurrency bound shared across callbacks of this scenario.
     *
     * @return positive parallelism bound, defaulting to {@code 1}
     */
    int parallelism() default 1;

    /**
     * Returns the global paced start rate per second, or {@code -1} for unpaced execution.
     *
     * @return positive rate in operations per second or {@code -1} sentinel
     */
    int ratePerSecond() default -1;
}
