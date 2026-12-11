package tn.esprit.marketsim.analysis.research.ai;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import tn.esprit.marketsim.analysis.StrategyParams;
import tn.esprit.marketsim.analysis.StrategyRules;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.AiFilterReport;
import tn.esprit.marketsim.analysis.backtest.AiFilterReport.Decision;
import tn.esprit.marketsim.analysis.backtest.AiFilterReport.ExaminedSignal;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestResult;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;
import tn.esprit.marketsim.analysis.backtest.BacktestService;
import tn.esprit.marketsim.analysis.backtest.BacktestSettings;
import tn.esprit.marketsim.analysis.research.ProviderRoute;
import tn.esprit.marketsim.analysis.research.ResearchBacktestService;
import tn.esprit.marketsim.analysis.research.ResearchCategory;
import tn.esprit.marketsim.analysis.research.SnapshotSeries;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestFilterService.FilterData;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestFilterService.ModelContext;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestFilterService.Outcome;
import tn.esprit.marketsim.analysis.research.ai.AiBacktestFilterService.Verdict;

/**
 * Filtre IA du backtest (phase 7), sans base ni service Python : faux client ({@link FakeIaClient}) et, pour les
 * pannes, un vrai client vers un port ferme ou vers un serveur HTTP trop lent.
 */
class AiBacktestFilterServiceTest {

    private static final BacktestSettings TRAINING = ResearchBacktestService.RESEARCH_SETTINGS;
    private static final List<StrategyType> FILTERABLE = List.of(StrategyType.SMA_CROSS, StrategyType.EMA_CROSS,
            StrategyType.RSI, StrategyType.MACD, StrategyType.BOLLINGER);

    private static final SnapshotSeries BARS = FakeIaClient.bars("XTST", 700);
    private static final FilterData DATA = FakeIaClient.data(BARS, ResearchCategory.ETF);

    private static ModelContext model(FakeIaClient client) {
        return AiBacktestFilterService.context(client.model(), null);
    }

    private static Outcome run(FakeIaClient client, FilterData data, StrategyType type, BacktestSettings settings,
                               boolean oneAtATime) {
        return AiBacktestFilterService.simulate(data, model(client), type, StrategyRules.normalize(type, null),
                settings, null, null, null, client, oneAtATime);
    }

    private static BacktestResult unfiltered(FilterData data, StrategyType type, BacktestSettings settings) {
        return BacktestService.simulate(data.series(), type, StrategyRules.normalize(type, null), settings, null, null,
                null);
    }

    /** Probabilite inventee, fonction des seules variables (pseudo-aleatoire) : accepte environ la moitie des signaux. */
    private static double half(Map<String, Double> f) {
        return (f.get("rsi_14") * 7.3) % 1.0;
    }

    // ===================== Accepter, ignorer =====================

    @Test
    void whenTheServiceAcceptsEverythingTheResultIsTheUnfilteredBacktest() {
        for (StrategyType type : FILTERABLE) {
            FakeIaClient client = new FakeIaClient(f -> 0.9);
            Outcome o = run(client, DATA, type, TRAINING, false);
            BacktestResult expected = unfiltered(DATA, type, TRAINING);
            assertEquals(expected.trades(), o.result().trades(), type.name());
            assertEquals(expected.metrics(), o.result().metrics(), type.name());
            AiFilterReport r = o.result().aiFilter();
            assertEquals(expected.metrics(), r.unfiltered(), "bloc sans filtre = backtest habituel sur ces barres");
            assertEquals(expected.trades().size(), r.counts().examined(), type.name());
            assertEquals(r.counts().examined(), r.counts().accepted());
            assertTrue(r.counts().examined() > 0);
            assertEquals(AiFilterReport.EXPLORATORY_WARNING, r.warning());
            assertEquals(FakeIaClient.CARD, r.model().modelCardSha256());
            assertEquals(FakeIaClient.THRESHOLD, r.model().threshold());
            assertEquals("EXPLORATORY", r.model().status());
            assertEquals(AiFilterReport.DataKind.RESEARCH_LIVE, r.data().kind());
            assertTrue(r.data().label().startsWith("barres de recherche Tiingo"), r.data().label());
            assertTrue(r.data().note().contains("Yahoo"), r.data().note());
        }
    }

