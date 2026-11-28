package uga.menik.csx370.services;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;

import javax.sql.DataSource;

import org.springframework.stereotype.Service;

import uga.menik.csx370.models.ImportAttempt;

@Service
public class ImporterService {
    private final DataSource dataSource;

    public ImporterService(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public ImportAttempt getImportAttempt() throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            return readImportAttempt(connection);
        }
    }

    public ImportAttempt startImportAttempt() throws SQLException {
        String sql = """
                UPDATE importSuccess
                SET importAttempts = importAttempts + 1,
                    successful = FALSE,
                    lastAttemptTime = CURRENT_TIMESTAMP
                WHERE importId = 1
                """;

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            if (statement.executeUpdate() != 1) {
                throw new SQLException("The importSuccess row (importId = 1) is missing");
            }
            return readImportAttempt(connection);
        }
    }

    public void recordSuccessfulAttempt(int attemptNumber) throws SQLException {
        String sql = """
                UPDATE importSuccess
                SET successful = TRUE,
                    successAttempt = ?,
                    successAttemptTime = CURRENT_TIMESTAMP
                WHERE importId = 1 AND importAttempts = ?
                """;

        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setInt(1, attemptNumber);
            statement.setInt(2, attemptNumber);
            if (statement.executeUpdate() != 1) {
                throw new SQLException("Could not record successful import attempt " + attemptNumber);
            }
        }
    }

    private static ImportAttempt readImportAttempt(Connection connection) throws SQLException {
        String sql = """
                SELECT importId, successful, importAttempts, successAttempt,
                       lastAttemptTime, successAttemptTime
                FROM importSuccess
                WHERE importId = 1
                """;

        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet result = statement.executeQuery()) {
            if (!result.next()) {
                throw new SQLException("The importSuccess row (importId = 1) is missing");
            }

            int successAttempt = result.getInt("successAttempt");
            if (result.wasNull()) {
                successAttempt = -1;
            }

            Timestamp lastAttempt = result.getTimestamp("lastAttemptTime");
            Timestamp successAttemptTime = result.getTimestamp("successAttemptTime");

            return new ImportAttempt(
                    result.getInt("importId"),
                    result.getBoolean("successful"),
                    result.getInt("importAttempts"),
                    successAttempt,
                    toLocalDateTime(lastAttempt),
                    toLocalDateTime(successAttemptTime));
        }
    }

    private static java.time.LocalDateTime toLocalDateTime(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime();
    }
}
