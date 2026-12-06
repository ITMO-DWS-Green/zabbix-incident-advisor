package ru.itmo.advisor.analysis.stream;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;

/** Joint k-nearest-neighbour distance to recent normal observations of the same host. */
final class ServiceMetricModel {
    static final double THRESHOLD = 4;
    private static final int WARMUP = 12;
    private static final int HISTORY = 60;
    private final Deque<Map<Long, Double>> reference = new ArrayDeque<>();

    OptionalDouble observe(Map<Long, Double> point) {
        if (point.size() < 2) return OptionalDouble.empty();
        // Compare the same coordinates in every distance. A missing measurement is never a zero.
        List<Map<Long, Double>> peers = reference.stream()
                .filter(p -> p.keySet().containsAll(point.keySet())).toList();
        if (peers.size() < WARMUP) {
            remember(point);
            return OptionalDouble.empty();
        }

        int n = peers.size();
        double[] distances = new double[n];
        double[][] within = new double[n][n];
        double marginalDistanceSquared = 0;
        for (var entry : point.entrySet()) {
            double[] values = peers.stream().mapToDouble(p -> p.get(entry.getKey())).toArray();
            double median = median(values.clone());
            double mad = median(Arrays.stream(values).map(v -> Math.abs(v - median)).toArray());
            double scale = Math.min(Double.MAX_VALUE,
                    Math.max(1.4826 * mad, Math.max(0.10 * Math.abs(median), 1e-6)));
            double nearestCoordinate = Double.POSITIVE_INFINITY;
            for (int i = 0; i < n; i++) {
                double d = squaredDifference(entry.getValue(), values[i], scale);
                distances[i] += d;
                nearestCoordinate = Math.min(nearestCoordinate, d);
                for (int j = 0; j < i; j++) {
                    within[i][j] += squaredDifference(values[i], values[j], scale);
                    within[j][i] = within[i][j];
                }
            }
            // Normal jitter in another coordinate should not hide a value far from every healthy sample.
            marginalDistanceSquared += nearestCoordinate;
        }

        // Calibrate against the third-neighbour distances of the reference vectors themselves.
        // Tight clusters can make a new combination surprising even when both marginals are familiar.
        double[] radii = new double[n];
        for (int i = 0; i < n; i++) {
            within[i][i] = Double.POSITIVE_INFINITY;
            radii[i] = thirdDistance(within[i]);
        }
        Arrays.sort(radii);
        double radius = Math.max(0.25, radii[3 * n / 4]);
        double score = Math.max(thirdDistance(distances) / radius, Math.sqrt(marginalDistanceSquared));
        if (score <= THRESHOLD) remember(point);
        return OptionalDouble.of(score);
    }

    private static double squaredDifference(double a, double b, double scale) {
        double difference = Math.abs(a - b);
        double z = Double.isFinite(difference) ? difference / scale : Math.abs(a / scale - b / scale);
        z = Math.min(20, z);
        return z * z;
    }

    private static double median(double[] sample) {
        Arrays.sort(sample);
        return sample[(sample.length - 1) / 2] / 2 + sample[sample.length / 2] / 2;
    }

    private static double thirdDistance(double[] squared) {
        Arrays.sort(squared);
        return Math.sqrt(squared[2]);
    }

    private void remember(Map<Long, Double> point) {
        if (reference.size() == HISTORY) reference.removeFirst();
        reference.addLast(Map.copyOf(point));
    }
}
