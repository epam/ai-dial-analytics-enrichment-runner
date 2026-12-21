package com.epam.aidial.enrichment.scan;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ScanPageLimitsTest {

    private static final String PIPELINE = "r-heavy";
    private static final long GENERATION = 3;
    private static final long BUDGET = 16L * 1024 * 1024;
    private static final int RESOLVED = 1000;

    private final ScanPageLimits limits = new ScanPageLimits();

    @Test
    void anUnlearnedPipelineAsksForItsResolvedLimit() {
        assertThat(limits.limitFor(PIPELINE, GENERATION, RESOLVED)).isEqualTo(RESOLVED);
    }

    @Test
    void theNextFireStartsFromTheRememberedLimit() {
        int limit = RESOLVED;
        for (int i = 0; i < 3; i++) {
            limit = limits.halve(PIPELINE, GENERATION, limit);
        }

        assertThat(limit).isEqualTo(125);
        assertThat(limits.limitFor(PIPELINE, GENERATION, RESOLVED)).isEqualTo(125);
    }

    @Test
    void halvingStopsAtOneRow() {
        assertThat(limits.halve(PIPELINE, GENERATION, 1)).isEqualTo(1);
        assertThat(limits.halve(PIPELINE, GENERATION, 3)).isEqualTo(1);
    }

    @Test
    void lighterRowsWinTheLimitBackNoHigherThanTheResolvedLimit() {
        limits.halve(PIPELINE, GENERATION, 250);

        int limit = limits.limitFor(PIPELINE, GENERATION, RESOLVED);
        assertThat(limit).isEqualTo(125);
        for (int expected : new int[] {250, 500, 1000, 1000}) {
            limits.onPage(PIPELINE, GENERATION, limit, limit, BUDGET / 4, BUDGET, RESOLVED);
            limit = limits.limitFor(PIPELINE, GENERATION, RESOLVED);
            assertThat(limit).isEqualTo(expected);
        }
    }

    @Test
    void pageAboveQuarterOfTheBudgetDoesNotDouble() {
        limits.halve(PIPELINE, GENERATION, 250);

        limits.onPage(PIPELINE, GENERATION, 125, 125, BUDGET / 4 + 1, BUDGET, RESOLVED);

        assertThat(limits.limitFor(PIPELINE, GENERATION, RESOLVED)).isEqualTo(125);
    }

    @Test
    void pageShortOfTheLimitDoesNotDouble() {
        limits.halve(PIPELINE, GENERATION, 250);

        // Fewer rows than asked for says the backlog ran out, not that the rows are light.
        limits.onPage(PIPELINE, GENERATION, 125, 40, 1, BUDGET, RESOLVED);

        assertThat(limits.limitFor(PIPELINE, GENERATION, RESOLVED)).isEqualTo(125);
    }

    @Test
    void changedDeclarationForgetsTheRememberedLimit() {
        limits.halve(PIPELINE, GENERATION, 250);

        assertThat(limits.limitFor(PIPELINE, GENERATION + 1, 400)).isEqualTo(400);
        // Forgotten, not merely shadowed: the old generation's value does not come back.
        assertThat(limits.limitFor(PIPELINE, GENERATION, RESOLVED)).isEqualTo(RESOLVED);
    }

    @Test
    void restartLearnsTheLimitAgain() {
        limits.halve(PIPELINE, GENERATION, 250);

        ScanPageLimits afterRestart = new ScanPageLimits();

        assertThat(afterRestart.limitFor(PIPELINE, GENERATION, RESOLVED)).isEqualTo(RESOLVED);
    }

    @Test
    void smallerDeclaredLimitWinsOverLargerLearnedOne() {
        limits.halve(PIPELINE, GENERATION, 1000);

        assertThat(limits.limitFor(PIPELINE, GENERATION, 200)).isEqualTo(200);
    }
}
