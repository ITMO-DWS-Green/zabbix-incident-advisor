package ru.itmo.advisor.app.storage;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.TimeWindow;

public interface IncidentRepository {

    /** Последовательно применяем пакеты событий, в том числе при двух экземплярах сервиса. */
    void lockIngestion();

    Optional<Instant> pendingRecovery(long eventId);

    void rememberRecovery(long eventId, Instant at);

    void forgetRecovery(long eventId);

    List<Incident> overlapping(TimeWindow window);

    List<Incident> history(TimeWindow window, List<String> scope, UUID except);

    /** Последний завершённый эпизод этого хоста и сигнала до начала новой проблемы. */
    Optional<Incident> previous(UUID currentId, Problem problem, String host);

    Optional<Incident> nextAfterRecovery(UUID currentId, Problem problem, String host);

    boolean invalidate(UUID id);

    /** Создать вместе с его проблемами, если ни одной из них ещё нет ни в каком инциденте. */
    Optional<Incident> createIfAbsent(Incident incident);

    /**
     * Добавить проблему в инцидент и пересчитать его шапку.
     *
     * @return инцидент после добавления; пусто, если такая проблема уже есть или инцидента нет
     */
    Optional<Incident> addProblem(UUID incidentId, Problem problem);

    Optional<Incident> find(UUID id);

    /** Инцидент, в который входит проблема с таким eventId. */
    Optional<Incident> findByEventId(long problemEventId);

    List<Incident> analyzedByEventIds(List<Long> eventIds);

    /** Новые первыми. */
    List<Incident> findRecent(int limit);

    List<Incident> findOpen();

    List<Incident> findByAnalysisStatus(AnalysisStatus status);

    List<Incident> findAll();

    /** Load only the specified incidents, including their problems. */
    List<Incident> findByIds(List<UUID> ids);

    /** Применить восстановление и возможное разделение по времени одной транзакцией. */
    void regroup(Incident original, List<Incident> groups, Problem recovered);

    Optional<Incident> claimAnalysis(UUID id);

    boolean queueAnalysis(UUID id);

    boolean requeueInterruptedAnalysis(UUID id);

    /** Сохраняет актуальный результат и ставит комментарий к каждой проблеме в очередь, если текст задан. */
    boolean saveAnalysis(UUID id, AnalysisResult result, String comment);

    void saveFailure(UUID id, long revision, String error);
}
