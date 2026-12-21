package com.epam.aidial.enrichment.scan;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The page limit each pipeline's scan has learned from the size of its rows, shared by its live scan and its
 * backfills.
 *
 * <p>A pipeline starts at its resolved {@code rows_per_scan}. A page that passes {@code scan.max-page-bytes} halves
 * the limit, and the smaller limit is remembered, so the next page and the next fire do not pay for the same
 * abandoned read again. A full page that used at most a quarter of the budget doubles it again, up to the resolved
 * limit, where the learned value is dropped. The quarter is the doubling's hysteresis: rows of roughly constant
 * size cannot make the limit swing between two values on every page.
 *
 * <p><b>In memory, and per generation.</b> A restart costs at most a logarithm of abandoned reads per heavy
 * pipeline, each bounded by the budget, which is cheaper than a table whose values go stale when the source
 * data gets lighter. A changed declaration is a different pipeline as far as row size goes, so a limit learned
 * under another generation is ignored and dropped.
 */
@Component
public class ScanPageLimits {

    private final Map<String, Learned> learned = new ConcurrentHashMap<>();

    /** A limit learned for one pipeline, and the generation it was learned under. */
    private record Learned(long generation, int limit) {
    }

    /** The limit to request next: the learned one, under this generation, but never above {@code resolved}. */
    public int limitFor(String pipelineName, long generation, int resolved) {
        Learned current = learned.get(pipelineName);
        if (current == null) {
            return resolved;
        }
        if (current.generation() != generation) {
            learned.remove(pipelineName, current);
            return resolved;
        }
        return Math.min(current.limit(), resolved);
    }

    /** Drops what was learned for a pipeline that left the feed, so the map holds no entry per pipeline ever seen. */
    public void forget(String pipelineName) {
        learned.remove(pipelineName);
    }

    /** Remembers half of {@code limit}, at least one row, after a page at {@code limit} passed the budget. */
    public int halve(String pipelineName, long generation, int limit) {
        int halved = Math.max(1, limit / 2);
        learned.put(pipelineName, new Learned(generation, halved));
        return halved;
    }

    /**
     * Records a page read whole: a full page at a learned limit that used at most a quarter of the budget doubles
     * the limit, and reaching {@code resolved} drops the learned value.
     *
     * @param limit    the limit the page was requested with
     * @param rows     the rows the page returned
     * @param bytes    the size of the page's body
     * @param budget   {@code scan.max-page-bytes}
     * @param resolved the pipeline's resolved {@code rows_per_scan}
     */
    public void onPage(String pipelineName, long generation, int limit, int rows, long bytes, long budget, int resolved) {
        Learned current = learned.get(pipelineName);
        if (current == null || current.generation() != generation || rows < limit || bytes > budget / 4) {
            return;
        }
        int doubled = (int) Math.min(2L * limit, resolved);
        if (doubled >= resolved) {
            learned.remove(pipelineName, current);
        } else {
            learned.put(pipelineName, new Learned(generation, doubled));
        }
    }
}
