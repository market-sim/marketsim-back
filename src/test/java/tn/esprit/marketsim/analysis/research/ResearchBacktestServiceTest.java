package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.Prices;
import tn.esprit.marketsim.analysis.StrategyRules;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestResult;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.ExitReason;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;
import tn.esprit.marketsim.analysis.backtest.BacktestService;

/**
 * Backtest de recherche : meme resultat que le moteur appele directement, et aucun faux signal du a une division
 * d'actions (le moteur lit les prix ajustes). Series inventees, ni base ni reseau.
 */
class ResearchBacktestServiceTest {

    private static final ResearchInstrument STOCK = ResearchInstrument.of("TEST", "Action de test",
            ResearchCategory.STOCK, ResearchProvider.TIINGO, "TEST", ProviderRoute.EQUITY,
            TradingCalendar.TRADING_DAYS, true, "Test", null);

    /** Jours ouvres a partir du lundi 04/01/2016. */
    private static LocalDate[] weekdays(int n) {
        LocalDate[] dates = new LocalDate[n];
        LocalDate d = LocalDate.of(2016, 1, 4);
        for (int i = 0; i < n; i++) {
            while (d.getDayOfWeek().getValue() > 5) {
                d = d.plusDays(1);
            }
            dates[i] = d;
            d = d.plusDays(1);
        }
        return dates;
    }

    /** Serie d'instantane : seules les clotures ajustees comptent pour le moteur. */
    private static SnapshotSeries series(LocalDate[] dates, double[] adjClose) {
        double[] nan = new double[dates.length];
        Arrays.fill(nan, Double.NaN);
        return new SnapshotSeries(1L, "test", "empreinte", "TEST", ProviderRoute.EQUITY, dates, adjClose, adjClose,
                adjClose, adjClose, nan);
    }

    @Test
    void theResultIsExactlyTheEngineResultOnTheSameAdjustedCloses() {
        int n = 600;
        LocalDate[] dates = weekdays(n);
        double[] closes = new double[n];
        for (int i = 0; i < n; i++) {
            // tendance, deux cycles et un bruit deterministe : de nombreux signaux pour chaque strategie
            closes[i] = 100 + 0.05 * i + 8 * Math.sin(i / 15.0) + 3 * Math.sin(i / 4.0) + ((i * 37) % 11) / 7.0
                    + 1.0 / 3.0;
        }
        SnapshotSeries snapshot = series(dates, closes);
        PriceSeries direct = Prices.normalized(PriceSeries.of("TEST", "direct", Arrays.asList(dates),
                Arrays.stream(closes).boxed().toList()));

        for (StrategyType type : StrategyType.values()) {
            ResearchBacktestService.Result research = ResearchBacktestService.run(snapshot, type, null, null, null);
            BacktestResult engine = BacktestService.simulate(direct, type, StrategyRules.normalize(type, null),
                    ResearchBacktestService.RESEARCH_SETTINGS, null, null, null);
            assertEquals(engine.metrics(), research.metrics(), type.name());
            assertEquals(engine.trades(), research.trades(), type.name());
            assertEquals(engine.periodsPerYear(), research.periodsPerYear(), type.name());
            assertTrue(type == StrategyType.BUY_AND_HOLD || research.trades().size() >= 3, type.name());
        }
        // meme chose sur une sous-periode (la chauffe utilise l'historique anterieur)
        LocalDate from = dates[200];
        LocalDate to = dates[500];
        assertEquals(BacktestService.simulate(direct, StrategyType.RSI, StrategyRules.normalize(StrategyType.RSI, null),
                        ResearchBacktestService.RESEARCH_SETTINGS, from, to, null).trades(),
                ResearchBacktestService.run(snapshot, StrategyType.RSI, null, from, to).trades());
    }

