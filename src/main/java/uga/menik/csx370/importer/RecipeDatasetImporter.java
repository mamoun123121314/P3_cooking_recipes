package uga.menik.csx370.importer;

import java.io.IOException;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;

import javax.sql.DataSource;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import uga.menik.csx370.App;
import uga.menik.csx370.models.ImportAttempt;
import uga.menik.csx370.services.ImporterService;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.stereotype.Component;

/**
 * Initializes the database schema and imports the seed CSV during Spring Boot startup.
 * The paths default to database_setup.sql and dataset.csv in the working directory.
 *
 * The paths can be overridden with recipe.dataset.path and
 * recipe.database-setup.path.
 */
@Component
public final class RecipeDatasetImporter implements ApplicationRunner {
    private static final int DATASET_USER_ID = 10001;
    private static final String DATASET_USERNAME = "recipe_dataset_import";
    private static final String DATASET_PASSWORD = "recipe_dataset_password";
    private static final int BATCH_SIZE = 500;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final CSVFormat CSV_FORMAT = CSVFormat.DEFAULT.builder()
            .setHeader()
            .setSkipHeaderRecord(true)
            .build();

    private final DataSource dataSource;
    private final ImporterService importerService;

    private final Path datasetPath;
    private final Path databaseSetupPath;

    public RecipeDatasetImporter(
            DataSource dataSource,
            ImporterService importerService,
            @Value("${recipe.dataset.path:dataset.csv}") String datasetPath,
            @Value("${recipe.database-setup.path:database_setup.sql}") String databaseSetupPath) {
        this.dataSource = dataSource;
        this.importerService = importerService;
        this.datasetPath = Path.of(datasetPath);
        this.databaseSetupPath = Path.of(databaseSetupPath);
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        requireFile(databaseSetupPath, "Database setup SQL");
        requireFile(datasetPath, "Dataset CSV");

        try (Connection connection = dataSource.getConnection()) {
            runDatabaseSetup(connection, databaseSetupPath);
            importCsv(connection, datasetPath);
        }
    }

    public static void main(String[] args) {
        SpringApplication.run(App.class, args);
    }

    private static void runDatabaseSetup(Connection connection, Path setupPath) throws IOException {
        ScriptUtils.executeSqlScript(connection, new FileSystemResource(setupPath.toFile()));
    }

    private static void requireFile(Path path, String description) throws IOException {
        if (!Files.isRegularFile(path)) {
            throw new IOException(description + " file does not exist: " + path.toAbsolutePath());
        }
    }

