package ru.itmo.advisor.domain.model;

import java.util.List;

/** A sorted list is useful for investigation even when its first row is not a diagnosis. */
public record Diagnosis(Kind kind, String source, List<String> alternatives) {
    public enum Kind { SERVICE, PATH, ALTERNATIVES, INSUFFICIENT_DATA }

    public static Diagnosis from(List<Suspect> candidates) {
        if (candidates.isEmpty()) return new Diagnosis(Kind.INSUFFICIENT_DATA, null, List.of());
        var first = candidates.getFirst();
        if (first.hypothesis() != null && first.hypothesis().location() == Suspect.Location.INSUFFICIENT_DATA) {
            return new Diagnosis(Kind.INSUFFICIENT_DATA, null, List.of());
        }
        var tied = candidates.stream().filter(s -> Double.compare(s.score(), first.score()) == 0)
                .map(Diagnosis::location).distinct().sorted().toList();
        if (tied.size() > 1) return new Diagnosis(Kind.ALTERNATIVES, null, tied);
        if (first.hypothesis() != null && first.hypothesis().location() == Suspect.Location.PATH) {
            return new Diagnosis(Kind.PATH, null, tied);
        }
        return new Diagnosis(Kind.SERVICE, first.host(), List.of());
    }

    private static String location(Suspect suspect) {
        if (suspect.hypothesis() != null && suspect.hypothesis().location() == Suspect.Location.PATH) {
            return suspect.host() + " → " + suspect.hypothesis().target();
        }
        return suspect.host();
    }
}
