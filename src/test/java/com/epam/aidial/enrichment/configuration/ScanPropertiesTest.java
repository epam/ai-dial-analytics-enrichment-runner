package com.epam.aidial.enrichment.configuration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.util.unit.DataSize;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScanPropertiesTest {

    private final ScanProperties properties =
            new ScanProperties(1000, 10_000, 25, 1000, 50, DataSize.ofMegabytes(16), DataSize.ofMegabytes(64), DataSize.ofMegabytes(4));

    @Test
    void unsetScanLimitFallsBackToTheDefault() {
        assertThat(properties.resolveScanLimit(null)).isEqualTo(1000);
    }

    @Test
    void declaredScanLimitIsHonoured() {
        assertThat(properties.resolveScanLimit(250)).isEqualTo(250);
    }

    @Test
    void nonPositiveScanLimitIsFlooredAtOne() {
        assertThat(properties.resolveScanLimit(0)).isEqualTo(1);
        assertThat(properties.resolveScanLimit(-5)).isEqualTo(1);
    }

    @Test
    void overLargeScanLimitIsCappedRatherThanSentAndRejected() {
        // ADAS answers an over-limit scan with a 400 instead of clamping, so a pipeline declaring a
        // rows_per_scan above ADAS's ceiling is accepted by the registry and then fails on every fire —
        // its lane would never advance at all. Same guard Class1Properties applies to the window.
        assertThat(properties.resolveScanLimit(5_000_000)).isEqualTo(10_000);
    }

    @Test
    void unsetChunkFallsBackToTheDefaultAndNonPositiveIsFlooredAtOne() {
        assertThat(properties.resolveChunk(null)).isEqualTo(25);
        assertThat(properties.resolveChunk(0)).isEqualTo(1);
    }

    @Test
    void byteBudgetsBindFromSizeStrings() {
        ScanProperties bound = bind(Map.of("scan.max-page-bytes", "16MB", "scan.max-row-bytes", "64MB",
                "scan.max-chunk-bytes", "512KB"));

        assertThat(bound.maxPageBytes()).isEqualTo(DataSize.ofMegabytes(16));
        assertThat(bound.maxRowBytes()).isEqualTo(DataSize.ofMegabytes(64));
        assertThat(bound.maxChunkBytes()).isEqualTo(DataSize.ofKilobytes(512));
    }

    @Test
    void nonPositiveOrMissingByteBudgetIsRefusedNamingTheProperty() {
        assertThatThrownBy(() -> bind(Map.of("scan.max-page-bytes", "0B", "scan.max-row-bytes", "64MB",
                "scan.max-chunk-bytes", "4MB")))
                .isInstanceOf(BindException.class)
                .rootCause().hasMessageContaining("scan.max-page-bytes");
        assertThatThrownBy(() -> bind(Map.of("scan.max-page-bytes", "16MB", "scan.max-chunk-bytes", "4MB")))
                .isInstanceOf(BindException.class)
                .rootCause().hasMessageContaining("scan.max-row-bytes");
        assertThatThrownBy(() -> new ScanProperties(1000, 10_000, 25, 1000, 50, DataSize.ofMegabytes(16), DataSize.ofMegabytes(64), null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("scan.max-chunk-bytes");
    }

    /** The row ceiling ends the halving, so it must admit any row a page of several rows may already carry. */
    @Test
    void rowCeilingBelowThePageBudgetIsRefused() {
        assertThatThrownBy(() -> bind(Map.of("scan.max-page-bytes", "16MB", "scan.max-row-bytes", "8MB",
                "scan.max-chunk-bytes", "4MB")))
                .isInstanceOf(BindException.class)
                .rootCause().hasMessageContaining("scan.max-row-bytes").hasMessageContaining("scan.max-page-bytes");
    }

    private static ScanProperties bind(Map<String, String> budgets) {
        Map<String, String> source = new HashMap<>(Map.of(
                "scan.default-scan-limit", "1000",
                "scan.max-scan-limit", "10000",
                "scan.default-chunk", "25",
                "scan.max-inflight", "1000",
                "scan.max-pages-per-fire", "50"));
        source.putAll(budgets);
        return new Binder(new MapConfigurationPropertySource(source)).bind("scan", ScanProperties.class).get();
    }
}
