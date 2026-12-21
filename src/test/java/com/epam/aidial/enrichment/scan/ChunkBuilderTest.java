package com.epam.aidial.enrichment.scan;

import com.epam.aidial.enrichment.adas.dto.PipelineDto;
import com.epam.aidial.enrichment.adas.dto.ScanResponse;
import com.epam.aidial.enrichment.configuration.JsonMapperConfiguration;
import com.epam.aidial.enrichment.configuration.ScanProperties;
import com.epam.aidial.enrichment.expression.JsonataEvaluator;
import com.epam.aidial.enrichment.observability.RunnerMetrics;
import com.epam.aidial.enrichment.support.TestPipelines;
import com.epam.aidial.enrichment.worker.ChunkRow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.util.unit.DataSize;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ChunkBuilderTest {

    private final RunnerMetrics runnerMetrics = mock(RunnerMetrics.class);

    private final ChunkBuilder chunkBuilder = chunkBuilder(DataSize.ofMegabytes(4));

    @Test
    @Timeout(5)
    void clampsNonPositiveChunkSizeInsteadOfLoopingForever() {
        PipelineDto pipeline = TestPipelines.builder("r1").build(); // grainKey = event_id, no sample fraction, no inputs
        ScanResponse page = new ScanResponse(
                List.of(Map.of("event_id", "a"), Map.of("event_id", "b"), Map.of("event_id", "c")),
                "c1", false, 0L);

        // Without the Math.max(1, ...) guard this loops forever appending empty chunks until OOM.
        ChunkBatch batch = chunkBuilder.build(pipeline, 0, page);

        assertThat(batch.chunks()).hasSize(3); // clamped to chunk size 1: one chunk per kept row
        assertThat(batch.chunks()).allSatisfy(chunk -> assertThat(chunk.getRows()).hasSize(1));
        assertThat(batch.rowCount()).isEqualTo(3);
        assertThat(batch.dlqItems()).isEmpty();
    }

    @Test
    void chunksKeptRowsBySize() {
        PipelineDto pipeline = TestPipelines.builder("r1").build();
        ScanResponse page = new ScanResponse(
                List.of(Map.of("event_id", "a"), Map.of("event_id", "b"), Map.of("event_id", "c")),
                "c1", false, 0L);

        ChunkBatch batch = chunkBuilder.build(pipeline, 2, page);

        assertThat(batch.chunks()).hasSize(2); // 2 + 1
        assertThat(batch.chunks().get(0).getRows()).hasSize(2);
        assertThat(batch.chunks().get(1).getRows()).hasSize(1);
    }

    @Test
    void carriesThePartitionValueOntoTheChunkRowUnchanged() {
        PipelineDto pipeline = TestPipelines.builder("r1").build();
        ScanResponse page = new ScanResponse(
                List.of(Map.of("event_id", "a", "__partition_v", "2026-10-15T10:00:00.000Z")), "c1", false, 0L);

        ChunkBatch batch = chunkBuilder.build(pipeline, 10, page);

        assertThat(batch.chunks()).singleElement().satisfies(chunk -> assertThat(chunk.getRows()).singleElement()
                .satisfies(row -> assertThat(row.getPartitionValue()).isEqualTo("2026-10-15T10:00:00.000Z")));
    }

    @Test
    void leavesThePartitionValueNullWhenTheScanRowCarriesNone() {
        PipelineDto pipeline = TestPipelines.builder("r1").build();
        ScanResponse page = new ScanResponse(List.of(Map.of("event_id", "a")), "c1", false, 0L);

        ChunkBatch batch = chunkBuilder.build(pipeline, 10, page);

        assertThat(batch.chunks()).singleElement().satisfies(chunk -> assertThat(chunk.getRows()).singleElement()
                .extracting(ChunkRow::getPartitionValue).isNull());
    }

    /**
     * Ten rows whose inputs are each about 40% of the budget: two fit a chunk and a third would not, so the page
     * becomes five chunks of two, in page order, every kept row in exactly one of them.
     */
    @Test
    void heavyRowsAreSpreadOverSmallerChunksInPageOrder() {
        ChunkBuilder bounded = chunkBuilder(DataSize.ofBytes(1000));
        PipelineDto pipeline = promptPipeline();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            rows.add(Map.of("event_id", "e" + i, "request_body", "x".repeat(385)));
        }

        ChunkBatch batch = bounded.build(pipeline, 25, new ScanResponse(rows, "c1", false, 0L));

        assertThat(batch.chunks()).hasSize(5).allSatisfy(chunk -> assertThat(chunk.getRows()).hasSize(2));
        assertThat(batch.chunks()).flatExtracting(chunk -> chunk.getRows().stream().map(ChunkRow::getGrainKey).toList())
                .containsExactly("e0", "e1", "e2", "e3", "e4", "e5", "e6", "e7", "e8", "e9");
    }

    @Test
    void rowLargerThanTheBudgetGetsChunkOfItsOwn() {
        ChunkBuilder bounded = chunkBuilder(DataSize.ofBytes(1000));
        PipelineDto pipeline = promptPipeline();
        List<Map<String, Object>> rows = List.of(
                Map.of("event_id", "a", "request_body", "small"),
                Map.of("event_id", "b", "request_body", "small"),
                Map.of("event_id", "huge", "request_body", "x".repeat(5000)),
                Map.of("event_id", "c", "request_body", "small"),
                Map.of("event_id", "d", "request_body", "small"));

        ChunkBatch batch = bounded.build(pipeline, 25, new ScanResponse(rows, "c1", false, 0L));

        assertThat(batch.chunks()).extracting(chunk -> chunk.getRows().stream().map(ChunkRow::getGrainKey).toList())
                .containsExactly(List.of("a", "b"), List.of("huge"), List.of("c", "d"));
    }

    @Test
    void lightRowsStillChunkByRowCount() {
        PipelineDto pipeline = promptPipeline();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            rows.add(Map.of("event_id", "e" + i, "request_body", "short"));
        }

        ChunkBatch batch = chunkBuilder.build(pipeline, 25, new ScanResponse(rows, "c1", false, 0L));

        assertThat(batch.chunks()).hasSize(4).allSatisfy(chunk -> assertThat(chunk.getRows()).hasSize(25));
    }

    /** A pipeline that maps {@code request_body} into the {@code prompt} input, so a row's size follows its body. */
    private static PipelineDto promptPipeline() {
        return TestPipelines.builder("r1").transformInputs(TestPipelines.columnVar("prompt", "request_body")).build();
    }

    private ChunkBuilder chunkBuilder(DataSize maxChunkBytes) {
        return new ChunkBuilder(new Sampler(), new InputMapper(new JsonataEvaluator()), runnerMetrics,
                new JsonMapperConfiguration().jsonMapper(),
                new ScanProperties(1000, 10_000, 25, 1000, 50, DataSize.ofMegabytes(16), DataSize.ofMegabytes(64), maxChunkBytes));
    }
}
