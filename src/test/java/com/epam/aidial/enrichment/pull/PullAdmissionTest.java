package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.dto.PullPipelineDto;
import com.epam.aidial.enrichment.configuration.PullProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.util.unit.DataSize;

import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PullAdmissionTest {

    private static final String CRON = "0 */5 * * * *";

    private final PullAdmission admission = new PullAdmission(new PullProperties(DataSize.ofMegabytes(1), 1,
            Map.of("dial-core", new PullProperties.Connection("http://core", null, null, null, null))));

    @Test
    void completePipelineIsAdmitted() {
        assertThat(problem("pull", "schedule", CRON, "dial-core", "v1/admin/limits")).isNull();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
        "enrich, schedule, 0 */5 * * * *, dial-core, v1/x, not a pull pipeline",
        "pull, group, 0 */5 * * * *, dial-core, v1/x, trigger kind",
        "pull, schedule, -, dial-core, v1/x, trigger.cron",
        "pull, schedule, every day, dial-core, v1/x, trigger.cron",
        "pull, schedule, 0 */5 * * * *, price-list, v1/x, 'price-list'",
        "pull, schedule, 0 */5 * * * *, -, v1/x, connection",
        "pull, schedule, 0 */5 * * * *, dial-core, -, source.path",
        "pull, schedule, 0 */5 * * * *, dial-core, ../admin, source.path",
        "pull, schedule, 0 */5 * * * *, dial-core, v1/x?all=true, source.path",
        "pull, schedule, 0 */5 * * * *, dial-core, //other-host/x, source.path",
    })
    void unrunnablePipelineIsRefusedForItsReason(String kind, String trigger, String cron, String connection, String path, String named) {
        assertThat(problem(kind, trigger, cron, connection, path)).contains(named);
    }

    @Test
    void missingMembersAreRefusedRatherThanDereferenced() {
        assertThat(admission.problem(new PullPipelineDto("p", "pull", true, 1, null, null, null))).isPresent();
        assertThat(admission.problem(new PullPipelineDto("p", "pull", true, 1, null,
                new PullPipelineDto.Trigger("schedule", CRON), null))).isPresent();
    }

    private String problem(String kind, String trigger, String cron, String connection, String path) {
        return admission.problem(new PullPipelineDto("p", kind, true, 1, Instant.EPOCH, new PullPipelineDto.Trigger(trigger, cron),
                new PullPipelineDto.Source(connection, path))).orElse(null);
    }
}
