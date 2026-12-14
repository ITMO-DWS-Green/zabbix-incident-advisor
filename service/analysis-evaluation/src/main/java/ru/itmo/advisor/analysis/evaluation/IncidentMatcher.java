package ru.itmo.advisor.analysis.evaluation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import ru.itmo.advisor.domain.model.Incident;

final class IncidentMatcher {
    private static final Comparator<FaultWindow> BY_END = Comparator.comparing(FaultWindow::end)
            .thenComparingInt(FaultWindow::labelIndex);
    private static final Comparator<FaultWindow> BY_LATEST_START = Comparator.comparing(FaultWindow::start)
            .thenComparingInt(FaultWindow::labelIndex).reversed();

    private IncidentMatcher() {
    }

    record FaultWindow(int labelIndex, Instant start, Instant end) {
        boolean contains(Instant time) {
            return !time.isBefore(start) && time.isBefore(end);
        }
    }

    record TimedIncident(Incident incident, Instant time) {
        static final Comparator<TimedIncident> ORDER = Comparator.comparing(TimedIncident::time)
                .thenComparing(result -> result.incident().id());
    }

    /** Windows and incidents arrive in start order. Results are indexed by label. */
    static TimedIncident[] match(List<FaultWindow> windows, List<TimedIncident> incidents) {
        List<TimedIncident> reserved = reserveEarliestIncidents(windows, incidents);
        TimedIncident[] pairs = new TimedIncident[windows.size()];
        if (reserved.isEmpty()) {
            return pairs;
        }

        // Delay is the sum of incident times minus the sum of fault starts. Among maximum
        // matchings, alternating paths can exchange matched labels while keeping the incident set.
        // For those incident times, giving each latest incident to the latest-starting eligible
        // fault maximizes the sum of starts: any displaced fault also fits the earlier slot.
        List<FaultWindow> closingOrder = windows.stream().sorted(BY_END.reversed()).toList();
        PriorityQueue<FaultWindow> active = new PriorityQueue<>(BY_LATEST_START);
        int next = 0;
        for (TimedIncident incident : reserved.reversed()) {
            while (next < closingOrder.size() && incident.time().isBefore(closingOrder.get(next).end())) {
                active.add(closingOrder.get(next++));
            }
            while (!active.isEmpty() && incident.time().isBefore(active.element().start())) {
                active.remove();
            }
            pairs[active.remove().labelIndex()] = incident;
        }
        return pairs;
    }

    private static List<TimedIncident> reserveEarliestIncidents(List<FaultWindow> windows,
                                                               List<TimedIncident> incidents) {
        List<TimedIncident> reserved = new ArrayList<>();
        PriorityQueue<FaultWindow> active = new PriorityQueue<>(BY_END);
        int next = 0;
        // Earliest deadline first frees each later slot for the more flexible faults.
        // At every incident prefix this reserves the maximum number of feasible slots.
        for (TimedIncident incident : incidents) {
            while (next < windows.size() && !incident.time().isBefore(windows.get(next).start())) {
                active.add(windows.get(next++));
            }
            while (!active.isEmpty() && !incident.time().isBefore(active.element().end())) {
                active.remove();
            }
            if (!active.isEmpty()) {
                active.remove();
                reserved.add(incident);
            }
        }
        return reserved;
    }
}
