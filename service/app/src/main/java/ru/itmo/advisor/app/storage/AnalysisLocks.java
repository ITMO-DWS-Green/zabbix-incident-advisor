package ru.itmo.advisor.app.storage;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.boot.autoconfigure.jdbc.JdbcConnectionDetails;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.stereotype.Component;

/** PostgreSQL releases these locks when the owning session disconnects. */
@Component
public class AnalysisLocks {

    // A lock-holding connection stays outside the application pool, which analysis still needs.
    private final DriverManagerDataSource sessions;

    public AnalysisLocks(JdbcConnectionDetails connectionDetails) {
        sessions = new DriverManagerDataSource(connectionDetails.getJdbcUrl(), connectionDetails.getUsername(),
                connectionDetails.getPassword());
    }

    public Optional<Lease> tryAcquire(UUID incidentId) {
        return tryAcquire("advisor.analysis." + incidentId);
    }

    public Optional<Lease> tryAcquireTrigger(String triggerId) {
        return tryAcquire("advisor.trigger." + triggerId);
    }

    private Optional<Lease> tryAcquire(String key) {
        try {
            Connection session = sessions.getConnection();
            boolean acquired = false;
            try {
                try (var query = session.prepareStatement("SELECT pg_try_advisory_lock(hashtextextended(?, 0))")) {
                    query.setString(1, key);
                    try (var rows = query.executeQuery()) {
                        if (!rows.next() || !rows.getBoolean(1)) {
                            return Optional.empty();
                        }
                    }
                }
                acquired = true;
                return Optional.of(() -> close(session));
            } finally {
                if (!acquired) {
                    close(session);
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось получить блокировку операции", ex);
        }
    }

    private static void close(Connection session) {
        try {
            session.close();
        } catch (SQLException ex) {
            throw new IllegalStateException("Не удалось закрыть сессию блокировки разбора", ex);
        }
    }

    @FunctionalInterface
    public interface Lease extends AutoCloseable {
        @Override
        void close();
    }
}
