package tn.esprit.marketsim.analysis.research;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import org.springframework.stereotype.Component;

/**
 * Module 3, donnees de recherche : requetes HTTP vers un fournisseur de cours, avec delais d'attente. Isolees dans
 * ce composant pour que les tests le remplacent par un faux : aucun test n'appelle le reseau.
 *
 * <p>Ce client ne journalise rien : les en-tetes portent la cle d'acces.
 */
@Component
public class ResearchHttpClient {

    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    /** Un historique complet depuis 2000 fait 1 a 2 Mo. */
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);

    /**
     * Reponse brute.
     *
     * @param retryAfter en-tete {@code Retry-After} (secondes ou date HTTP), ou null
     */
    public record Response(int status, String body, String retryAfter) {
    }

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    /**
     * @throws IOException          reseau, delai d'attente depasse ({@link java.net.http.HttpTimeoutException})
     * @throws InterruptedException attente interrompue
     */
    public Response get(URI uri, Map<String, String> headers) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT).GET();
        headers.forEach(request::header);
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body(),
                response.headers().firstValue("Retry-After").orElse(null));
    }
}