    /** Barre figee construite pour le test (l'entite n'a pas de setter : elle est immuable). */
    private static ResearchSnapshotBar frozen(LocalDate date, double raw, double adjusted, double split) {
        ResearchSnapshotBar b = new ResearchSnapshotBar();
        ReflectionTestUtils.setField(b, "date", date);
        ReflectionTestUtils.setField(b, "open", raw);
        ReflectionTestUtils.setField(b, "high", raw);
        ReflectionTestUtils.setField(b, "low", raw);
        ReflectionTestUtils.setField(b, "close", raw);
        ReflectionTestUtils.setField(b, "volume", 1000.0);
        ReflectionTestUtils.setField(b, "adjOpen", adjusted);
        ReflectionTestUtils.setField(b, "adjHigh", adjusted);
        ReflectionTestUtils.setField(b, "adjLow", adjusted);
        ReflectionTestUtils.setField(b, "adjClose", adjusted);
        ReflectionTestUtils.setField(b, "adjVolume", 1000.0);
        ReflectionTestUtils.setField(b, "dividendCash", 0.0);
        ReflectionTestUtils.setField(b, "splitFactor", split);
        ReflectionTestUtils.setField(b, "source", ResearchProvider.TIINGO);
        ReflectionTestUtils.setField(b, "importedAt", LocalDateTime.of(2026, 12, 3, 10, 0));
        return b;
    }

    @Test
    void aStockSplitInRawPricesCreatesNoFalseSignal() {
        int n = 300;
        int split = 200;                                                 // division par 4 a la 201e seance
        LocalDate[] dates = weekdays(n);
        double[] adjusted = new double[n];
        for (int i = 0; i < n; i++) {
            // baisse puis hausse reguliere : un seul croisement a la hausse, aucun a la baisse
            adjusted[i] = i < 80 ? 100 - 0.2 * i : 84 + 0.3 * (i - 80);
        }
        List<ResearchSnapshotBar> withSplit = new ArrayList<>();
        List<ResearchSnapshotBar> withoutSplit = new ArrayList<>();
        double[] raw = new double[n];
        for (int i = 0; i < n; i++) {
            raw[i] = i < split ? adjusted[i] * 4 : adjusted[i];          // brut divise par 4 le jour de la division
            withSplit.add(frozen(dates[i], raw[i], adjusted[i], i == split ? 4.0 : 1.0));
            withoutSplit.add(frozen(dates[i], adjusted[i], adjusted[i], 1.0));
        }
        ResearchSnapshot snapshot = new ResearchSnapshot();
        snapshot.setId(1L);
        snapshot.setName("test");
        snapshot.setSha256("empreinte");

        ResearchBacktestService.Result a = ResearchBacktestService.run(
                SnapshotSeriesLoader.toSeries(snapshot, STOCK, withSplit), StrategyType.SMA_CROSS, null, null, null);
        ResearchBacktestService.Result b = ResearchBacktestService.run(
                SnapshotSeriesLoader.toSeries(snapshot, STOCK, withoutSplit), StrategyType.SMA_CROSS, null, null, null);

        // la division ne change rien : memes trades, memes metriques
        assertEquals(b.trades(), a.trades());
        assertEquals(b.metrics(), a.metrics());
        // un seul trade, ouvert apres le creux et garde jusqu'a la fin
        assertEquals(1, a.trades().size());
        assertEquals(ExitReason.END_OF_PERIOD, a.trades().get(0).reason());

        // par contraste, le moteur lance sur les prix BRUTS vend juste apres la division (faux signal)
        BacktestResult onRaw = BacktestService.simulate(Prices.normalized(PriceSeries.of("TEST", "brut",
                        Arrays.asList(dates), Arrays.stream(raw).boxed().toList())), StrategyType.SMA_CROSS,
                StrategyRules.normalize(StrategyType.SMA_CROSS, null), ResearchBacktestService.RESEARCH_SETTINGS,
                null, null, null);
        LocalDate splitDate = dates[split];
        LocalDate windowEnd = dates[split + 30];
        boolean falseSell = onRaw.trades().stream().map(Trade::exitDate)
                .anyMatch(d -> !d.isBefore(splitDate) && !d.isAfter(windowEnd));
        assertTrue(falseSell, "le brut doit produire une vente dans les 30 seances suivant la division");
        assertTrue(a.trades().stream().map(Trade::exitDate)
                .noneMatch(d -> !d.isBefore(splitDate) && !d.isAfter(windowEnd)));
    }
}
