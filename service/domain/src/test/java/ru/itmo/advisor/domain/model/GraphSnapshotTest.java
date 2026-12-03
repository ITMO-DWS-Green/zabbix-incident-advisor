package ru.itmo.advisor.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class GraphSnapshotTest {
    @Test
    void analysisRetainsItsSnapshotWhenInputsChange() {
        Instant at = Instant.parse("2026-10-29T12:00:00Z");
        var edge = new GraphSnapshot.Edge("orders", "payments", GraphSnapshot.Source.ADDRESSED_LOG, at,
                GraphSnapshot.Confidence.MEDIUM, "item 42, peer payments");
        var edges = new ArrayList<>(List.of(edge));
        var snapshot = new GraphSnapshot(at, at, GraphSnapshot.Availability.AVAILABLE, edges, List.of(), List.of());
        var result = new AnalysisResult(at, List.of(), List.of(), List.of(), List.of(), null, at, snapshot);
        edges.clear();
        assertThat(result.graph().edges()).containsExactly(edge);
        assertThatThrownBy(() -> result.graph().edges().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void earlierResultsCanHaveNoGraphVersion() {
        assertThat(new AnalysisResult(Instant.EPOCH, null, null, null, null, null, Instant.EPOCH).graph()).isNull();
    }
}
