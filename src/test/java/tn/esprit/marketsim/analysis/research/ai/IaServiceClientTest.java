package tn.esprit.marketsim.analysis.research.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.json.JsonMapper;

/**
 * Client du service IA contre un faux service HTTP local (serveur du JDK, port libre choisi par le systeme) :
 * reponses normales, refus 422, erreur 500, reponse illisible, service arrete, delai depasse. Aucun vrai service.
 */
class IaServiceClientTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static final String HEALTH = """
            {"state":"UP","service":"module3-ia","startedAt":"2026-12-10T18:00:00+01:00",
             "status":{"code":"EXPLORATORY","label":"exploratoire, non validé par un test propre",
                       "explanation":"…","reference":{"phase":5}},
             "model":{"name":"test-etendu-v1-lr_C1.0_v1","approach":"lr_C1.0_v1","featureVersion":"m3-features-v1",
                      "modelCardSha256":"carte","joblibSha256":"joblib"},
             "hashes":{"modelCard":"carte"},"registry":"…","singleCore":true,"champFutur":1}""";

    private HttpServer server;
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String reply = "{}";
    private volatile long delayMs = 0;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        byte[] bytes = reply.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private IaServiceClient client(long readTimeoutMs) {
        return new IaServiceClient(JSON, "http://127.0.0.1:" + server.getAddress().getPort(), 1000, readTimeoutMs);
    }

    @Test
    void healthIsReadAndUnknownFieldsAreIgnored() {
        reply = HEALTH;
        IaApi.Health h = client(2000).health();
        assertEquals("UP", h.state());
        assertEquals("EXPLORATORY", h.status().code());
        assertEquals("carte", h.model().modelCardSha256());
        assertTrue(h.singleCore());
    }

    @Test
    void predictSendsNamedFeaturesWithNullsAndExactDoubles() throws Exception {
        reply = """
                {"status":"EXPLORATORY","statusLabel":"exploratoire, non validé par un test propre",
                 "model":{"name":"m","approach":"lr_C1.0_v1"},"threshold":0.40893516099390276,"count":1,
                 "results":[{"id":"C:MACD:2021-04-21","probability":0.670757168966498,"decision":"ACCEPTER",
                             "accepted":true}]}""";
        Map<String, Double> features = new LinkedHashMap<>();
        features.put("rsi_14", 56.990881635559305);
        features.put("dist_sma_200", null);
        features.put("cat_etf", 1.0);
        IaApi.PredictResponse r = client(2000).predict(List.of(new IaApi.Signal("C:MACD:2021-04-21", features)));

        assertEquals(0.670757168966498, r.results().get(0).probability());
        assertTrue(r.results().get(0).accepted());
        assertEquals("EXPLORATORY", r.status());
        var sent = JSON.readTree(lastBody.get()).path("signals").get(0).path("features");
        assertEquals(56.990881635559305, sent.path("rsi_14").doubleValue());       // meme double, au bit pres
        assertTrue(sent.has("dist_sma_200") && sent.path("dist_sma_200").isNull());  // null envoye, pas omis
        assertEquals(List.of("rsi_14", "dist_sma_200", "cat_etf"), List.copyOf(sent.propertyNames()));
    }

    @Test
    void a422IsRelayedWithTheServiceMessage() {
        status = 422;
        reply = "{\"message\":\"1 problème(s) dans les signaux ; premier : signal 0, rsi_14 : variable manquante.\","
                + "\"errors\":[],\"status\":\"EXPLORATORY\"}";
        IaServiceRejectedException e = assertThrows(IaServiceRejectedException.class,
                () -> client(2000).predict(List.of(new IaApi.Signal("x", Map.of()))));
        assertTrue(e.getMessage().contains("rsi_14 : variable manquante"), e.getMessage());
    }

    @Test
    void aServerErrorOrAnUnreadableReplyGives503Messages() {
        status = 500;
        reply = "Internal Server Error";
        IaServiceUnavailableException e = assertThrows(IaServiceUnavailableException.class, () -> client(2000).model());
        assertTrue(e.getMessage().contains("HTTP 500"), e.getMessage());

        status = 200;
        reply = "<html>pas du JSON</html>";
        e = assertThrows(IaServiceUnavailableException.class, () -> client(2000).health());
        assertTrue(e.getMessage().startsWith("Réponse illisible du service IA"), e.getMessage());
    }

    @Test
    void aStoppedServiceGivesAClearFrenchMessage() {
        IaServiceClient client = client(2000);
        server.stop(0);
        IaServiceUnavailableException e = assertThrows(IaServiceUnavailableException.class, client::health);
        assertTrue(e.getMessage().startsWith(IaServiceClient.STOPPED), e.getMessage());
        assertFalse(e.getMessage().contains("Exception"), e.getMessage());
    }

    @Test
    void aSlowServiceGivesATimeoutMessage() {
        reply = HEALTH;
        delayMs = 1500;
        long started = System.currentTimeMillis();
        IaServiceUnavailableException e = assertThrows(IaServiceUnavailableException.class,
                () -> client(300).health());
        assertTrue(System.currentTimeMillis() - started < 1400, "le delai de lecture n'a pas coupe l'appel");
        assertTrue(e.getMessage().contains("délai de lecture de 300 ms dépassé"), e.getMessage());
    }

    @Test
    void defaultsAreWrittenInTheCodeLocalAddressAndShortTimeouts() {
        List<String> defaults = new java.util.ArrayList<>();
        for (var annotations : IaServiceClient.class.getConstructors()[0].getParameterAnnotations()) {
            for (var a : annotations) {
                if (a instanceof org.springframework.beans.factory.annotation.Value v) {
                    defaults.add(v.value());
                }
            }
        }
        assertEquals(List.of("${app.analysis.research.ai.base-url:http://127.0.0.1:8093}",
                "${app.analysis.research.ai.connect-timeout-ms:2000}",
                "${app.analysis.research.ai.read-timeout-ms:10000}"), defaults);
    }
}
