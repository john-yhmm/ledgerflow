package io.ledgerflow.testing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.ledgerflow.testing.TestDatabase.Role;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** The jar that would be deployed, as a process of its own, with its real background workers. */
public final class PackagedApplication implements AutoCloseable {

    private static final Path JAR = Path.of("target/ledgerflow.jar");

    private final Process process;
    private final Path log;
    private final int port;

    private PackagedApplication(Process process, Path log, int port) {
        this.process = process;
        this.log = log;
        this.port = port;
    }

    /** Returns at once. The workers may already run before {@link #awaitHealthy} succeeds. */
    public static PackagedApplication start(String name) throws IOException {
        return start(name, MerchantServer.instance().url());
    }

    public static PackagedApplication start(String name, String merchantUrl) throws IOException {
        return start(name, merchantUrl, Map.of());
    }

    public static PackagedApplication start(String name, String merchantUrl, Map<String, String> more)
            throws IOException {
        assertThat(JAR).as("the packaged application, built before these tests").exists();
        var port = freePort();
        var log = Path.of("target", "packaged-application", name + ".log");
        Files.createDirectories(log.getParent());
        var builder = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar", JAR.toString())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile());
        builder.environment().keySet().removeIf(key -> key.startsWith("LEDGERFLOW_") || key.startsWith("SPRING_"));
        builder.environment().put("SERVER_PORT", Integer.toString(port));
        builder.environment().put("LEDGERFLOW_DB_URL", TestDatabase.url());
        builder.environment().put("LEDGERFLOW_APP_PASSWORD", Role.APP.password());
        builder.environment().put("LEDGERFLOW_OPERATOR_PASSWORD", DatabaseTest.OPERATOR_PASSWORD);
        builder.environment().put("LEDGERFLOW_SIMPAY_WEBHOOK_SECRETS", SimpayWebhook.CURRENT_SECRET);
        builder.environment().put("LEDGERFLOW_MERCHANT_URL", merchantUrl);
        builder.environment().put("LEDGERFLOW_MERCHANT_WEBHOOK_SECRET", MerchantServer.SECRET);
        builder.environment().putAll(more);
        return new PackagedApplication(builder.start(), log, port);
    }

    public URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    public PackagedApplication awaitHealthy() {
        await("the packaged application to start, see " + log)
                .atMost(Duration.ofSeconds(60))
                .ignoreExceptions()
                .until(() -> {
                    assertThat(process.isAlive()).isTrue();
                    try (var client = HttpClient.newHttpClient()) {
                        var request = HttpRequest.newBuilder(uri("/actuator/health"))
                                .timeout(Duration.ofSeconds(5))
                                .build();
                        return client.send(request, BodyHandlers.discarding()).statusCode() == 200;
                    }
                });
        return this;
    }

    /** Like a power cut for the process: no shutdown hook, no finally block, no rollback sent to the database. */
    public void kill() {
        process.destroyForcibly();
        assertThat(endsWithin(10)).isTrue();
    }

    public List<String> log() throws IOException {
        return Files.readAllLines(log);
    }

    @Override
    public void close() {
        process.destroy();
        if (!endsWithin(30)) {
            kill();
            throw new AssertionError("The application did not shut down within 30 seconds, see " + log);
        }
    }

    private boolean endsWithin(int seconds) {
        try {
            return process.waitFor(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static int freePort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