    @Test
    void theUnfilteredCurveIsTheCurveOfTheUnfilteredBacktestAtTheSameDates() {
        for (double probability : new double[] {0.9, 0.1}) {
            for (StrategyType type : FILTERABLE) {
                Outcome o = run(new FakeIaClient(f -> probability), DATA, type, TRAINING, false);
                BacktestResult expected = unfiltered(DATA, type, TRAINING);
                AiFilterReport r = o.result().aiFilter();
                assertNotNull(r.unfilteredCurve(), type.name());
                assertArrayEquals(expected.curves().equity(), r.unfilteredCurve().equity(), type.name());
                assertArrayEquals(expected.curves().drawdown(), r.unfilteredCurve().drawdown(), type.name());
                // memes dates que les courbes du resultat filtre : un point par seance des deux cotes
                assertArrayEquals(expected.curves().dates(), o.result().curves().dates(), type.name());
                assertEquals(o.result().curves().equity().length, r.unfilteredCurve().equity().length);
            }
        }
    }

    @Test
    void whenTheServiceIgnoresEverythingNoTradeIsOpenedAndEachIgnoredSignalKeepsItsResult() {
        for (StrategyType type : FILTERABLE) {
            FakeIaClient client = new FakeIaClient(f -> 0.1);
            Outcome o = run(client, DATA, type, TRAINING, false);
            BacktestResult expected = unfiltered(DATA, type, TRAINING);
            assertEquals(List.of(), o.result().trades(), type.name());
            assertEquals(TRAINING.initialCapital(), o.result().metrics().finalCapital());
            AiFilterReport r = o.result().aiFilter();
            assertEquals(expected.trades().size(), r.counts().ignored());
            for (int i = 0; i < r.signals().size(); i++) {
                ExaminedSignal s = r.signals().get(i);
                Trade t = expected.trades().get(i);
                assertEquals(Decision.IGNORER, s.decision());
                assertEquals(t.entryDate(), s.entryDate());
                assertEquals(t.exitDate(), s.exitDate(), "le resultat d'un signal ignore est le vrai trade sans filtre");
                assertEquals(t.reason(), s.exitReason());
                assertEquals(t.returnRate(), s.returnRate(), 1e-12);
                assertNotNull(s.outcome());
                assertEquals(t.returnRate() > 0 ? AiFilterReport.Outcome.GAIN_MANQUE
                        : t.returnRate() < 0 ? AiFilterReport.Outcome.PERTE_EVITEE
                        : AiFilterReport.Outcome.RESULTAT_NUL, s.outcome());
                assertEquals(0.1, s.probability());
            }
        }
    }

    @Test
    void mixedDecisionsKeepExactlyTheAcceptedTradesWithTheirTopThreeVariables() {
        FakeIaClient client = new FakeIaClient(AiBacktestFilterServiceTest::half);
        Outcome o = run(client, DATA, StrategyType.MACD, TRAINING, false);
        List<Trade> all = unfiltered(DATA, StrategyType.MACD, TRAINING).trades();
        AiFilterReport r = o.result().aiFilter();
        assertTrue(r.counts().accepted() > 0 && r.counts().ignored() > 0, "les deux decisions sont presentes");
        List<Trade> kept = o.result().trades();
        int k = 0;
        for (int i = 0; i < all.size(); i++) {
            ExaminedSignal s = r.signals().get(i);
            assertEquals(all.get(i).entryDate(), s.entryDate());
            assertEquals(s.probability() >= FakeIaClient.THRESHOLD ? Decision.ACCEPTER : Decision.IGNORER,
                    s.decision());
            if (s.decision() == Decision.ACCEPTER) {
                assertNull(s.outcome());
                assertEquals(all.get(i).entryDate(), kept.get(k).entryDate());
                assertEquals(all.get(i).exitDate(), kept.get(k).exitDate());
                assertEquals(all.get(i).returnRate(), kept.get(k).returnRate(), 1e-6);
                k++;
            }
            // 3 plus fortes contributions en valeur absolue, dans l'ordre
            assertEquals(3, s.contributions().size());
            double previous = Double.POSITIVE_INFINITY;
            for (AiFilterReport.Contribution c : s.contributions()) {
                assertTrue(Math.abs(c.contribution()) <= previous);
                previous = Math.abs(c.contribution());
            }
        }
        assertEquals(kept.size(), k);
        assertEquals(1, client.predictCalls, "un seul lot");
        assertEquals(1, client.explainCalls, "/explain systematique, groupe lui aussi");
    }

