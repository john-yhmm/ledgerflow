package io.ledgerflow.testing;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import org.flywaydb.core.Flyway;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * One real PostgreSQL for the whole test run, prepared the same way as the local one: the image from compose.yaml, the
 * roles from db/bootstrap and the migrations from db/migration, run by the owner role.
 */
public final class TestDatabase {

    /** The three logins that exist. Tests use APP unless they say why not. */
    public enum Role {
        APP("ledgerflow_app", "test-app-password"),
        OWNER("ledgerflow_owner", "test-owner-password"),
        SUPERUSER("postgres", "test-superuser-password");

        private final String username;
        private final String password;

        Role(String username, String password) {
            this.username = username;
            this.password = password;
        }

        public String username() {
            return username;
        }

        public String password() {
            return password;
        }
    }

    private static final PostgreSQLContainer CONTAINER = start();

    private TestDatabase() {}

    public static String url() {
        return CONTAINER.getJdbcUrl();
    }

    public static Connection connect(Role role) throws SQLException {
        return DriverManager.getConnection(url(), role.username(), role.password());
    }

    /** Freezes PostgreSQL. Connections stay open and nothing answers, as after a network failure nobody noticed. */
    public static void pause() {
        CONTAINER
                .getDockerClient()
                .pauseContainerCmd(CONTAINER.getContainerId())
                .exec();
    }

    public static void resume() {
        CONTAINER
                .getDockerClient()
                .unpauseContainerCmd(CONTAINER.getContainerId())
                .exec();
    }

    /**
     * Only a superuser can do this: the replica setting switches off the triggers that protect the journal, also for
     * the owner.
     */
    public static void emptyTables() throws SQLException {
        try (var superuser = connect(Role.SUPERUSER);
                var command = superuser.createStatement()) {
            command.execute("SET session_replication_role = replica");
            command.execute("""
                    DO $$
                    BEGIN
                        EXECUTE (
                            SELECT 'TRUNCATE ' || string_agg(format('%I.%I', schemaname, tablename), ', ')
                            FROM pg_tables
                            WHERE schemaname IN ('ledger', 'payments', 'messaging', 'audit', 'orders')
                              AND tablename <> 'ledger_account');
                    END $$""");
        }
    }

    private static PostgreSQLContainer start() {
        var container = new PostgreSQLContainer(imageFromComposeFile())
                .withDatabaseName("ledgerflow")
                .withUsername(Role.SUPERUSER.username())
                .withPassword(Role.SUPERUSER.password())
                .withEnv("LEDGERFLOW_OWNER_PASSWORD", Role.OWNER.password())
                .withEnv("LEDGERFLOW_APP_PASSWORD", Role.APP.password())
                .withCopyFileToContainer(
                        MountableFile.forHostPath("db/bootstrap/01-roles.sh", 0755),
                        "/docker-entrypoint-initdb.d/01-roles.sh");
        container.start();
        Flyway.configure()
                .dataSource(container.getJdbcUrl(), Role.OWNER.username(), Role.OWNER.password())
                .locations("filesystem:db/migration")
                .defaultSchema("flyway")
                .validateMigrationNaming(true)
                .load()
                .migrate();
        return container;
    }

    private static DockerImageName imageFromComposeFile() {
        try (var lines = Files.lines(Path.of("../compose.yaml"))) {
            var image = lines.map(String::strip)
                    .filter(line -> line.startsWith("image: postgres:"))
                    .map(line -> line.substring("image: ".length()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException("No PostgreSQL image in compose.yaml"));
            return DockerImageName.parse(image).asCompatibleSubstituteFor("postgres");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
