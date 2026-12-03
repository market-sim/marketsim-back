package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

import tn.esprit.marketsim.analysis.research.ResearchDataProvider.Download;
import tn.esprit.marketsim.analysis.research.ResearchHttpClient.Response;
import tools.jackson.databind.json.JsonMapper;

/**
 * Fournisseur Tiingo : le client HTTP est simule (Mockito), aucun test n'appelle le reseau. Les reponses ont le
 * format exact de Tiingo, mais toutes les valeurs sont INVENTEES (ticker TEST, crypto testusd) : aucune donnee
 * reelle de Tiingo n'est dans le depot.
 */
class TiingoProviderTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** Fausse cle, assez particuliere pour etre cherchee dans les adresses et les messages. */
    private static final String KEY = "cle-de-test-0123456789abcdef";
    private static final String BASE = "https://tiingo.test";

    private ResearchHttpClient http;
    private TestClock clock;
    /** Attentes entre deux essais (les attentes d'espacement du limiteur sont a part). */
    private List<Duration> retryWaits;
    private TiingoProvider provider;

    private static final ResearchInstrument STOCK = ResearchInstrument.of("TEST", "Action de test",
            ResearchCategory.STOCK, ResearchProvider.TIINGO, "TEST", ProviderRoute.EQUITY,
            TradingCalendar.TRADING_DAYS, true, "Test", null);
    private static final ResearchInstrument COIN = ResearchInstrument.of("TEST/USD", "Crypto de test",
            ResearchCategory.CRYPTO, ResearchProvider.TIINGO, "testusd", ProviderRoute.CRYPTO,
            TradingCalendar.ALL_DAYS, false, "Test face au dollar", null);

    /**
     * Action fictive TEST au format de {@code /tiingo/daily/TEST/prices} : dividende de 0,82 le 27/08/2020,
     * division par 4 le 31/08/2020 (cours brut divise par environ 4, cours ajuste continu). Le 25/08 est avant
     * la periode demandee ; le 02/09 est le jour en cours (barre incomplete).
     */
    static final String STOCK_JSON = """
            [{"date":"2020-08-25T00:00:00.000Z","close":400.0,"high":402.0,"low":394.0,"open":395.0,"volume":900000,\
            "adjClose":100.0,"adjHigh":100.5,"adjLow":98.5,"adjOpen":98.75,"adjVolume":3600000,"divCash":0.0,"splitFactor":1.0},
            {"date":"2020-08-26T00:00:00.000Z","close":405.0,"high":410.0,"low":398.0,"open":400.0,"volume":1000000,\
            "adjClose":101.25,"adjHigh":102.5,"adjLow":99.5,"adjOpen":100.0,"adjVolume":4000000,"divCash":0.0,"splitFactor":1.0},
            {"date":"2020-08-27T00:00:00.000Z","close":400.0,"high":406.0,"low":395.0,"open":404.0,"volume":1100000,\
            "adjClose":100.0,"adjHigh":101.5,"adjLow":98.75,"adjOpen":101.0,"adjVolume":4400000,"divCash":0.82,"splitFactor":1.0},
            {"date":"2020-08-28T00:00:00.000Z","close":404.0,"high":408.0,"low":399.0,"open":401.0,"volume":1200000,\
            "adjClose":101.0,"adjHigh":102.0,"adjLow":99.75,"adjOpen":100.25,"adjVolume":4800000,"divCash":0.0,"splitFactor":1.0},
            {"date":"2020-08-31T00:00:00.000Z","close":103.0,"high":104.0,"low":100.0,"open":102.0,"volume":5000000,\
            "adjClose":103.0,"adjHigh":104.0,"adjLow":100.0,"adjOpen":102.0,"adjVolume":5000000,"divCash":0.0,"splitFactor":4.0},
            {"date":"2020-09-01T00:00:00.000Z","close":105.5,"high":106.0,"low":103.0,"open":103.5,"volume":4500000,\
            "adjClose":105.5,"adjHigh":106.0,"adjLow":103.0,"adjOpen":103.5,"adjVolume":4500000,"divCash":0.0,"splitFactor":1.0},
            {"date":"2020-09-02T00:00:00.000Z","close":106.0,"high":107.0,"low":104.0,"open":105.0,"volume":100000,\
            "adjClose":106.0,"adjHigh":107.0,"adjLow":104.0,"adjOpen":105.0,"adjVolume":100000,"divCash":0.0,"splitFactor":1.0}]
            """;

    /**
     * Crypto fictive au format de {@code /tiingo/crypto/prices} : un objet par ticker, barres dans
     * {@code priceData}. Le 15/03/2021 est le jour UTC en cours ; l'objet « otherusd » ne doit pas etre lu.
     */
    static final String COIN_JSON = """
            [{"ticker":"testusd","baseCurrency":"test","quoteCurrency":"usd","priceData":[
            {"date":"2021-03-12T00:00:00+00:00","open":100.5,"high":110.25,"low":95.0,"close":105.75,\
            "volume":1234.5678,"volumeNotional":130556.04,"tradesDone":4321.0},
            {"date":"2021-03-13T00:00:00+00:00","open":105.75,"high":112.0,"low":104.0,"close":111.125,\
            "volume":2345.25,"volumeNotional":260620.09,"tradesDone":5432.0},
            {"date":"2021-03-14T00:00:00+00:00","open":111.125,"high":111.5,"low":101.0,"close":102.0,\
            "volume":3456.0,"volumeNotional":352512.0,"tradesDone":6543.0},
            {"date":"2021-03-15T00:00:00+00:00","open":102.0,"high":103.0,"low":101.5,"close":102.5,\
            "volume":12.0,"volumeNotional":1230.0,"tradesDone":20.0}]},
            {"ticker":"otherusd","baseCurrency":"other","quoteCurrency":"usd","priceData":[
            {"date":"2021-03-13T00:00:00+00:00","open":1.0,"high":1.0,"low":1.0,"close":1.0,\
            "volume":1.0,"volumeNotional":1.0,"tradesDone":1.0}]}]
            """;

    @BeforeEach
    void setUp() {
        http = mock(ResearchHttpClient.class);
        clock = new TestClock("2020-09-02T15:00:00Z");                    // 11 h a New York le 2 septembre
        retryWaits = new ArrayList<>();
        provider = newProvider(KEY, new RequestQuota(TiingoProvider.FREE_PLAN, clock, clock::advance));
    }

    private TiingoProvider newProvider(String key, RequestQuota quota) {
        return new TiingoProvider(http, JSON, key, BASE + "/", clock, quota, d -> {
            retryWaits.add(d);
            clock.advance(d);
        });
    }

    private static ResearchPeriod period(ProviderRoute route, String from, String to, Instant now) {
        return ResearchPeriod.resolve(route, from == null ? null : LocalDate.parse(from),
                to == null ? null : LocalDate.parse(to), now);
    }

    private ResearchPeriod stockPeriod() {
        return period(ProviderRoute.EQUITY, "2020-08-26", null, clock.instant());
    }

    private static Response ok(String body) {
        return new Response(200, body, null);
    }

    private static Response error(int status, String detail) {
        return new Response(status, "{\"detail\":\"" + detail + "\"}", null);
    }

    @SuppressWarnings("unchecked")
    private List<URI> requestedUris(int count) throws Exception {
        ArgumentCaptor<URI> uris = ArgumentCaptor.forClass(URI.class);
        verify(http, times(count)).get(uris.capture(), anyMap());
        return uris.getAllValues();
    }

    // ----- action : division, dividende, dates -----

    @Test
    void stockBarsAreReadWithSplitAndDividend() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(ok(STOCK_JSON));

        Download download = provider.dailyBars(STOCK, stockPeriod());

        assertEquals(1, download.requests());
        List<ResearchBar> bars = download.bars();
        assertEquals(List.of(LocalDate.parse("2020-08-26"), LocalDate.parse("2020-08-27"),
                LocalDate.parse("2020-08-28"), LocalDate.parse("2020-08-31"), LocalDate.parse("2020-09-01")),
                bars.stream().map(ResearchBar::getDate).toList());

        ResearchBar dividendDay = bars.get(1);
        assertEquals(0.82, dividendDay.getDividendCash());
        assertEquals(1.0, dividendDay.getSplitFactor());

        ResearchBar before = bars.get(2);                                // 28/08, avant la division
        ResearchBar splitDay = bars.get(3);                              // 31/08, jour de la division
        assertEquals(4.0, splitDay.getSplitFactor());
        assertEquals(404.0, before.getClose());
        assertEquals(103.0, splitDay.getClose());
        assertEquals(101.0, before.getAdjClose());
        assertEquals(103.0, splitDay.getAdjClose());
        // toutes les valeurs du format commun, en pleine precision
        assertEquals(401.0, before.getOpen());
        assertEquals(408.0, before.getHigh());
        assertEquals(399.0, before.getLow());
        assertEquals(1200000.0, before.getVolume());
        assertEquals(100.25, before.getAdjOpen());
        assertEquals(102.0, before.getAdjHigh());
        assertEquals(99.75, before.getAdjLow());
        assertEquals(4800000.0, before.getAdjVolume());
        assertEquals(ResearchProvider.TIINGO, before.getSource());
        assertEquals(STOCK, before.getInstrument());
        assertNotNull(before.getImportedAt());
        assertNull(before.getId(), "rien n'est enregistre");
        // les barres inventees sont valides
        bars.forEach(b -> assertEquals(List.of(), ResearchBarRules.problems(b), b.getDate().toString()));
    }

    @Test
    void stockRequestUsesTheDailyRouteWithoutTheKeyInTheAddress() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(ok(STOCK_JSON));
        provider.dailyBars(STOCK, stockPeriod());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> headers = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<URI> uri = ArgumentCaptor.forClass(URI.class);
        verify(http).get(uri.capture(), headers.capture());
        assertEquals(URI.create(BASE + "/tiingo/daily/TEST/prices?startDate=2020-08-26&endDate=2020-09-01"),
                uri.getValue());
        assertFalse(uri.getValue().toString().contains(KEY));
        assertEquals("Token " + KEY, headers.getValue().get("Authorization"));
    }

    @Test
    void theCurrentSessionIsNeverReturnedEvenIfTiingoSendsIt() throws Exception {
        // a 11 h a New York le 2 septembre, la seance du 2 est en cours : Tiingo l'envoie, elle est ecartee
        when(http.get(any(), anyMap())).thenReturn(ok(STOCK_JSON));
        List<ResearchBar> bars = provider.dailyBars(STOCK, stockPeriod()).bars();
        assertEquals(LocalDate.parse("2020-09-01"), bars.get(bars.size() - 1).getDate());
    }

    @Test
    void startIsNeverBefore2000_01_03() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(ok("[]"));
        provider.dailyBars(STOCK, period(ProviderRoute.EQUITY, "1990-01-01", "2000-01-31", clock.instant()));
        assertEquals(URI.create(BASE + "/tiingo/daily/TEST/prices?startDate=2000-01-03&endDate=2000-01-31"),
                requestedUris(1).get(0));
    }

    @Test
    void anEmptyListGivesNoBarAndNoError() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(ok("[]"));
        Download download = provider.dailyBars(STOCK, stockPeriod());
        assertEquals(List.of(), download.bars());
        assertEquals(1, download.requests());
    }

    @Test
    void aMissingValueStaysAbsentAndIsReportedByTheRules() throws Exception {
        String json = """
                [{"date":"2020-08-26T00:00:00.000Z","close":405.0,"high":410.0,"low":398.0,"open":null,"volume":null,\
                "adjClose":101.25,"adjHigh":102.5,"adjLow":99.5,"adjOpen":100.0,"divCash":0.0,"splitFactor":1.0}]
                """;
        when(http.get(any(), anyMap())).thenReturn(ok(json));
        ResearchBar bar = provider.dailyBars(STOCK, stockPeriod()).bars().get(0);
        assertNull(bar.getOpen());
        assertNull(bar.getVolume());
        assertNull(bar.getAdjVolume(), "champ absent");
        assertEquals(List.of(BarProblemCode.MISSING_VALUE),
                ResearchBarRules.problems(bar).stream().map(BarProblem::code).toList());
    }

    @Test
    void aRowWithoutDateRejectsTheWholeAnswer() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(ok("[{\"close\":1.0},{\"date\":\"pas une date\"}]"));
        ResearchSourceException e = assertThrows(ResearchSourceException.class,
                () -> provider.dailyBars(STOCK, stockPeriod()));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.status());
        assertTrue(e.getMessage().contains("date absente ou invalide à la ligne 1"), e.getMessage());
    }

    @Test
    void anAnswerThatIsNotJsonOrNotAListIsRejected() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(ok("<html>maintenance</html>"))
                .thenReturn(ok("{\"detail\":\"Message de Tiingo\"}"));
        ResearchSourceException notJson = assertThrows(ResearchSourceException.class,
                () -> provider.dailyBars(STOCK, stockPeriod()));
        assertTrue(notJson.getMessage().contains("pas du JSON valide"), notJson.getMessage());
        ResearchSourceException object = assertThrows(ResearchSourceException.class,
                () -> provider.dailyBars(STOCK, stockPeriod()));
        assertTrue(object.getMessage().contains("Message de Tiingo"), object.getMessage());
    }

    @ParameterizedTest
    @CsvSource({
            "2020-08-31T00:00:00.000Z,  2020-08-31",
            "2019-01-02T00:00:00+00:00, 2019-01-02",
            "2021-03-14T22:00:00-05:00, 2021-03-15",                     // 3 h UTC le lendemain
            "2021-03-14T01:00:00+02:00, 2021-03-13",                     // 23 h UTC la veille
            "2020-08-31T00:00:00,       2020-08-31",
            "2020-08-31,                2020-08-31"
    })
    void tiingoDatesAreConvertedToTheUtcDay(String text, String expected) {
        assertEquals(LocalDate.parse(expected), TiingoProvider.parseDate(text));
    }

    @Test
    void anUnreadableDateGivesNull() {
        assertNull(TiingoProvider.parseDate("31/08/2020"));
        assertNull(TiingoProvider.parseDate(""));
    }

    // ----- crypto -----

    @Test
    void cryptoBarsHaveAdjustedPricesEqualToRawPrices() throws Exception {
        clock.now = Instant.parse("2021-03-15T10:00:00Z");
        when(http.get(any(), anyMap())).thenReturn(ok(COIN_JSON));

        Download download = provider.dailyBars(COIN,
                period(ProviderRoute.CRYPTO, "2021-03-12", null, clock.instant()));

        List<ResearchBar> bars = download.bars();
        // le 15/03 (jour UTC en cours) est ecarte ; l'objet « otherusd » n'est pas lu
        assertEquals(List.of(LocalDate.parse("2021-03-12"), LocalDate.parse("2021-03-13"),
                LocalDate.parse("2021-03-14")), bars.stream().map(ResearchBar::getDate).toList());
        ResearchBar first = bars.get(0);
        assertEquals(100.5, first.getOpen());
        assertEquals(110.25, first.getHigh());
        assertEquals(95.0, first.getLow());
        assertEquals(105.75, first.getClose());
        assertEquals(1234.5678, first.getVolume());
        assertEquals(first.getOpen(), first.getAdjOpen());
        assertEquals(first.getHigh(), first.getAdjHigh());
        assertEquals(first.getLow(), first.getAdjLow());
        assertEquals(first.getClose(), first.getAdjClose());
        assertEquals(first.getVolume(), first.getAdjVolume());
        assertEquals(0.0, first.getDividendCash());
        assertEquals(1.0, first.getSplitFactor());
        bars.forEach(b -> assertEquals(List.of(), ResearchBarRules.problems(b), b.getDate().toString()));

        assertEquals(URI.create(BASE + "/tiingo/crypto/prices?tickers=testusd&startDate=2021-03-12"
                + "&endDate=2021-03-14&resampleFreq=1day"), requestedUris(1).get(0));
    }

    @Test
    void theCurrentUtcDayIsExcludedForCryptoEvenWhenItIsStillYesterdayInNewYork() throws Exception {
        clock.now = Instant.parse("2021-03-15T02:00:00Z");               // 14/03 a 22 h a New York
        when(http.get(any(), anyMap())).thenReturn(ok(COIN_JSON));
        List<ResearchBar> bars = provider.dailyBars(COIN,
                period(ProviderRoute.CRYPTO, "2021-03-12", null, clock.instant())).bars();
        assertEquals(LocalDate.parse("2021-03-14"), bars.get(bars.size() - 1).getDate());
    }

    /** Reponse crypto avec une barre valide par jour, du premier au dernier jour inclus. */
    private static String coinDays(String first, String last) {
        StringBuilder rows = new StringBuilder();
        for (LocalDate d = LocalDate.parse(first); !d.isAfter(LocalDate.parse(last)); d = d.plusDays(1)) {
            if (!rows.isEmpty()) {
                rows.append(',');
            }
            rows.append("{\"date\":\"").append(d).append("T00:00:00+00:00\",\"open\":10.0,\"high\":12.0,")
                    .append("\"low\":9.0,\"close\":11.0,\"volume\":5.0,\"volumeNotional\":55.0,\"tradesDone\":3.0}");
        }
        return "[{\"ticker\":\"testusd\",\"baseCurrency\":\"test\",\"quoteCurrency\":\"usd\",\"priceData\":["
                + rows + "]}]";
    }

    private static URI coinUri(String from, String to) {
        return URI.create(BASE + "/tiingo/crypto/prices?tickers=testusd&startDate=" + from + "&endDate=" + to
                + "&resampleFreq=1day");
    }

    @Test
    void aCryptoAnswerCutBeforeTheEndIsResumedFromTheNextDay() throws Exception {
        clock.now = Instant.parse("2021-03-15T10:00:00Z");
        when(http.get(eq(coinUri("2021-03-01", "2021-03-14")), anyMap()))
                .thenReturn(ok(coinDays("2021-03-01", "2021-03-05")));
        when(http.get(eq(coinUri("2021-03-06", "2021-03-14")), anyMap()))
                .thenReturn(ok(coinDays("2021-03-06", "2021-03-14")));

        Download download = provider.dailyBars(COIN,
                period(ProviderRoute.CRYPTO, "2021-03-01", null, clock.instant()));

        assertEquals(14, download.bars().size());
        assertEquals(2, download.requests());
        assertEquals(LocalDate.parse("2021-03-01"), download.bars().get(0).getDate());
        assertEquals(LocalDate.parse("2021-03-14"), download.bars().get(13).getDate());
    }

    @Test
    void aResumeWithoutNewBarStopsTheDownload() throws Exception {
        clock.now = Instant.parse("2021-03-15T10:00:00Z");
        // Tiingo n'a pas encore la barre du 14 : une reprise, vide, puis arret
        when(http.get(eq(coinUri("2021-03-01", "2021-03-14")), anyMap()))
                .thenReturn(ok(coinDays("2021-03-01", "2021-03-13")));
        when(http.get(eq(coinUri("2021-03-14", "2021-03-14")), anyMap())).thenReturn(ok("[]"));

        Download download = provider.dailyBars(COIN,
                period(ProviderRoute.CRYPTO, "2021-03-01", null, clock.instant()));

        assertEquals(13, download.bars().size());
        assertEquals(2, download.requests());
    }

    @Test
    void aCompleteCryptoAnswerNeedsNoResume() throws Exception {
        clock.now = Instant.parse("2021-03-15T10:00:00Z");
        when(http.get(any(), anyMap())).thenReturn(ok(coinDays("2021-03-01", "2021-03-15")));
        Download download = provider.dailyBars(COIN,
                period(ProviderRoute.CRYPTO, "2021-03-01", null, clock.instant()));
        assertEquals(14, download.bars().size());
        assertEquals(1, download.requests());
    }

    // ----- cle -----

    @Test
    void withoutKeyNothingIsCalledAndTheMessageExplainsWhatToDo() throws Exception {
        TiingoProvider noKey = newProvider("  ", new RequestQuota(TiingoProvider.FREE_PLAN, clock, clock::advance));
        assertEquals(TiingoProvider.MISSING_KEY, noKey.configurationProblem());
        ResearchSourceException e = assertThrows(ResearchSourceException.class,
                () -> noKey.dailyBars(STOCK, stockPeriod()));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.status());
        assertTrue(e.getMessage().contains("TIINGO_API_KEY"), e.getMessage());
        verify(http, never()).get(any(), anyMap());
        assertNull(provider.configurationProblem());
    }

    @Test
    void theKeyNeverAppearsInAnAddressNorInAMessage() throws Exception {
        clock.now = Instant.parse("2021-03-15T10:00:00Z");
        when(http.get(any(), anyMap()))
                .thenReturn(ok(STOCK_JSON))
                .thenReturn(ok(coinDays("2021-03-01", "2021-03-05")))   // crypto coupee : une reprise
                .thenReturn(ok("[]"))
                .thenReturn(new Response(401, "{\"detail\":\"Invalid token " + KEY + "\"}", null))
                .thenReturn(new Response(500, "Erreur interne, cle " + KEY, null));

        provider.dailyBars(STOCK, period(ProviderRoute.EQUITY, "2020-08-26", "2020-09-01", clock.instant()));
        provider.dailyBars(COIN, period(ProviderRoute.CRYPTO, "2021-03-01", null, clock.instant()));
        ResearchSourceException refused = assertThrows(ResearchSourceException.class,
                () -> provider.dailyBars(STOCK, stockPeriod()));
        ResearchSourceException failed = assertThrows(ResearchSourceException.class,
                () -> provider.dailyBars(STOCK, stockPeriod()));

        for (URI uri : requestedUris(7)) {
            assertFalse(uri.toString().contains(KEY), uri.toString());
        }
        assertFalse(refused.getMessage().contains(KEY), refused.getMessage());
        assertTrue(refused.getMessage().contains("Invalid token ***"), refused.getMessage());
        assertFalse(failed.getMessage().contains(KEY), failed.getMessage());
    }

    // ----- erreurs sans nouvelle tentative -----

    @Test
    void error401IsNotRetriedAndPointsToTheKey() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(error(401, "Invalid token."));
        ResearchSourceException e = assertThrows(ResearchSourceException.class,
                () -> provider.dailyBars(STOCK, stockPeriod()));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.status());
        assertEquals("Tiingo a refusé la clé d'accès (HTTP 401) : Invalid token.. Vérifiez la variable "
                + "d'environnement TIINGO_API_KEY.", e.getMessage());
        verify(http, times(1)).get(any(), anyMap());
        assertEquals(List.of(), retryWaits);
    }

    @Test
    void error404IsNotRetriedAndNamesTheTicker() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(error(404, "Error: Ticker 'TEST' not found"));
        ResearchSourceException e = assertThrows(ResearchSourceException.class,
                () -> provider.dailyBars(STOCK, stockPeriod()));
        assertEquals(HttpStatus.NOT_FOUND, e.status());
        assertEquals("Tiingo ne connaît pas le ticker « TEST » (HTTP 404) : Error: Ticker 'TEST' not found",
                e.getMessage());
        verify(http, times(1)).get(any(), anyMap());
    }

    @Test
    void error400IsNotRetriedAndKeepsTiingoText() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(error(400, "End date must be >= 2020-01-01"));
        ResearchSourceException e = assertThrows(ResearchSourceException.class,
                () -> provider.dailyBars(STOCK, stockPeriod()));
        assertEquals(HttpStatus.BAD_REQUEST, e.status());
        assertEquals("Tiingo a refusé la demande (HTTP 400) : End date must be >= 2020-01-01", e.getMessage());
        verify(http, times(1)).get(any(), anyMap());
        assertEquals(List.of(), retryWaits);
    }

    @Test
    void errorDetailFallsBackToTheRawTextShortened() {
        assertEquals("aucun détail", provider.detail(""));
        assertEquals("Service Unavailable", provider.detail("  Service\n Unavailable "));
        assertEquals("message seul", provider.detail("{\"message\":\"message seul\"}"));
        String longText = "x".repeat(500);
        assertEquals(TiingoProvider.MAX_DETAIL_LENGTH + 1, provider.detail(longText).length());
    }

    // ----- nouvelles tentatives -----

    @Test
    void error429IsRetriedAfterAWait() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(error(429, "Too many requests"))
                .thenReturn(ok(STOCK_JSON));
        Download download = provider.dailyBars(STOCK, stockPeriod());
        assertEquals(5, download.bars().size());
        assertEquals(2, download.requests());
        assertEquals(List.of(Duration.ofSeconds(5)), retryWaits);
    }

    @Test
    void threeTimes429GiveUpWithAClearMessage() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(error(429, "Too many requests"));
        ResearchSourceException e = assertThrows(ResearchSourceException.class,
                () -> provider.dailyBars(STOCK, stockPeriod()));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.status());
        assertEquals("Tiingo n'a pas répondu correctement après 3 essais (dernier problème : HTTP 429 "
                + "(trop de requêtes) : Too many requests). Réessayez plus tard.", e.getMessage());
        verify(http, times(3)).get(any(), anyMap());
        assertEquals(List.of(Duration.ofSeconds(5), Duration.ofSeconds(15)), retryWaits);
        // trois 429 : limite atteinte cote Tiingo, reprise conseillee dans une heure
        QuotaExceededException quota = (QuotaExceededException) e;
        assertEquals(clock.instant().plus(Duration.ofHours(1)), quota.retryAt());
        assertEquals(3, e.requests());
    }

    @Test
    void anErrorCarriesTheNumberOfRequestsAlreadyMade() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(error(503, "busy")).thenReturn(error(404, "Not found."));
        ResearchSourceException e = assertThrows(ResearchSourceException.class,
                () -> provider.dailyBars(STOCK, stockPeriod()));
        assertEquals(HttpStatus.NOT_FOUND, e.status());
        assertEquals(2, e.requests());
        assertFalse(e instanceof QuotaExceededException);
    }

    @Test
    void retryAfterIsFollowedUpToOneMinute() throws Exception {
        when(http.get(any(), anyMap())).thenReturn(new Response(429, "", "2"))
                .thenReturn(new Response(503, "", "600"))
                .thenReturn(ok(STOCK_JSON));
        provider.dailyBars(STOCK, stockPeriod());
        assertEquals(List.of(Duration.ofSeconds(2), Duration.ofSeconds(60)), retryWaits);
        assertEquals(Duration.ofSeconds(5), TiingoProvider.retryAfter("Wed, 21 Oct 2026 07:28:00 GMT",
                Duration.ofSeconds(5)));
    }

    @ParameterizedTest
    @CsvSource({ "500", "502", "503", "504" })
    void temporaryServerErrorsAreRetried(int status) throws Exception {
        when(http.get(any(), anyMap())).thenReturn(new Response(status, "Bad gateway", null))
                .thenReturn(ok(STOCK_JSON));
        assertEquals(2, provider.dailyBars(STOCK, stockPeriod()).requests());
    }

    @Test
    void networkErrorsAreRetried() throws Exception {
        when(http.get(any(), anyMap())).thenThrow(new HttpTimeoutException("request timed out"))
                .thenThrow(new IOException("Connection reset"))
                .thenReturn(ok(STOCK_JSON));
        Download download = provider.dailyBars(STOCK, stockPeriod());
        assertEquals(3, download.requests());
        assertEquals(5, download.bars().size());
    }

    @Test
    void networkErrorsGiveUpAfterThreeAttempts() throws Exception {
        when(http.get(any(), anyMap())).thenThrow(new HttpTimeoutException("request timed out"));
        ResearchSourceException e = assertThrows(ResearchSourceException.class,
                () -> provider.dailyBars(STOCK, stockPeriod()));
        assertTrue(e.getMessage().contains("délai d'attente dépassé"), e.getMessage());
        verify(http, times(3)).get(any(), anyMap());
    }

    // ----- limiteur -----

    @Test
    void whenTheQuotaIsReachedTiingoIsNotCalled() throws Exception {
        RequestQuota.Limits onePerHour = new RequestQuota.Limits("Tiingo (compte gratuit)", Duration.ofSeconds(1),
                1, 1000, 500, ResearchPeriod.EQUITY_ZONE);
        TiingoProvider limited = newProvider(KEY, new RequestQuota(onePerHour, clock, clock::advance));
        when(http.get(any(), anyMap())).thenReturn(ok(STOCK_JSON));

        limited.dailyBars(STOCK, stockPeriod());
        ResearchSourceException e = assertThrows(ResearchSourceException.class,
                () -> limited.dailyBars(STOCK, stockPeriod()));
        assertTrue(e.getMessage().contains("1 requêtes par heure"), e.getMessage());
        verify(http, times(1)).get(any(), anyMap());
    }

    @Test
    void retriesCountInTheQuota() throws Exception {
        RequestQuota quota = new RequestQuota(TiingoProvider.FREE_PLAN, clock, clock::advance);
        TiingoProvider counted = newProvider(KEY, quota);
        when(http.get(any(), anyMap())).thenReturn(error(503, "busy")).thenReturn(ok(STOCK_JSON));
        counted.dailyBars(STOCK, stockPeriod());
        assertEquals(2, quota.usedLastHour());
    }

    // ----- catalogue -----

    @Test
    void anInvalidTickerInTheCatalogIsRefusedWithoutCall() throws Exception {
        ResearchInstrument bad = ResearchInstrument.of("BAD", "Mauvais", ResearchCategory.STOCK,
                ResearchProvider.TIINGO, "a b?x=1", ProviderRoute.EQUITY, TradingCalendar.TRADING_DAYS, true,
                "Test", null);
        assertThrows(ResearchSourceException.class, () -> provider.dailyBars(bad, stockPeriod()));
        verify(http, never()).get(any(), anyMap());
    }
}
