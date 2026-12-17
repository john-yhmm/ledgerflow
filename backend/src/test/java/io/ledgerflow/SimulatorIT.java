package io.ledgerflow;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;
import static org.awaitility.Awaitility.await;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.MerchantServer;
import io.ledgerflow.testing.PackagedApplication;
import io.ledgerflow.testing.SimpayWebhook;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The simulator and the packaged application, each as a process of its own. They share only the written contract, so this
 * also shows that the contract is complete.
 */
class SimulatorIT extends DatabaseTest {

    @Autowired
    JdbcClient database;

    @TempDir
    Path directory;

    @Test
    void a_difficult_provider_and_a_difficult_merchant_end_in_one_capture() throws Exception {
        registerPayment("pay_1", 100_000);
        var port = freePort();
        var merchantLog = directory.resolve("merchant.log");
        var merchant = simulator(List.of("receive", "--port=" + port, "--refuse=1"), merchantLog);
        try (var application = PackagedApplication.start("simulator", "http://127.0.0.1:" + port)
                .awaitHealthy()) {
            var url = "--url=" + application.uri("/webhooks/simpay");

            var at = "--at=2026-12-01T10:00:00+07:00";

            assertThat(run("send", "captured", "pay_1", "100000", at, "--id=msg_1", "--times=3", url))
                    .hasSize(3)
                    .allMatch(line -> line.endsWith("-> 200"));
            assertThat(run("send", "captured", "pay_1", "100000", at, "--id=msg_2", url))
                    .singleElement(STRING)
                    .endsWith("-> 200");
            assertThat(run("send", "authorized", "pay_1", url))
                    .singleElement(STRING)
                    .endsWith("-> 200");
            assertThat(run("send", "captured", "pay_1", "100000", at, "--tamper", url))
                    .singleElement(STRING)
                    .endsWith("-> 401");
            assertThat(run("send", "captured", "pay_1", "100000", at, "--age=3600", url))
                    .singleElement(STRING)
                    .endsWith("-> 401");

            // Refused once by the merchant, so this includes the first wait of five seconds.
            await("the second delivery")
                    .atMost(Duration.ofSeconds(30))
                    .untilAsserted(
                            () -> assertThat(Files.readString(merchantLog)).contains(" new -> 204"));
            await("the end of all events")
                    .atMost(Duration.ofSeconds(10))
                    .untilAsserted(
                            () -> assertThat(database.sql("SELECT status FROM payments.provider_event ORDER BY status")
                                            .query(String.class)
                                            .list())
                                    .containsExactly("IGNORED", "IGNORED", "PROCESSED"));
        } finally {
            merchant.destroy();
        }

        expectCaptures(100_000);
        assertThat(received(merchantLog)).hasSize(2).noneMatch(line -> line.contains("WRONG SIGNATURE"));
    }

    @Test
    void the_simulated_merchant_recognises_forgeries_and_repetitions() throws Exception {
        var port = freePort();
        var log = directory.resolve("merchant.log");
        var merchant = simulator(List.of("receive", "--port=" + port), log);
        try {
            await("the merchant to listen")
                    .atMost(Duration.ofSeconds(20))
                    .untilAsserted(() -> assertThat(Files.readString(log)).contains("listening"));
            var body = "{}".getBytes(UTF_8);
            var now = Instant.now().getEpochSecond();
            var genuine = SimpayWebhook.signed("evt_1", now, body, MerchantServer.SECRET);

            assertThat(post(port, genuine)).isEqualTo(204);
            assertThat(post(port, genuine)).isEqualTo(204);
            assertThat(post(port, SimpayWebhook.signed("evt_2", now, body, SimpayWebhook.CURRENT_SECRET)))
                    .isEqualTo(401);
            assertThat(post(port, SimpayWebhook.signed("evt_3", now - 3_600, body, MerchantServer.SECRET)))
                    .isEqualTo(401);

            await("four log lines")
                    .atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(received(log)).hasSize(4));
            assertThat(received(log).get(0)).contains("evt_1 new");
            assertThat(received(log).get(1)).contains("evt_1 repeated, already known");
            assertThat(received(log).get(2)).contains("evt_2 WRONG SIGNATURE");
            assertThat(received(log).get(3)).contains("evt_3 WRONG SIGNATURE");
        } finally {
            merchant.destroy();
        }
    }

    private static List<String> received(Path log) throws IOException {
        return Files.readAllLines(log).stream()
                .filter(line -> line.startsWith("received"))
                .toList();
    }

    private static int post(int port, SimpayWebhook notification) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port))
                    .header("webhook-id", notification.id())
                    .header("webhook-timestamp", Long.toString(notification.timestamp()))
                    .header("webhook-signature", notification.signature())
                    .POST(BodyPublishers.ofByteArray(notification.body()))
                    .build();
            return client.send(request, BodyHandlers.discarding()).statusCode();
        }
    }

    /** Returns what the simulator printed: one line for each answer. */
    private List<String> run(String... arguments) throws Exception {
        var log = directory.resolve("send.log");
        var process = simulator(List.of(arguments), log);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        var answers = Files.readAllLines(log);
        assertThat(process.exitValue()).isEqualTo(answers.stream().allMatch(line -> line.endsWith("-> 200")) ? 0 : 1);
        return answers;
    }

    private static Process simulator(List<String> arguments, Path log) throws IOException {
        var command = new ArrayList<String>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("../simulator/ProviderSimulator.java");
        command.addAll(arguments);
        var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("LEDGERFLOW_SIMPAY_WEBHOOK_SECRETS", SimpayWebhook.CURRENT_SECRET);
        builder.environment().put("LEDGERFLOW_MERCHANT_WEBHOOK_SECRET", MerchantServer.SECRET);
        return builder.start();
    }

    private static int freePort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
