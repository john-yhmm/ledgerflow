package io.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.ledgerflow.testing.DatabaseTest;
import io.ledgerflow.testing.MerchantServer;
import io.ledgerflow.testing.PackagedApplication;
import io.ledgerflow.testing.SimpayWebhook;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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

            assertThat(run("send", "captured", "pay_1", "100000", "--id=msg_1", "--times=3", url))
                    .isZero();
            assertThat(run("send", "captured", "pay_1", "100000", "--id=msg_2", url))
                    .isZero();
            assertThat(run("send", "authorized", "pay_1", url)).isZero();
            assertThat(run("send", "captured", "pay_1", "100000", "--tamper", url))
                    .isEqualTo(1);
            assertThat(run("send", "captured", "pay_1", "100000", "--age=3600", url))
                    .isEqualTo(1);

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
        assertThat(Files.readAllLines(merchantLog).stream().filter(line -> line.startsWith("received")))
                .hasSize(2)
                .noneMatch(line -> line.contains("WRONG SIGNATURE"));
    }

    private int run(String... arguments) throws Exception {
        var process = simulator(List.of(arguments), directory.resolve("send.log"));
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return process.exitValue();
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
