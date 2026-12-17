import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Plays the two parties outside LedgerFlow: the payment provider that sends webhooks, and the merchant that receives
 * notifications. Written from docs/architecture/webhook-contract.md. It shares no code with the backend on purpose: if
 * both used the same signature code, a mistake in it would go unnoticed.
 *
 * <p>Needs only a JDK: {@code java simulator/ProviderSimulator.java help}
 */
public final class ProviderSimulator {

    private static final String HELP = """
            Usage:
              send authorized|failed PAYMENT_ID [options]
              send captured PAYMENT_ID AMOUNT_IN_SATANG [options]
                --id=ID          webhook id; default: a new one
                --times=N        send the same webhook N times at once
                --at=TIME        when the event happened, such as 2026-12-01T10:00:00+07:00; default: now.
                                 Two captures of a payment at different times count as two charges.
                --currency=CODE  default THB
                --age=SECONDS    pretend it was sent that long ago
                --tamper         change the amount after signing
                --url=URL        default http://127.0.0.1:8080/webhooks/simpay
              receive [options]
                --port=PORT      default 8090
                --refuse=N       answer 500 to the first N notifications

            Secrets come from the environment:
              LEDGERFLOW_SIMPAY_WEBHOOK_SECRETS   used by send; the first one if there are several
              LEDGERFLOW_MERCHANT_WEBHOOK_SECRET  used by receive

            send ends with status 0 if every webhook was answered with 200, otherwise with 1.""";

    public static void main(String[] arguments) throws Exception {
        var words = new ArrayList<String>();
        var options = new ConcurrentHashMap<String, String>();
        for (var argument : arguments) {
            if (argument.startsWith("--")) {
                var parts = argument.substring(2).split("=", 2);
                options.put(parts[0], parts.length == 2 ? parts[1] : "true");
            } else {
                words.add(argument);
            }
        }
        switch (words.isEmpty() ? "help" : words.getFirst()) {
            case "send" -> System.exit(send(words, options) ? 0 : 1);
            case "receive" -> receive(options);
            default -> System.out.println(HELP);
        }
    }

    // The provider ---------------------------------------------------------------------------------------------------

    private static boolean send(List<String> words, ConcurrentHashMap<String, String> options) throws Exception {
        var type = words.get(1);
        var payment = words.get(2);
        var amount = type.equals("captured")
                ? ", \"amountMinor\": %d, \"currency\": \"%s\""
                        .formatted(Long.parseLong(words.get(3)), options.getOrDefault("currency", "THB"))
                : "";
        var body = """
                {"type": "payment.%s", "timestamp": "%s", "data": {"paymentId": "%s"%s}}"""
                .formatted(type, options.getOrDefault("at", Instant.now().toString()), payment, amount);

        var id = options.getOrDefault("id", "msg_" + UUID.randomUUID());
        var timestamp = Instant.now().getEpochSecond() - Long.parseLong(options.getOrDefault("age", "0"));
        var secret = environment("LEDGERFLOW_SIMPAY_WEBHOOK_SECRETS").split(",")[0];
        var signature = sign(secret, id, timestamp, body.getBytes(UTF_8));
        var sent = options.containsKey("tamper") ? body.replace("\"amountMinor\": ", "\"amountMinor\": 9") : body;

        var request = HttpRequest.newBuilder(
                        URI.create(options.getOrDefault("url", "http://127.0.0.1:8080/webhooks/simpay")))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("webhook-id", id)
                .header("webhook-timestamp", Long.toString(timestamp))
                .header("webhook-signature", signature)
                .POST(HttpRequest.BodyPublishers.ofString(sent))
                .build();
        try (var client = HttpClient.newHttpClient()) {
            var answers = new ArrayList<java.util.concurrent.CompletableFuture<HttpResponse<Void>>>();
            for (var i = 0; i < Integer.parseInt(options.getOrDefault("times", "1")); i++) {
                answers.add(client.sendAsync(request, HttpResponse.BodyHandlers.discarding()));
            }
            var allStored = true;
            for (var answer : answers) {
                var status = answer.join().statusCode();
                System.out.printf("sent %s %s for %s -> %d%n", id, type, payment, status);
                allStored &= status == 200;
            }
            return allStored;
        }
    }

    // The merchant ---------------------------------------------------------------------------------------------------

    private static void receive(ConcurrentHashMap<String, String> options) throws Exception {
        var secret = environment("LEDGERFLOW_MERCHANT_WEBHOOK_SECRET");
        var toRefuse = new AtomicInteger(Integer.parseInt(options.getOrDefault("refuse", "0")));
        var accepted = ConcurrentHashMap.<String>newKeySet();
        var port = Integer.parseInt(options.getOrDefault("port", "8090"));

        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                var id = exchange.getRequestHeaders().getFirst("webhook-id");
                var timestamp = exchange.getRequestHeaders().getFirst("webhook-timestamp");
                var signature = exchange.getRequestHeaders().getFirst("webhook-signature");
                var body = exchange.getRequestBody().readAllBytes();

                String verdict;
                int status;
                if (id == null || timestamp == null || !isGenuine(secret, id, timestamp, body, signature)) {
                    verdict = "WRONG SIGNATURE";
                    status = 401;
                } else if (toRefuse.getAndDecrement() > 0) {
                    verdict = "refused on purpose";
                    status = 500;
                } else {
                    // What every receiver has to do, because delivery is "at least once".
                    verdict = accepted.add(id) ? "new" : "repeated, already known";
                    status = 204;
                }
                System.out.printf("received %s %s -> %d %s%n", id, verdict, status, new String(body, UTF_8));
                exchange.sendResponseHeaders(status, -1);
            }
        });
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        System.out.printf("listening on http://127.0.0.1:%d%n", server.getAddress().getPort());
    }

    private static boolean isGenuine(String secret, String id, String timestamp, byte[] body, String signature) {
        var sentAt = Long.parseLong(timestamp);
        return Math.abs(Instant.now().getEpochSecond() - sentAt) <= 300
                && sign(secret, id, sentAt, body).equals(signature);
    }

    // Standard Webhooks ---------------------------------------------------------------------------------------------

    private static String sign(String secret, String id, long timestamp, byte[] body) {
        try {
            var key = Base64.getDecoder().decode(secret.substring("whsec_".length()));
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update((id + "." + timestamp + ".").getBytes(UTF_8));
            return "v1," + Base64.getEncoder().encodeToString(mac.doFinal(body));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String environment(String name) {
        var value = System.getenv(name);
        if (value == null || value.isBlank()) {
            System.err.println(name + " is not set. Start the simulator with scripts/simulator.sh.");
            System.exit(2);
        }
        return value;
    }
}
