package com.epam.aidial.enrichment.scan;

import com.epam.aidial.enrichment.adas.AdasScanClient;
import com.epam.aidial.enrichment.adas.ScanPage;
import com.epam.aidial.enrichment.adas.dto.PipelineDto;
import com.epam.aidial.enrichment.adas.dto.ScanRequest;
import com.epam.aidial.enrichment.adas.dto.ScanResponse;
import com.epam.aidial.enrichment.configuration.ScanProperties;
import com.epam.aidial.enrichment.exception.PageTooLargeException;
import com.epam.aidial.enrichment.exception.ScanRowTooLargeException;
import com.epam.aidial.enrichment.observability.RunnerMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.function.IntFunction;

/**
 * Reads one scan page for the live scan or a backfill, bounded by {@code scan.max-page-bytes} as well as by rows.
 *
 * <p>The page is requested at the pipeline's learned limit (see {@link ScanPageLimits}). A body that passes the
 * budget is abandoned, nothing of it is kept, and the same cursor is asked for again with half the limit. The
 * retries are bounded by the logarithm of the limit. A page of one row is the end of the halving, so it is read up
 * to the larger {@code scan.max-row-bytes} instead: a single row above the page budget but within that ceiling is
 * read whole rather than stalling its pipeline. A row past the ceiling fails the read with
 * {@link ScanRowTooLargeException} and the cursor stays where it is: holding a row the heap cannot hold would end the
 * process, and the scheduler would revive the same read on the next one. The caller sees only the page it can
 * commit, so an abandoned read neither moves a cursor nor spends a page of the fire's budget.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ScanPageReader {

    private final AdasScanClient scanClient;
    private final ScanPageLimits limits;
    private final ScanProperties properties;
    private final RunnerMetrics runnerMetrics;

    /**
     * Reads the page at one cursor.
     *
     * @param pipeline the pipeline being scanned
     * @param lane     which drain is reading, for the abandoned-read counter
     * @param request  the request for a given row limit, at the same cursor every time
     * @throws ScanRowTooLargeException when the single row at the cursor passes {@code scan.max-row-bytes}
     */
    public ScanResponse read(PipelineDto pipeline, RunnerMetrics.ScanLane lane, IntFunction<ScanRequest> request) {
        String pipelineName = pipeline.name();
        int resolved = properties.resolveScanLimit(pipeline.rowsPerScan());
        long budget = properties.maxPageBytes().toBytes();
        long rowCeiling = properties.maxRowBytes().toBytes();
        int limit = limits.limitFor(pipelineName, pipeline.generation(), resolved);
        while (true) {
            try {
                ScanPage page = scanClient.scanBounded(pipelineName, request.apply(limit), limit > 1 ? budget : rowCeiling);
                ScanResponse response = page.response();
                int rows = response.rows() == null ? 0 : response.rows().size();
                limits.onPage(pipelineName, pipeline.generation(), limit, rows, page.bytes(), budget, resolved);
                runnerMetrics.recordScanPageLimit(pipelineName, limits.limitFor(pipelineName, pipeline.generation(), resolved));
                return response;
            } catch (PageTooLargeException e) {
                runnerMetrics.incrementOversizePage(pipelineName, lane);
                if (limit <= 1) {
                    throw new ScanRowTooLargeException(pipelineName, rowCeiling);
                }
                int halved = limits.halve(pipelineName, pipeline.generation(), limit);
                runnerMetrics.recordScanPageLimit(pipelineName, halved);
                log.warn("Scan page for pipeline {} passed scan.max-page-bytes ({} bytes) at a limit of {} rows; reading "
                        + "the same cursor again with {} rows", pipelineName, budget, limit, halved);
                limit = halved;
            }
        }
    }
}
