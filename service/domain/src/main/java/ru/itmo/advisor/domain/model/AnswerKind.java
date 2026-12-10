package ru.itmo.advisor.domain.model;

import java.util.List;

/**
 * Машинный вид ответа разбора: что алгоритм считает про источник сбоя.
 * Нужен отчёту точности (#113), чтобы разделять ответ с одним источником,
 * несколько гипотез и честный отказ при недостатке данных.
 */
public enum AnswerKind {
    /** Один явный источник — уверенный ответ. */
    SINGLE_SOURCE,
    /** Несколько равносильных гипотез — уверенного ответа нет. */
    MULTIPLE_HYPOTHESES,
    /** Недостаточно данных, чтобы назвать источник. */
    INSUFFICIENT_DATA;

    /** Ниже этой оценки ответ не считается уверенным. */
    public static final double CONFIDENT_THRESHOLD = 0.5;
    /** Разница оценок первого и второго не больше этой — гипотезы равносильны. */
    public static final double ALTERNATIVE_DELTA = 0.1;

    /** Классифицирует список подозреваемых, уже отсортированный по убыванию оценки. */
    public static AnswerKind classify(List<Suspect> suspects) {
        if (suspects == null || suspects.isEmpty() || suspects.get(0).score() < CONFIDENT_THRESHOLD) {
            return INSUFFICIENT_DATA;
        }
        if (suspects.size() >= 2 && suspects.get(0).score() - suspects.get(1).score() <= ALTERNATIVE_DELTA) {
            return MULTIPLE_HYPOTHESES;
        }
        return SINGLE_SOURCE;
    }
}