    @Test
    void batchedCallsGiveTheSameResultAsOneCallPerSignal() {
        for (StrategyType type : FILTERABLE) {
            FakeIaClient batched = new FakeIaClient(AiBacktestFilterServiceTest::half);
            FakeIaClient small = new FakeIaClient(FakeIaClient.modelInfo(3, List.of(), "2021-01-01"),
                    AiBacktestFilterServiceTest::half);                     // lots de 3 signaux au plus
            FakeIaClient single = new FakeIaClient(AiBacktestFilterServiceTest::half);
            Outcome a = run(batched, DATA, type, TRAINING, false);
            Outcome b = run(small, DATA, type, TRAINING, false);
            Outcome c = run(single, DATA, type, TRAINING, true);
            int examined = a.result().aiFilter().counts().examined();
            assertEquals(a.result().trades(), b.result().trades(), type.name());
            assertEquals(a.result().trades(), c.result().trades(), type.name());
            assertEquals(a.result().metrics(), c.result().metrics(), type.name());
            assertEquals(a.result().aiFilter().signals(), b.result().aiFilter().signals(), type.name());
            assertEquals(a.result().aiFilter().signals(), c.result().aiFilter().signals(), type.name());
            assertEquals(1, a.serviceCalls() / 2, "un lot /predict + un lot /explain");
            assertEquals((examined + 2) / 3, small.predictCalls, "lots de 3");
            assertEquals(examined, single.predictCalls, "un appel par entree examinee");
        }
    }

    // ===================== Hors du domaine =====================

