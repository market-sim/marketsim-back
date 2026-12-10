package tn.esprit.marketsim.analysis.research.ai;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, service IA (phase 6) : client HTTP du service Python qui sert le modele v1 (exploratoire).
 *
 * <ul>
 *   <li>Adresse : propriete {@code app.analysis.research.ai.base-url}, par defaut {@code http://127.0.0.1:8093}
 *       (valeur ecrite ici, comme {@code app.analysis.research.export-dir} : application.properties n'est pas
 *       modifie).</li>
 *   <li>Delais courts : connexion 2 s, lecture 10 s par defaut ({@code connect-timeout-ms}, {@code read-timeout-ms}).</li>
 *   <li>Service arrete, injoignable ou trop lent : {@link IaServiceUnavailableException} (503) avec un message en
 *       francais ; signaux refuses par le service (422) : {@link IaServiceRejectedException} avec son message.</li>
 * </ul>
 */
@Component
public class IaServiceClient {

    public static final String STOPPED = "Service IA arrêté : lancez ai-services/module3/start-ia.bat";

    private final JsonMapper json;
    private final URI base;
    private final Duration connectTimeout;
    private final Duration readTimeout;
    private final HttpClient http;

    public IaServiceClient(JsonMapper json,
                           @Value("${app.analysis.research.ai.base-url:http://127.0.0.1:8093}") String baseUrl,
                           @Value("${app.analysis.research.ai.connect-timeout-ms:2000}") long connectTimeoutMs,
                           @Value("${app.analysis.research.ai.read-timeout-ms:10000}") long readTimeoutMs) {
        this.json = json;
        this.base = URI.create(baseUrl.endsWith("/") ? baseUrl : baseUrl + "/");
        this.connectTimeout = Duration.ofMillis(connectTimeoutMs);
        this.readTimeout = Duration.ofMillis(readTimeoutMs);
        this.http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(connectTimeout).build();
    }

    public String baseUrl() {
        return base.toString();
    }

    public IaApi.Health health() {
        return send(get("health"), "health", IaApi.Health.class);
    }

    public IaApi.ModelInfo model() {
        return send(get("model"), "model", IaApi.ModelInfo.class);
    }

    public IaApi.PredictResponse predict(List<IaApi.Signal> signals) {
        return send(post("predict", signals), "predict", IaApi.PredictResponse.class);
    }

    public IaApi.ExplainResponse explain(List<IaApi.Signal> signals) {
        return send(post("explain", signals), "explain", IaApi.ExplainResponse.class);
    }

    private HttpRequest get(String path) {
        return HttpRequest.newBuilder(base.resolve(path)).timeout(readTimeout).GET().build();
    }

    private HttpRequest post(String path, List<IaApi.Signal> signals) {
        String body = json.writeValueAsString(new IaApi.Batch(signals));
        return HttpRequest.newBuilder(base.resolve(path)).timeout(readTimeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
    }

    private <T> T send(HttpRequest request, String route, Class<T> type) {
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (HttpConnectTimeoutException e) {
            throw new IaServiceUnavailableException(STOPPED + " (connexion impossible à " + baseUrl() + " en "
                    + seconds(connectTimeout) + ").");
        } catch (HttpTimeoutException e) {
            throw new IaServiceUnavailableException("Le service IA ne répond pas : délai de lecture de "
                    + seconds(readTimeout) + " dépassé (/" + route + "). Vérifiez qu'il tourne, ou relancez "
                    + "ai-services/module3/start-ia.bat.");
        } catch (IOException e) {
            throw new IaServiceUnavailableException(STOPPED + " (aucune réponse à " + baseUrl() + ").");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IaServiceUnavailableException("Appel au service IA interrompu (/" + route + ").");
        }
        int status = response.statusCode();
        if (status == 422) {
            throw new IaServiceRejectedException("Le service IA a refusé les signaux : " + message(response.body()));
        }
        if (status != 200) {
            throw new IaServiceUnavailableException("Le service IA a répondu une erreur (HTTP " + status + " sur /"
                    + route + ") : " + message(response.body()));
        }
        try {
            return json.readValue(response.body(), type);
        } catch (JacksonException e) {
            throw new IaServiceUnavailableException("Réponse illisible du service IA (/" + route + ") : est-ce bien "
                    + "le service du module 3 à l'adresse " + baseUrl() + " ?");
        }
    }

    /** Champ « message » de la reponse (format du service), sinon debut du texte. */
    private String message(String body) {
        try {
            JsonNode node = json.readTree(body);
            if (node.hasNonNull("message")) {
                return node.path("message").asString();
            }
        } catch (JacksonException e) {
            // texte brut : on en garde le debut
        }
        String text = body == null ? "" : body.strip();
        return text.isEmpty() ? "réponse vide" : text.substring(0, Math.min(200, text.length()));
    }

    private static String seconds(Duration d) {
        long ms = d.toMillis();
        return ms % 1000 == 0 ? (ms / 1000) + " s" : ms + " ms";
    }
}
