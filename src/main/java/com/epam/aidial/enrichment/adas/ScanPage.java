package com.epam.aidial.enrichment.adas;

import com.epam.aidial.enrichment.adas.dto.ScanResponse;

/**
 * One scan page and the bytes its body took on the wire, which the page-limit tracker reads to decide whether the
 * pipeline's rows have grown light enough to ask for more of them again.
 *
 * @param response the parsed page
 * @param bytes    the size of the response body
 */
public record ScanPage(ScanResponse response, long bytes) {
}