    @Test
    void buyAndHoldIsOutOfDomainAndPassesWithAWarning() {
        FakeIaClient client = new FakeIaClient(f -> 0.0);
        Outcome o = run(client, DATA, StrategyType.BUY_AND_HOLD, TRAINING, false);
        assertEquals(0, client.predictCalls, "aucun appel pour un signal hors du domaine");
        AiFilterReport r = o.result().aiFilter();
        assertEquals(1, r.counts().outOfDomain());
        assertEquals(Decision.HORS_DOMAINE, r.signals().get(0).decision());
        assertTrue(r.signals().get(0).reason().contains("BUY_AND_HOLD"), r.signals().get(0).reason());
        assertEquals(unfiltered(DATA, StrategyType.BUY_AND_HOLD, TRAINING).trades(), o.result().trades(),
                "le trade passe sans filtre");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("hors du domaine")), r.warnings().toString());
    }

    @Test
    void aCryptoIsOutOfDomainAndPassesWithAWarning() {
        FilterData crypto = FakeIaClient.data(BARS, ResearchCategory.CRYPTO);
        FakeIaClient client = new FakeIaClient(f -> 0.0);
        Outcome o = run(client, crypto, StrategyType.SMA_CROSS, TRAINING, false);
        assertEquals(0, client.predictCalls);
        AiFilterReport r = o.result().aiFilter();
        assertEquals(r.counts().examined(), r.counts().outOfDomain());
        assertTrue(r.signals().get(0).reason().contains("CRYPTO"), r.signals().get(0).reason());
        assertEquals(unfiltered(crypto, StrategyType.SMA_CROSS, TRAINING).trades(), o.result().trades());
    }

    @Test
    void aVariableThatCannotBeComputedAndCannotBeEmptyPutsTheSignalOutOfDomain() {
        // plus haut = plus bas : close_location n'est pas calculable (ni remplacable par le modele)
        SnapshotSeries flat = new SnapshotSeries(null, null, null, "FLAT", ProviderRoute.EQUITY, BARS.dates(),
                BARS.adjClose(), BARS.adjClose(), BARS.adjClose(), BARS.adjClose(), BARS.adjVolume());
        FakeIaClient client = new FakeIaClient(f -> 0.0);
        Outcome o = run(client, FakeIaClient.data(flat, ResearchCategory.ETF), StrategyType.MACD, TRAINING, false);
        assertEquals(0, client.predictCalls);
        AiFilterReport r = o.result().aiFilter();
        assertEquals(r.counts().examined(), r.counts().outOfDomain());
        assertTrue(r.signals().get(0).reason().contains("close_location"), r.signals().get(0).reason());

        // une variable que le modele remplace (dist_sma_200, historique court) ne met pas hors du domaine
        ModelContext m = model(client);
        Map<String, Double> f = new HashMap<>();
        AiBacktestFilterService.Prepared p = AiBacktestFilterService.prepare(DATA, m, StrategyType.RSI,
                DATA.featureDates()[120]);
        f.putAll(p.features());
        assertNull(AiBacktestFilterService.outOfDomainReason(f, m));
        f.put("dist_sma_200", null);
        assertNull(AiBacktestFilterService.outOfDomainReason(f, m), "dist_sma_200 peut etre vide");
        f.put("rsi_14", null);
        assertTrue(AiBacktestFilterService.outOfDomainReason(f, m).contains("rsi_14"));
    }

    @Test
    void withoutResearchBarsEverySignalPassesWithAWarning() {
        FilterData app = AiBacktestFilterService.appData(DATA.series());
        FakeIaClient client = new FakeIaClient(f -> 0.0);
        Outcome o = run(client, app, StrategyType.SMA_CROSS, TRAINING, false);
        assertEquals(0, client.predictCalls);
        AiFilterReport r = o.result().aiFilter();
        assertEquals(AiFilterReport.DataKind.APP_DATA, r.data().kind());
        assertEquals(r.counts().examined(), r.counts().outOfDomain());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("filtre sans effet")), r.warnings().toString());
        assertEquals(unfiltered(app, StrategyType.SMA_CROSS, TRAINING).trades(), o.result().trades());
    }

    // ===================== Pannes : 503, jamais de repli =====================

    @Test
    void aStoppedServiceStopsTheBacktestWithTheClearMessage() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();                     // port libre, ferme a la sortie
        }
        IaServiceClient real = new IaServiceClient(FakeIaClient.JSON, "http://127.0.0.1:" + port, 500, 500);
        ModelContext m = model(new FakeIaClient(f -> 0.5));
        IaServiceUnavailableException e = assertThrows(IaServiceUnavailableException.class,
                () -> AiBacktestFilterService.simulate(DATA, m, StrategyType.MACD,
                        StrategyRules.normalize(StrategyType.MACD, null), TRAINING, null, null, null, real, false));
        assertTrue(e.getMessage().startsWith(IaServiceClient.STOPPED), e.getMessage());

        // backtest() : la fiche du modele est lue avant tout ; aucun repli sur les cours habituels
        FakeIaClient stopped = new FakeIaClient(f -> 0.5);
        stopped.modelFailure = new IaServiceUnavailableException(IaServiceClient.STOPPED);
        AiBacktestFilterService service = new AiBacktestFilterService(stopped, null, null, null, null);
        assertThrows(IaServiceUnavailableException.class, () -> service.backtest("XTST", StrategyType.MACD,
                StrategyRules.normalize(StrategyType.MACD, null), TRAINING, null, null, null, () -> {
                    throw new AssertionError("aucun backtest non filtre");
                }));
    }

    @Test
    void aTooSlowServiceStopsTheBacktestWithTheTimeoutMessage() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                Thread.sleep(1500);
                byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException | IOException ignored) {
                // le client a abandonne
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            IaServiceClient slow = new IaServiceClient(FakeIaClient.JSON,
                    "http://127.0.0.1:" + server.getAddress().getPort(), 1000, 300);
            ModelContext m = model(new FakeIaClient(f -> 0.5));
            IaServiceUnavailableException e = assertThrows(IaServiceUnavailableException.class,
                    () -> AiBacktestFilterService.simulate(DATA, m, StrategyType.MACD,
                            StrategyRules.normalize(StrategyType.MACD, null), TRAINING, null, null, null, slow, false));
            assertTrue(e.getMessage().contains("délai de lecture"), e.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void aSignalRefusedByTheServiceIsAnErrorNotAFallback() {
        FakeIaClient client = new FakeIaClient(f -> 0.5);
        client.failure = new IaServiceRejectedException("Le service IA a refusé les signaux : rsi_14 : valeur absente");
        assertThrows(IaServiceRejectedException.class, () -> run(client, DATA, StrategyType.MACD, TRAINING, false));
    }

    // ===================== Conditions de l'entrainement =====================

    @Test
    void settingsDifferentFromTrainingGiveAWarningButNoBlocking() {
        StrategyParams defaults = StrategyRules.normalize(StrategyType.SMA_CROSS, null);
        AiFilterReport.TrainingConditions same = AiBacktestFilterService.trainingConditions(StrategyType.SMA_CROSS,
                defaults, TRAINING);
        assertTrue(same.sameAsTraining(), same.message());
        assertEquals(List.of(), same.differences());
        assertEquals(TRAINING, same.trainingSettings(), "reglages lus dans le code de l'entrainement");

        // capital, part engagee et taux sans risque ne changent ni les trades ni leur etiquette
        BacktestSettings other = new BacktestSettings(50_000, 0.001, 0, null, null, 0.5, 0.03);
        assertTrue(AiBacktestFilterService.trainingConditions(StrategyType.SMA_CROSS, defaults, other)
                .sameAsTraining());

        BacktestSettings stop = new BacktestSettings(10_000, 0.001, 0, 0.05, 0.2, 1.0, 0.0);
        AiFilterReport.TrainingConditions sl = AiBacktestFilterService.trainingConditions(StrategyType.SMA_CROSS,
                defaults, stop);
        assertFalse(sl.sameAsTraining());
        assertTrue(sl.message().contains("hors de ses conditions d'apprentissage"), sl.message());
        assertTrue(sl.message().contains("stop-loss") && sl.message().contains("take-profit"), sl.message());
        assertEquals(List.of("stop-loss 5,00 % au lieu d'aucun", "take-profit 20,00 % au lieu d'aucun"),
                sl.differences());

        StrategyParams fast = new StrategyParams();
        fast.setFastPeriod(10);
        fast.setSlowPeriod(30);
        AiFilterReport.TrainingConditions p = AiBacktestFilterService.trainingConditions(StrategyType.SMA_CROSS,
                StrategyRules.normalize(StrategyType.SMA_CROSS, fast), TRAINING);
        assertFalse(p.sameAsTraining());
        assertTrue(p.message().contains("fastPeriod 10 au lieu de 20"), p.message());

        // dans le backtest : avertissement, et le filtre est quand meme applique
        FakeIaClient client = new FakeIaClient(AiBacktestFilterServiceTest::half);
        Outcome o = run(client, DATA, StrategyType.SMA_CROSS, stop, false);
        AiFilterReport r = o.result().aiFilter();
        assertFalse(r.training().sameAsTraining());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("hors de ses conditions d'apprentissage")));
        assertTrue(client.predictCalls > 0);
        Outcome usual = run(new FakeIaClient(AiBacktestFilterServiceTest::half), DATA, StrategyType.SMA_CROSS,
                TRAINING, false);
        assertTrue(usual.result().aiFilter().warnings().stream()
                .noneMatch(w -> w.contains("conditions d'apprentissage")));
    }

    // ===================== Pas de regard vers l'avenir =====================

    @Test
    void theVariablesOfASignalDayDoNotDependOnLaterBars() {
        FakeIaClient client = new FakeIaClient(AiBacktestFilterServiceTest::half);
        run(client, DATA, StrategyType.BOLLINGER, TRAINING, false);
        Map<String, Map<String, Double>> sent = client.sentById();
        assertTrue(sent.size() >= 5);
        ModelContext m = model(client);
        for (Map.Entry<String, Map<String, Double>> e : sent.entrySet()) {
            LocalDate signal = LocalDate.parse(e.getKey());
            int j = Arrays.binarySearch(BARS.dates(), signal);
            // serie coupee le jour du signal : seules les seances 0 a J existent
            SnapshotSeries cut = new SnapshotSeries(null, null, null, "XTST", ProviderRoute.EQUITY,
                    Arrays.copyOf(BARS.dates(), j + 1), Arrays.copyOf(BARS.adjOpen(), j + 1),
                    Arrays.copyOf(BARS.adjHigh(), j + 1), Arrays.copyOf(BARS.adjLow(), j + 1),
                    Arrays.copyOf(BARS.adjClose(), j + 1), Arrays.copyOf(BARS.adjVolume(), j + 1));
            Map<String, Double> again = AiBacktestFilterService.prepare(FakeIaClient.data(cut, ResearchCategory.ETF),
                    m, StrategyType.BOLLINGER, signal).features();
            assertEquals(e.getValue(), again, "variables du " + signal);
        }
    }

    // ===================== Entrainement du modele =====================

    @Test
    void signalsOfATrainingInstrumentBeforeTheFrontierAreFlagged() {
        SnapshotSeries spy = FakeIaClient.bars("SPY", 700);           // SPY figure dans la fiche du faux modele
        FakeIaClient client = new FakeIaClient(f -> 0.9);
        Outcome o = run(client, FakeIaClient.data(spy, ResearchCategory.ETF), StrategyType.MACD, TRAINING, false);
        AiFilterReport r = o.result().aiFilter();
        long before = r.signals().stream().filter(s -> s.exitDate().isBefore(LocalDate.of(2021, 1, 1))).count();
        assertTrue(before > 0);
        assertEquals(before, r.counts().inModelTraining());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("période d'apprentissage")), r.warnings().toString());
        assertEquals(0, run(new FakeIaClient(f -> 0.9), DATA, StrategyType.MACD, TRAINING, false).result().aiFilter()
                .counts().inModelTraining(), "XTST n'est pas un instrument d'entrainement");
    }

    @Test
    void indicatorsAreGroupedByFamilyBeforeTheTopThree() {
        List<IaApi.Contribution> c = new java.util.ArrayList<>();
        c.add(contribution("rsi_14", 25.0, 0.10));
        c.add(contribution("atr_14_pct", 0.02, -0.30));
        c.add(contribution("dist_sma_200", null, 0.05));               // absente, remplacee par le modele
        c.add(contribution("cat_etf", 0.0, 0.20));
        c.add(contribution("cat_stock", 1.0, -0.05));
        c.add(contribution("cat_crypto", 0.0, 0.0));
        c.add(contribution("strat_macd", 1.0, -0.26));
        c.add(contribution("strat_bollinger", 0.0, -0.20));
        c.add(contribution("strat_rsi", 0.0, 0.08));
        List<AiFilterReport.Contribution> top = AiBacktestFilterService.top(new IaApi.Explanation("2024-01-02", 0.4,
                0, 0, "IGNORER", false, c));
        assertEquals(3, top.size());
        assertEquals("stratégie MACD", top.get(0).variable());           // -0,26 - 0,20 + 0,08 = -0,38
        assertEquals(-0.38, top.get(0).contribution(), 1e-12);
        assertNull(top.get(0).value());
        assertEquals("atr_14_pct", top.get(1).variable());
        assertEquals("catégorie STOCK", top.get(2).variable());          // 0,20 - 0,05 = 0,15
        assertEquals(0.15, top.get(2).contribution(), 1e-12);
        assertTrue(top.stream().noneMatch(x -> x.variable().startsWith("strat_") || x.variable().startsWith("cat_")));
    }

    private static IaApi.Contribution contribution(String variable, Double value, double total) {
        return new IaApi.Contribution(variable, value, value == null, value == null ? 0 : value, 0, 0, total, null,
                total);
    }

    @Test
    void verdictsOfTheExplanationMustMatchThePrediction() {
        FakeIaClient client = new FakeIaClient(AiBacktestFilterServiceTest::half);
        Outcome o = run(client, DATA, StrategyType.RSI, TRAINING, false);
        assertTrue(o.verdicts().values().stream().allMatch(Verdict::explainMatches));
        assertTrue(o.result().aiFilter().warnings().stream().noneMatch(w -> w.contains("/explain")));
    }
}
