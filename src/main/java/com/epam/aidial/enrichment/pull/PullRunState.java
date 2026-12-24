package com.epam.aidial.enrichment.pull;

import com.epam.aidial.enrichment.adas.dto.SnapshotAnswer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How each {@code pull} pipeline's last runs ended, for the runtime view. In memory, like the other lanes' outcome: a
 * restart empties it until the next run. It holds no digest, because it is served.
 */
@Component
@RequiredArgsConstructor
public class PullRunState {

    private final Clock clock;
    private final Map<String, State> states = new ConcurrentHashMap<>();

    /**
     * One pipeline's last runs.
     *
     * @param outcome     ADAS's last decision, or null when it has given none since startup
     * @param outcomeAt   when it was given
     * @param counts      the counts that came with it
     * @param heldBy      the guards that held it, or null
     * @param lastError   why the last run failed, or null when it did not
     * @param lastErrorAt when it failed
     */
    public record State(String outcome, Instant outcomeAt, Map<String, Long> counts, List<String> heldBy, String lastError,
                        Instant lastErrorAt) {
    }

    /** Records ADAS's decision, which also clears the last error. */
    public void recordAnswer(String pipelineName, SnapshotAnswer answer) {
        states.put(pipelineName, new State(answer.outcome(), clock.instant(), answer.counts(), answer.heldBy(), null, null));
    }

    /** Records a run that failed, keeping ADAS's last decision. */
    public void recordFailure(String pipelineName, String error) {
        Instant now = clock.instant();
        states.compute(pipelineName, (name, last) -> last == null ? new State(null, null, null, null, error, now)
                : new State(last.outcome(), last.outcomeAt(), last.counts(), last.heldBy(), error, now));
    }

    public Optional<State> get(String pipelineName) {
        return Optional.ofNullable(states.get(pipelineName));
    }

    /** Forgets every pipeline not in {@code pipelineNames}. */
    public void retain(Set<String> pipelineNames) {
        states.keySet().retainAll(pipelineNames);
    }
}