    private void importCsv(Connection connection, Path csvPath) throws IOException, SQLException {
        ImportAttempt previousAttempt = importerService.getImportAttempt();
        if (previousAttempt.isSuccessful()
                && previousAttempt.getSuccessAttempt() == previousAttempt.getImportAttempts()) {
            System.out.println("Dataset was already imported successfully on attempt "
                    + previousAttempt.getSuccessAttempt() + "; skipping.");
            return;
        }

        ImportAttempt currentAttempt = importerService.startImportAttempt();
        int attemptNumber = currentAttempt.getImportAttempts();
        ensureDatasetUser(connection);
        backfillExistingRecipeHashes(connection);

        Timestamp importTime = Timestamp.valueOf(LocalDateTime.now());
        String findHashSql = "SELECT recipeId FROM recipeHashes WHERE datasetHash = ?";
        String insertRecipeSql = """
                INSERT INTO recipes
                    (postDate, userId, title, ingredients, directions, link, source, ner)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        String insertHashSql = "INSERT INTO recipeHashes (recipeId, datasetHash) VALUES (?, ?)";
        long processed = 0;
        long inserted = 0;

        try (Reader reader = Files.newBufferedReader(csvPath, StandardCharsets.UTF_8);
                CSVParser parser = CSV_FORMAT.parse(reader);
                PreparedStatement findHash = connection.prepareStatement(findHashSql);
                PreparedStatement insertRecipe = connection.prepareStatement(
                        insertRecipeSql, Statement.RETURN_GENERATED_KEYS);
                PreparedStatement insertHash = connection.prepareStatement(insertHashSql)) {
            Map<String, String> headers = findHeaders(parser);
            requireHeaders(headers);

            connection.setAutoCommit(false);
            try {
                for (CSVRecord record : parser) {
                    RecipeRow row = readRecipe(record, headers);
                    String hash = datasetHash(row);
                    findHash.setString(1, hash);
                    try (ResultSet existing = findHash.executeQuery()) {
                        if (existing.next()) {
                            processed++;
                            if (processed % BATCH_SIZE == 0) {
                                connection.commit();
                            }
                            continue;
                        }
                    }

                    insertRecipe.setTimestamp(1, importTime);
                    insertRecipe.setInt(2, DATASET_USER_ID);
                    insertRecipe.setString(3, row.title());
                    insertRecipe.setString(4, row.ingredients());
                    insertRecipe.setString(5, row.directions());
                    insertRecipe.setString(6, row.link());
                    insertRecipe.setString(7, row.source());
                    insertRecipe.setString(8, row.ner());
                    insertRecipe.executeUpdate();

                    int recipeId;
                    try (ResultSet generatedKeys = insertRecipe.getGeneratedKeys()) {
                        if (!generatedKeys.next()) {
                            throw new SQLException("MySQL did not return a recipeId for CSV record "
                                    + record.getRecordNumber());
                        }
                        recipeId = generatedKeys.getInt(1);
                    }

                    insertHash.setInt(1, recipeId);
                    insertHash.setString(2, hash);
                    insertHash.executeUpdate();
                    processed++;
                    inserted++;

                    if (processed % BATCH_SIZE == 0) {
                        connection.commit();
                        System.out.println("Processed " + processed + " CSV rows; inserted "
                                + inserted + " new recipes.");
                    }
                }

                connection.commit();
            } catch (SQLException | IOException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            }
        } finally {
            connection.setAutoCommit(true);
        }

        importerService.recordSuccessfulAttempt(attemptNumber);
        System.out.println("Finished. Processed " + processed + " CSV rows; inserted " + inserted
                + " new recipes and skipped " + (processed - inserted)
                + " existing matches. Successful attempt: " + attemptNumber + ".");
    }

    private static RecipeRow readRecipe(CSVRecord record, Map<String, String> headers)
            throws IOException {
        String title = record.get(headers.get("title"));
        String ingredients = record.get(headers.get("ingredients"));
        String directions = record.get(headers.get("directions"));
        String link = optionalValue(record.get(headers.get("link")));
        String source = optionalValue(record.get(headers.get("source")));
        String ner = optionalValue(record.get(headers.get("ner")));

        requireText(title, "title", record);
        requireText(ingredients, "ingredients", record);
        requireText(directions, "directions", record);
        requireMaxLength(title, 255, "title", record);
        requireMaxLength(link, 255, "link", record);
        requireMaxLength(source, 255, "source", record);
        requireMaxTextBytes(ingredients, "ingredients", record);
        requireMaxTextBytes(directions, "directions", record);
        requireMaxTextBytes(ner, "NER", record);
        requireJsonArray(ingredients, "ingredients", record);
        requireJsonArray(directions, "directions", record);
        if (ner != null) {
            requireJsonArray(ner, "NER", record);
        }

        return new RecipeRow(title, ingredients, directions, link, source, ner);
    }

    private static void requireText(String value, String field, CSVRecord record) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    "CSV record " + record.getRecordNumber() + " has an empty " + field);
        }
    }

    private static void requireMaxLength(String value, int maxLength, String field, CSVRecord record) {
        if (value != null && value.codePointCount(0, value.length()) > maxLength) {
            throw new IllegalArgumentException("CSV record " + record.getRecordNumber()
                    + " has a " + field + " longer than " + maxLength + " characters");
        }
    }

    private static void requireMaxTextBytes(String value, String field, CSVRecord record) {
        if (value != null && value.getBytes(StandardCharsets.UTF_8).length > 65_535) {
            throw new IllegalArgumentException("CSV record " + record.getRecordNumber()
                    + " has " + field + " larger than MySQL TEXT can store");
        }
    }

    private static void requireJsonArray(String value, String field, CSVRecord record)
            throws IOException {
        final JsonNode node;
        try {
            node = JSON.readTree(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("CSV record " + record.getRecordNumber()
                    + " has invalid JSON in " + field, exception);
        }

        if (node == null || !node.isArray()) {
            throw new IllegalArgumentException("CSV record " + record.getRecordNumber()
                    + " must contain a JSON array in " + field);
        }
    }

    private static Map<String, String> findHeaders(CSVParser parser) {
        return parser.getHeaderMap().keySet().stream()
                .collect(java.util.stream.Collectors.toMap(
                        RecipeDatasetImporter::normalizeHeader,
                        header -> header,
                        (first, ignored) -> first));
    }

    private static String normalizeHeader(String header) {
        return header.replace("\uFEFF", "").trim().toLowerCase(Locale.ROOT);
    }

    private static void requireHeaders(Map<String, String> headers) {
        for (String required : new String[] {
                "title", "ingredients", "directions", "link", "source", "ner"
        }) {
            if (!headers.containsKey(required)) {
                throw new IllegalArgumentException("CSV is missing the required column: " + required);
            }
        }
    }

    private static String optionalValue(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String datasetHash(RecipeRow row) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String value : new String[] {
                    row.title(), row.ingredients(), row.directions(), row.link(), row.source(), row.ner()
            }) {
                byte[] bytes = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
                digest.update(ByteBuffer.allocate(Integer.BYTES)
                        .putInt(bytes == null ? -1 : bytes.length)
                        .array());
                if (bytes != null) {
                    digest.update(bytes);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private static void ensureDatasetUser(Connection connection) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT username FROM users WHERE userId = ?")) {
            query.setInt(1, DATASET_USER_ID);
            try (ResultSet result = query.executeQuery()) {
                if (result.next()) {
                    String existingUsername = result.getString("username");
                    if (!DATASET_USERNAME.equals(existingUsername)) {
                        throw new SQLException("userId " + DATASET_USER_ID
                                + " already belongs to '" + existingUsername
                                + "', not the dataset import account");
                    }
                    return;
                }
            }
        }

        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO users (userId, username, password, firstName, lastName) "
                        + "VALUES (?, ?, ?, ?, ?)")) {
            insert.setInt(1, DATASET_USER_ID);
            insert.setString(2, DATASET_USERNAME);
            insert.setString(3, DATASET_PASSWORD);
            insert.setString(4, "Recipe");
            insert.setString(5, "Dataset");
            insert.executeUpdate();
        }
    }

    private static void ensureRecipeHashesTable(Connection connection) throws SQLException {
        String createTableSql = """
                CREATE TABLE IF NOT EXISTS recipeHashes (
                    recipeId INT NOT NULL,
                    datasetHash CHAR(64) NOT NULL,
                    PRIMARY KEY (recipeId),
                    UNIQUE KEY uq_recipes_dataset_hash (datasetHash),
                    FOREIGN KEY (recipeId) REFERENCES recipes(recipeId)
                )
                """;
        try (Statement statement = connection.createStatement()) {
            statement.execute(createTableSql);
        }
    }

    private static void ensureRecipeHashIndex(Connection connection) throws SQLException {
        String sql = "SELECT 1 FROM information_schema.statistics "
                + "WHERE table_schema = DATABASE() AND table_name = 'recipeHashes' "
                + "AND column_name = 'datasetHash' AND non_unique = 0";
        try (Statement query = connection.createStatement();
                ResultSet result = query.executeQuery(sql)) {
            if (!result.next()) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("CREATE UNIQUE INDEX uq_recipes_dataset_hash "
                            + "ON recipeHashes (datasetHash)");
                }
            }
        }
    }

    private static void backfillExistingRecipeHashes(Connection connection) throws SQLException {
        String selectSql = "SELECT r.recipeId, r.title, r.ingredients, r.directions, r.link, r.source, r.ner "
                + "FROM recipes r LEFT JOIN recipeHashes h ON h.recipeId = r.recipeId "
                + "WHERE r.userId = ? AND h.recipeId IS NULL";
        String findHashSql = "SELECT recipeId FROM recipeHashes WHERE datasetHash = ?";
        String insertSql = "INSERT INTO recipeHashes (recipeId, datasetHash) VALUES (?, ?)";
        long registered = 0;

        connection.setAutoCommit(false);
        try (PreparedStatement select = connection.prepareStatement(selectSql);
                PreparedStatement findHash = connection.prepareStatement(findHashSql);
                PreparedStatement insert = connection.prepareStatement(insertSql)) {
            select.setInt(1, DATASET_USER_ID);
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    int recipeId = rows.getInt("recipeId");
                    RecipeRow row = new RecipeRow(
                            rows.getString("title"),
                            rows.getString("ingredients"),
                            rows.getString("directions"),
                            optionalValue(rows.getString("link")),
                            optionalValue(rows.getString("source")),
                            optionalValue(rows.getString("ner")));
                    String hash = datasetHash(row);
                    findHash.setString(1, hash);
                    try (ResultSet existing = findHash.executeQuery()) {
                        if (existing.next()) {
                            throw new SQLException("Recipes " + recipeId + " and "
                                    + existing.getInt("recipeId")
                                    + " have identical dataset fields; resolve this duplicate before importing.");
                        }
                    }

                    insert.setInt(1, recipeId);
                    insert.setString(2, hash);
                    insert.executeUpdate();
                    registered++;

                    if (registered % BATCH_SIZE == 0) {
                        connection.commit();
                    }
                }
            }
            connection.commit();
        } catch (SQLException | RuntimeException exception) {
            connection.rollback();
            throw exception;
        } finally {
            connection.setAutoCommit(true);
        }

        if (registered > 0) {
            System.out.println("Registered " + registered
                    + " existing recipes for duplicate-safe imports.");
        }
    }

    private record RecipeRow(
            String title,
            String ingredients,
            String directions,
            String link,
            String source,
            String ner) {
    }
}
