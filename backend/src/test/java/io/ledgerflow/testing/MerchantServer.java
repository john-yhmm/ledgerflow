package io.ledgerflow.testing;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/** The merchant's side of the notifications: a real HTTP server whose behaviour each test decides. */
public final class MerchantServer {

    public static final String SECRET = SimpayWebhook.secretOf("merchant-secret-0000000000000001");

    @FunctionalInterface
    public interface Behaviour {
        void answer(HttpExchange exchange) throws IOException;
    }

    private static final MerchantServer INSTANCE = new MerchantServer();

    private final HttpServer server;
    private final List<SimpayWebhook> received = new CopyOnWriteArrayList<>();
    private volatile Behaviour behaviour;

    private MerchantServer() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", this::handle);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
    }

    public static MerchantServer instance() {
        return INSTANCE;
    }

    public static Behaviour status(int status) {
        return exchange -> exchange.sendResponseHeaders(status, -1);
    }

    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/notifications";
    }

    /** Forgets everything received and accepts again. */
    public void reset() {
        received.clear();
        behaviour = status(204);
    }

    public void behave(Behaviour next) {
        behaviour = next;
    }

    /** In the order of arrival, also those that were then refused. */
    public List<SimpayWebhook> received() {
        return List.copyOf(received);
    }

    private void handle(HttpExchange exchange) {
        try (exchange) {
            var headers = exchange.getRequestHeaders();
            received.add(new SimpayWebhook(
                    headers.getFirst("webhook-id"),
                    Long.parseLong(headers.getFirst("webhook-timestamp")),
                    exchange.getRequestBody().readAllBytes(),
                    headers.getFirst("webhook-signature")));
            behaviour.answer(exchange);
        } catch (IOException e) {
            // The sender gave up waiting. Tests look at what it recorded.
        }
    }
}
