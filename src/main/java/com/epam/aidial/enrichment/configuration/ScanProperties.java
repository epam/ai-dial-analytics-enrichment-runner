package com.epam.aidial.enrichment.configuration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * Typed binding for the incremental scan ({@code scan.*}).
 *
 * <p>There is no cadence here: a row-grain pipeline fires on its own {@code trigger.cron}, so nothing falls back
 * to a lane default (see {@code ScheduleFactory}).
 *
 * @param defaultScanLimit page size for a pipeline that declares no {@code advanced.rows_per_scan}
 * @param maxScanLimit     hard ceiling on a page; ADAS rejects an over-limit scan with a 400 rather than
 *                         clamping it, so the runner clamps before asking. Keep it at or below ADAS's
 *                         own {@code ENRICHMENT_SCAN_MAX_LIMIT}
 * @param defaultChunk     work-item chunk size for a pipeline that declares no
 *                         {@code advanced.rows_per_call}
 * @param maxInflight      backpressure threshold: a scan fire is skipped when a pipeline's pending +
 *                         delayed chunk depth exceeds this
 * @param maxPagesPerFire  per-fire drain budget: at most this many scan pages per fire
 * @param maxPageBytes     byte budget for one scan page's response body: a page that passes it is abandoned and
 *                         asked for again with half the row limit, down to a page of one row
 * @param maxRowBytes      byte ceiling for a page of one row, the end of the halving: a single row up to this is
 *                         read whole, and a row past it fails the fire rather than being held. Never below
 *                         {@code maxPageBytes}
 * @param maxChunkBytes    byte budget for one work item's rows: a chunk closes before the row that would take its
 *                         serialized inputs past it, and always holds at least one row
 */
@ConfigurationProperties(prefix = "scan")
public record ScanProperties(
        int defaultScanLimit,
        int maxScanLimit,
        int defaultChunk,
        int maxInflight,
        int maxPagesPerFire,
        DataSize maxPageBytes,
        DataSize maxRowBytes,
        DataSize maxChunkBytes) {

    /**
     * Refuses a missing or non-positive byte budget at startup, where the property that holds it can be named, and a
     * row ceiling below the page budget, which would refuse a row that a page of several rows may carry.
     */
    public ScanProperties {
        requirePositive(maxPageBytes, "scan.max-page-bytes");
        requirePositive(maxRowBytes, "scan.max-row-bytes");
        requirePositive(maxChunkBytes, "scan.max-chunk-bytes");
        if (maxRowBytes.toBytes() < maxPageBytes.toBytes()) {
            throw new IllegalArgumentException("scan.max-row-bytes (" + maxRowBytes + ") must be at least "
                    + "scan.max-page-bytes (" + maxPageBytes + ")");
        }
    }

    private static void requirePositive(DataSize size, String property) {
        if (size == null || size.toBytes() <= 0) {
            throw new IllegalArgumentException(property + " must be a positive size, such as 16MB; got " + size);
        }
    }

    /**
     * Resolves and clamps a pipeline's page size: falls back to {@link #defaultScanLimit()} when unset,
     * floors at 1 so a misconfigured {@code advanced.rows_per_scan <= 0} can never request a degenerate page,
     * and
     * caps at {@link #maxScanLimit()} because ADAS answers an over-limit scan with a 400 instead of
     * clamping — the same reason {@code Class1Properties.resolveLimit} caps the materialize window. Without
     * the cap a pipeline declaring a {@code rows_per_scan} above ADAS's ceiling is accepted by the
     * registry and then fails on <em>every</em> fire, so its lane never advances at all.
     */
    public int resolveScanLimit(Integer pipelineScanLimit) {
        int limit = pipelineScanLimit != null ? pipelineScanLimit : defaultScanLimit;
        return Math.clamp(limit, 1, maxScanLimit);
    }

    /**
     * Resolves and clamps a pipeline's chunk size: falls back to {@link #defaultChunk()} when unset and
     * floors at 1 so a misconfigured {@code advanced.rows_per_call <= 0} can never spin the chunking loop
     * forever.
     */
    public int resolveChunk(Integer pipelineChunk) {
        int chunk = pipelineChunk != null ? pipelineChunk : defaultChunk;
        return Math.max(1, chunk);
    }
}
