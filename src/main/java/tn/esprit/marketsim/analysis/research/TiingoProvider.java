package tn.esprit.marketsim.analysis.research;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, donnees de recherche : barres journalieres de Tiingo (licence personnelle). Seule classe propre a
 * Tiingo : adresses, lecture du JSON, dates, nouvelles tentatives.
 *
 * <p>Deux routes, selon {@link ResearchInstrument#getRoute()} :
 * <ul>
 *   <li>actions et ETF : {@code /tiingo/daily/{ticker}/prices?startDate=&endDate=} ; chaque ligne donne les prix
 *       bruts et ajustes, les volumes, le dividende ({@code divCash}) et le facteur de division
 *       ({@code splitFactor}) ;</li>
 *   <li>crypto : {@code /tiingo/crypto/prices?tickers=&startDate=&endDate=&resampleFreq=1day} ; seulement des prix
 *       bruts, donc prix ajustes = prix bruts ({@link ResearchBar#crypto}).</li>
 * </ul>
 *
 * <p>La documentation de Tiingo ne fixe aucune limite de points par appel. Par securite, une reponse crypto qui
 * s'arrete avant la fin demandee est reprise a partir du lendemain de sa derniere barre (au plus
 * {@value #MAX_CRYPTO_RESUMES} reprises) : le calendrier crypto a une barre par jour, la derniere attendue est
 * donc la fin de la periode.
 *
 * <p>Cle : {@code app.analysis.research.tiingo.api-key}, alimentee par la variable d'environnement
 * {@code TIINGO_API_KEY}. Elle part dans l'en-tete {@code Authorization: Token ...}, jamais dans l'adresse, et
 * n'apparait ni dans les journaux ni dans les messages d'erreur.
 *
 * <p>Erreurs : 429 et erreurs serveur temporaires (500, 502, 503, 504) ou reseau -> {@value #MAX_ATTEMPTS} essais
 * au total, espaces ; 400, 401, 403, 404 -> aucune nouvelle tentative, message clair avec le texte de Tiingo.
 */
@Slf4j
@Component
public class TiingoProvider implements ResearchDataProvider {

    static final String DEFAULT_BASE_URL = "https://api.tiingo.com";

    /** Plafonds du compte gratuit de Tiingo ; jour et mois remis a zero a minuit, heure de New York. */
    static final RequestQuota.Limits FREE_PLAN = new RequestQuota.Limits("Tiingo (compte gratuit)",
            Duration.ofSeconds(1), 50, 1000, 500, ResearchPeriod.EQUITY_ZONE);

    static final int MAX_ATTEMPTS = 3;
    /** Attente avant le 2e puis le 3e essai. */
    static final List<Duration> RETRY_WAITS = List.of(Duration.ofSeconds(5), Duration.ofSeconds(15));
    /** Un en-tete Retry-After est respecte jusqu'a cette duree. */
    static final Duration MAX_RETRY_AFTER = Duration.ofSeconds(60);
    static final Set<Integer> RETRYABLE = Set.of(429, 500, 502, 503, 504);
    /** Apres trois reponses 429 : reprise conseillee dans une heure (compteurs horaires de Tiingo). */
    static final Duration TOO_MANY_RETRY_AFTER = Duration.ofHours(1);
    static final int MAX_CRYPTO_RESUMES = 5;
    static final int MAX_DETAIL_LENGTH = 200;
    /** Ticker accepte dans une adresse : lettres, chiffres, point, tiret. */
    private static final Pattern TICKER = Pattern.compile("[A-Za-z0-9.\\-]{1,32}");

    static final String MISSING_KEY = "La source Tiingo n'est pas configurée sur le serveur : définissez la "
            + "variable d'environnement TIINGO_API_KEY avec la clé de votre compte Tiingo, puis redémarrez le back. "
            + "La clé ne doit jamais être écrite dans un fichier.";

    private final ResearchHttpClient http;
    private final JsonMapper json;
    private final String apiKey;
    private final String baseUrl;
    private final Clock clock;
    private final RequestQuota quota;
    private final RequestQuota.Sleeper sleeper;

    /** Requetes faites pendant un telechargement. */
    private static final class Calls {
        int count;
    }

    @Autowired
    public TiingoProvider(ResearchHttpClient http, JsonMapper json,
                          @Value("${app.analysis.research.tiingo.api-key:}") String apiKey,
                          @Value("${app.analysis.research.tiingo.base-url:" + DEFAULT_BASE_URL + "}") String baseUrl) {
        this(http, json, apiKey, baseUrl, Clock.systemDefaultZone(),
                new RequestQuota(FREE_PLAN, Clock.systemUTC(), RequestQuota.THREAD_SLEEP), RequestQuota.THREAD_SLEEP);
    }

    TiingoProvider(ResearchHttpClient http, JsonMapper json, String apiKey, String baseUrl, Clock clock,
                   RequestQuota quota, RequestQuota.Sleeper sleeper) {
        this.http = http;
        this.json = json;
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        String base = baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl.trim();
        this.baseUrl = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.clock = clock;
        this.quota = quota;
        this.sleeper = sleeper;
    }

    @Override
    public ResearchProvider provider() {
        return ResearchProvider.TIINGO;
    }

    @Override
    public String configurationProblem() {
        return apiKey.isEmpty() ? MISSING_KEY : null;
    }

    @Override
    public Download dailyBars(ResearchInstrument instrument, ResearchPeriod period) {
        if (apiKey.isEmpty()) {
            throw ResearchSourceException.unavailable(MISSING_KEY);
        }
        String ticker = checkedTicker(instrument);
        Calls calls = new Calls();
        List<ResearchBar> bars;
        try {
            bars = instrument.getRoute() == ProviderRoute.CRYPTO
                    ? cryptoBars(instrument, ticker, period, calls)
                    : equityBars(instrument, ticker, period, calls);
        } catch (ResearchSourceException e) {
            throw e.withRequests(calls.count);                          // le journal compte aussi ces requetes
        }
        bars.sort(Comparator.comparing(ResearchBar::getDate));
        log.info("Tiingo : {} du {} : {} barre(s) en {} requête(s)", instrument.getSymbol(), period, bars.size(),
                calls.count);
        return new Download(List.copyOf(bars), calls.count);
    }

    // ----- actions et ETF -----

    private List<ResearchBar> equityBars(ResearchInstrument instrument, String ticker, ResearchPeriod period,
                                         Calls calls) {
        URI uri = URI.create(baseUrl + "/tiingo/daily/" + ticker + "/prices?startDate=" + period.start()
                + "&endDate=" + period.end());
        JsonNode root = read(get(uri, ticker, calls));
        if (!root.isArray()) {
            throw unexpected(root);
        }
        LocalDateTime importedAt = LocalDateTime.now(clock);
        List<ResearchBar> bars = new ArrayList<>();
        int line = 0;
        for (JsonNode row : root.values()) {
            line++;
            LocalDate date = date(row, line);
            if (period.contains(date)) {                                 // jamais le jour en cours ni hors periode
                bars.add(equityBar(instrument, row, date, importedAt));
            }
        }
        return bars;
    }

    /** Ligne de la route des actions -> barre au format commun. Une valeur absente reste null. */
    static ResearchBar equityBar(ResearchInstrument instrument, JsonNode row, LocalDate date,
                                 LocalDateTime importedAt) {
        ResearchBar b = new ResearchBar();
        b.setInstrument(instrument);
        b.setDate(date);
        b.setOpen(number(row, "open"));
        b.setHigh(number(row, "high"));
        b.setLow(number(row, "low"));
        b.setClose(number(row, "close"));
        b.setVolume(number(row, "volume"));
        b.setAdjOpen(number(row, "adjOpen"));
        b.setAdjHigh(number(row, "adjHigh"));
        b.setAdjLow(number(row, "adjLow"));
        b.setAdjClose(number(row, "adjClose"));
        b.setAdjVolume(number(row, "adjVolume"));
        b.setDividendCash(number(row, "divCash"));
        b.setSplitFactor(number(row, "splitFactor"));
        b.setSource(ResearchProvider.TIINGO);
        b.setImportedAt(importedAt);
        return b;
    }

    // ----- crypto -----

    private List<ResearchBar> cryptoBars(ResearchInstrument instrument, String ticker, ResearchPeriod period,
                                         Calls calls) {
        List<ResearchBar> bars = new ArrayList<>();
        LocalDate from = period.start();
        for (int resume = 0; resume <= MAX_CRYPTO_RESUMES; resume++) {
            URI uri = URI.create(baseUrl + "/tiingo/crypto/prices?tickers=" + ticker + "&startDate=" + from
                    + "&endDate=" + period.end() + "&resampleFreq=1day");
            List<ResearchBar> received = cryptoRows(instrument, ticker, read(get(uri, ticker, calls)), period, from,
                    LocalDateTime.now(clock));
            bars.addAll(received);
            if (received.isEmpty()) {
                break;
            }
            LocalDate last = received.stream().map(ResearchBar::getDate).max(Comparator.naturalOrder()).orElseThrow();
            if (!last.isBefore(period.end())) {
                break;
            }
            if (resume == MAX_CRYPTO_RESUMES) {
                log.warn("Tiingo : {} encore incomplet au {} après {} reprises", instrument.getSymbol(), last,
                        MAX_CRYPTO_RESUMES);
                break;
            }
            from = last.plusDays(1);
            log.info("Tiingo : réponse crypto arrêtée au {} (fin demandée {}) : reprise à partir du {}", last,
                    period.end(), from);
        }
        return bars;
    }

    /**
     * Reponse de la route crypto : un tableau d'objets ({@code ticker}, {@code baseCurrency},
     * {@code quoteCurrency}, {@code priceData}). Seul l'objet du ticker demande est lu ; dans {@code priceData},
     * seules les barres de la periode, a partir de {@code from}, sont gardees.
     */
    static List<ResearchBar> cryptoRows(ResearchInstrument instrument, String ticker, JsonNode root,
                                        ResearchPeriod period, LocalDate from, LocalDateTime importedAt) {
        if (!root.isArray()) {
            throw unexpectedShape();
        }
        List<ResearchBar> bars = new ArrayList<>();
        for (JsonNode item : root.values()) {
            JsonNode name = item.get("ticker");
            if (name == null || !name.isString() || !name.stringValue().equalsIgnoreCase(ticker)) {
                continue;
            }
            JsonNode prices = item.get("priceData");
            if (prices == null || !prices.isArray()) {
                continue;
            }
            int line = 0;
            for (JsonNode row : prices.values()) {
                line++;
                LocalDate date = date(row, line);
                if (period.contains(date) && !date.isBefore(from)) {
                    bars.add(ResearchBar.crypto(instrument, date, number(row, "open"), number(row, "high"),
                            number(row, "low"), number(row, "close"), number(row, "volume"), ResearchProvider.TIINGO,
                            importedAt));
                }
            }
        }
        return bars;
    }

    // ----- dates et nombres -----

    /** Date d'une ligne, ramenee au jour UTC. Absente ou illisible : la reponse entiere est refusee. */
    static LocalDate date(JsonNode row, int line) {
        JsonNode node = row.get("date");
        String text = node != null && node.isString() ? node.stringValue() : null;
        LocalDate date = text == null ? null : parseDate(text);
        if (date == null) {
            throw ResearchSourceException.unavailable("Réponse illisible de Tiingo : date absente ou invalide à la "
                    + "ligne " + line + (text == null ? "" : " (« " + abbreviate(text) + " »)") + ".");
        }
        return date;
    }

    /**
     * Date de Tiingo -> jour UTC : {@code 2020-08-31T00:00:00.000Z} (actions), {@code 2019-01-02T00:00:00+00:00}
     * (crypto), ou une date seule. Une heure sans fuseau est lue en UTC. Null si illisible.
     */
    static LocalDate parseDate(String text) {
        try {
            return OffsetDateTime.parse(text).withOffsetSameInstant(ZoneOffset.UTC).toLocalDate();
        } catch (DateTimeParseException notOffset) {
            try {
                return LocalDateTime.parse(text).toLocalDate();
            } catch (DateTimeParseException notDateTime) {
                try {
                    return LocalDate.parse(text);
                } catch (DateTimeParseException notDate) {
                    return null;
                }
            }
        }
    }

    /** Nombre d'un champ, ou null s'il est absent, nul ou n'est pas un nombre. */
    static Double number(JsonNode row, String field) {
        JsonNode node = row.get(field);
        return node != null && node.isNumber() ? node.doubleValue() : null;
    }

    // ----- requetes -----

    private String checkedTicker(ResearchInstrument instrument) {
        String ticker = instrument.getProviderTicker();
        if (ticker == null || !TICKER.matcher(ticker).matches()) {
            throw ResearchSourceException.unavailable("Ticker Tiingo invalide dans le catalogue pour "
                    + instrument.getSymbol() + " : « " + ticker + " ».");
        }
        return ticker;
    }

    /** GET avec limiteur et nouvelles tentatives ; renvoie le contenu d'une reponse 200. */
    private String get(URI uri, String ticker, Calls calls) {
        Map<String, String> headers = Map.of(
                "Authorization", "Token " + apiKey,
                "Content-Type", "application/json",
                "Accept", "application/json");
        String lastProblem = null;
        boolean lastWasTooMany = false;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            Duration wait = attempt < MAX_ATTEMPTS ? RETRY_WAITS.get(attempt - 1) : null;
            lastWasTooMany = false;
            try {
                quota.acquire(ticker);                                   // plafond atteint : exception, aucun appel
                calls.count++;
                ResearchHttpClient.Response response = http.get(uri, headers);
                log.info("Tiingo : GET {} -> HTTP {}", describe(uri), response.status());
                if (response.status() == 200) {
                    return response.body() == null ? "" : response.body();
                }
                if (!RETRYABLE.contains(response.status())) {
                    throw refused(response, ticker);
                }
                lastWasTooMany = response.status() == 429;
                lastProblem = "HTTP " + response.status()
                        + (response.status() == 429 ? " (trop de requêtes)" : " (erreur du serveur Tiingo)")
                        + " : " + detail(response.body());
                if (wait != null) {
                    wait = retryAfter(response.retryAfter(), wait);
                }
            } catch (IOException e) {
                lastProblem = networkProblem(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw ResearchSourceException.unavailable("Téléchargement Tiingo interrompu.");
            }
            log.warn("Tiingo : GET {} : essai {} sur {} échoué ({})", describe(uri), attempt, MAX_ATTEMPTS,
                    lastProblem);
            if (wait != null) {
                pause(wait);
            }
        }
        String message = "Tiingo n'a pas répondu correctement après " + MAX_ATTEMPTS + " essais (dernier problème : "
                + lastProblem + "). Réessayez plus tard.";
        if (lastWasTooMany) {
            // limite atteinte cote Tiingo : ses compteurs horaires repartent au plus tard dans une heure
            throw new QuotaExceededException(message, clock.instant().plus(TOO_MANY_RETRY_AFTER));
        }
        throw ResearchSourceException.unavailable(message);
    }

    /** Erreur sans nouvelle tentative : 400, 401, 403, 404, ou code inattendu. */
    private ResearchSourceException refused(ResearchHttpClient.Response response, String ticker) {
        int status = response.status();
        String detail = detail(response.body());
        return switch (status) {
            case 400 -> new ResearchSourceException(HttpStatus.BAD_REQUEST,
                    "Tiingo a refusé la demande (HTTP 400) : " + detail);
            case 401, 403 -> ResearchSourceException.unavailable("Tiingo a refusé la clé d'accès (HTTP " + status
                    + ") : " + detail + ". Vérifiez la variable d'environnement TIINGO_API_KEY.");
            case 404 -> new ResearchSourceException(HttpStatus.NOT_FOUND,
                    "Tiingo ne connaît pas le ticker « " + ticker + " » (HTTP 404) : " + detail);
            default -> ResearchSourceException.unavailable("Réponse inattendue de Tiingo (HTTP " + status + ") : "
                    + detail);
        };
    }

    /** Texte d'erreur de Tiingo : champ {@code detail} (ou {@code message}) du JSON, sinon debut du contenu. */
    String detail(String body) {
        if (body == null || body.isBlank()) {
            return "aucun détail";
        }
        String text = null;
        try {
            JsonNode root = json.readTree(body);
            for (String field : List.of("detail", "message")) {
                JsonNode node = root.get(field);
                if (node != null && node.isString()) {
                    text = node.stringValue();
                    break;
                }
            }
        } catch (JacksonException notJson) {
            // pas du JSON : on garde le texte brut
        }
        return hideKey(abbreviate(text != null ? text : body));
    }

    private JsonNode read(String body) {
        if (body == null || body.isBlank()) {
            throw ResearchSourceException.unavailable("Réponse vide de Tiingo.");
        }
        try {
            return json.readTree(body);
        } catch (JacksonException e) {
            throw ResearchSourceException.unavailable("Réponse illisible de Tiingo : ce n'est pas du JSON valide.");
        }
    }

    /** Reponse 200 qui n'est pas une liste de barres (par exemple un message d'erreur). */
    private ResearchSourceException unexpected(JsonNode root) {
        JsonNode node = root.isObject() ? root.get("detail") : null;
        if (node != null && node.isString()) {
            return ResearchSourceException.unavailable("Réponse inattendue de Tiingo : "
                    + hideKey(abbreviate(node.stringValue())));
        }
        return unexpectedShape();
    }

    private static ResearchSourceException unexpectedShape() {
        return ResearchSourceException.unavailable("Réponse inattendue de Tiingo : une liste de barres était attendue.");
    }

    /** {@code Retry-After} en secondes, plafonne ; sinon l'attente prevue. */
    static Duration retryAfter(String header, Duration planned) {
        if (header != null) {
            try {
                long seconds = Long.parseLong(header.trim());
                if (seconds >= 0) {
                    return seconds > MAX_RETRY_AFTER.getSeconds() ? MAX_RETRY_AFTER : Duration.ofSeconds(seconds);
                }
            } catch (NumberFormatException httpDate) {
                // date HTTP : on garde l'attente prevue
            }
        }
        return planned;
    }

    private static String networkProblem(IOException e) {
        if (e instanceof HttpConnectTimeoutException) {
            return "connexion trop longue";
        }
        if (e instanceof HttpTimeoutException) {
            return "délai d'attente dépassé";
        }
        return "erreur réseau (" + e.getClass().getSimpleName() + ")";
    }

    private void pause(Duration wait) {
        try {
            sleeper.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ResearchSourceException.unavailable("Téléchargement Tiingo interrompu.");
        }
    }

    /** Adresse pour les journaux : chemin et parametres (la cle n'y est jamais). */
    private static String describe(URI uri) {
        return uri.getRawPath() + (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery());
    }

    private String hideKey(String text) {
        return apiKey.isEmpty() ? text : text.replace(apiKey, "***");
    }

    private static String abbreviate(String text) {
        String oneLine = text.strip().replaceAll("\\s+", " ");
        return oneLine.length() <= MAX_DETAIL_LENGTH ? oneLine : oneLine.substring(0, MAX_DETAIL_LENGTH) + "…";
    }
}
