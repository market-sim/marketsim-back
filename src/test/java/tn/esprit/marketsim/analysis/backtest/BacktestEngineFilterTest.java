package tn.esprit.marketsim.analysis.backtest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntToDoubleFunction;

import org.junit.jupiter.api.Test;

import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.StrategyRules;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestResult;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Examined;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.ExitReason;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Run;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;

/**
 * Filtre d'entree du moteur (phase 7) : sans filtre, rien ne change ; avec un filtre, il accepte ou refuse les trades
 * du moteur sans filtre, sans reexaminer la suite d'un signal ignore.
 */
class BacktestEngineFilterTest {

    private static final LocalDate START = LocalDate.of(2020, 1, 1);
    private static final BacktestSettings SETTINGS = new BacktestSettings(10_000, 0.001, 0.0005, null, null, 1.0, 0.0);

    private static LocalDate[] dates(int n) {
        LocalDate[] d = new LocalDate[n];
        for (int i = 0; i < n; i++) {
            d[i] = START.plusDays(i);
        }
        return d;
    }

    private static double[] closes(int n, IntToDoubleFunction f) {
        double[] c = new double[n];
        for (int i = 0; i < n; i++) {
            c[i] = f.applyAsDouble(i);
        }
        return c;
    }

    /** Signaux HOLD partout, sauf ceux donnes (indice, signal). */
    private static Signal[] signals(int n, Object... pairs) {
        Signal[] s = new Signal[n];
        java.util.Arrays.fill(s, Signal.HOLD);
        for (int k = 0; k < pairs.length; k += 2) {
            s[(Integer) pairs[k]] = (Signal) pairs[k + 1];
        }
        return s;
    }

    /** Filtre qui note les jours consultes et refuse les signaux donnes. */
    private static final class Recording implements BacktestEngine.EntryFilter {
        final List<Integer> asked = new ArrayList<>();
        final java.util.Set<Integer> refused;

        Recording(Integer... refused) {
            this.refused = java.util.Set.of(refused);
        }

        @Override
        public boolean accept(int signalIndex, int entryIndex) {
            assertEquals(signalIndex + 1, entryIndex, "execution le lendemain du signal");
            asked.add(signalIndex);
            return !refused.contains(signalIndex);
        }
    }

    private static PriceSeries wavy(int n) {
        List<LocalDate> d = new ArrayList<>();
        List<Double> c = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            d.add(START.plusDays(i));
            c.add(100 + 0.1 * i + 8 * Math.sin(i / 5.0) + 3 * Math.sin(i / 1.7));
        }
        return PriceSeries.of("TEST", "TEST", d, c);
    }

    @Test
    void withoutFilterOrWithAFilterThatAcceptsEverythingNothingChanges() {
        int n = 400;
        PriceSeries series = wavy(n);
        for (StrategyType type : StrategyType.values()) {
            var params = StrategyRules.normalize(type, null);
            BacktestResult before = BacktestService.simulate(series, type, params, SETTINGS, null, null,
                    LocalDate.of(2020, 9, 1));
            BacktestService.Simulation none = BacktestService.simulateWithFilter(series, type, params, SETTINGS, null,
                    null, LocalDate.of(2020, 9, 1), null);
            BacktestService.Simulation all = BacktestService.simulateWithFilter(series, type, params, SETTINGS, null,
                    null, LocalDate.of(2020, 9, 1), (s, e) -> true);
            assertSameResult(before, none.result(), type + " : filtre nul");
            assertEquals(List.of(), none.examined());
            assertSameResult(before, all.result(), type + " : filtre qui accepte tout");
            assertEquals(before.trades(), all.examined().stream().map(x -> x.trade().rounded()).toList(),
                    type + " : chaque trade est une entree examinee acceptee");
            assertTrue(all.examined().stream().allMatch(Examined::accepted));
        }
    }

    @Test
    void anIgnoredSignalIsNotReexaminedInTheMiddleOfTheSameTrend() {
        // etat BUY du jour 2 au jour 6 (comme RSI ou Bollinger), SELL le jour 10, puis nouvel etat BUY le jour 14
        int n = 25;
        LocalDate[] d = dates(n);
        double[] c = closes(n, i -> 100 + i);
        Signal[] s = signals(n, 2, Signal.BUY, 3, Signal.BUY, 4, Signal.BUY, 5, Signal.BUY, 6, Signal.BUY,
                10, Signal.SELL, 14, Signal.BUY, 15, Signal.BUY, 18, Signal.SELL);

        Run unfiltered = BacktestEngine.run(d, c, s, 0, n - 1, SETTINGS);
        assertEquals(2, unfiltered.trades().size());
        assertEquals(d[3], unfiltered.trades().get(0).entryDate());     // signal du jour 2, achat le jour 3
        assertEquals(d[11], unfiltered.trades().get(0).exitDate());     // SELL du jour 10, vente le jour 11

        Recording refuseFirst = new Recording(2);
        Run filtered = BacktestEngine.run(d, c, s, 0, n - 1, SETTINGS, refuseFirst);
        // les jours 3 a 6 (meme etat BUY) ne sont jamais examines, ni ne donnent d'achat
        assertEquals(List.of(2, 14), refuseFirst.asked);
        assertEquals(1, filtered.trades().size());
        assertEquals(d[15], filtered.trades().get(0).entryDate());
        for (int t = 3; t <= 11; t++) {
            assertEquals(SETTINGS.initialCapital(), filtered.equity()[t], 1e-9, "aucune position le jour " + t);
        }
        Examined ignored = filtered.examined().get(0);
        assertFalse(ignored.accepted());
        assertEquals(2, ignored.signalIndex());
        Trade hypothetical = ignored.trade();
        Trade real = unfiltered.trades().get(0);
        assertEquals(real.entryDate(), hypothetical.entryDate());
        assertEquals(real.exitDate(), hypothetical.exitDate());
        assertEquals(real.reason(), hypothetical.reason());
        assertEquals(real.returnRate(), hypothetical.returnRate(), 1e-12);

        // un nouvel episode BUY pendant le trade ignore (jour 8) n'est pas examine non plus
        Signal[] s2 = signals(n, 2, Signal.BUY, 8, Signal.BUY, 10, Signal.SELL, 14, Signal.BUY, 18, Signal.SELL);
        Recording again = new Recording(2);
        BacktestEngine.run(d, c, s2, 0, n - 1, SETTINGS, again);
        assertEquals(List.of(2, 14), again.asked);
    }

    @Test
    void aStopLossExitFollowedByARebuyIsANewEntryAndIsExamined() {
        // le cours chute de 10 % le jour 6 : stop-loss a 5 %, l'etat BUY continue, donc rachat le lendemain
        int n = 20;
        LocalDate[] d = dates(n);
        double[] c = closes(n, i -> i < 6 ? 100 : 84 + i);
        Signal[] s = new Signal[n];
        java.util.Arrays.fill(s, Signal.BUY);
        BacktestSettings stop = new BacktestSettings(10_000, 0.001, 0, 0.05, null, 1.0, 0.0);

        Run unfiltered = BacktestEngine.run(d, c, s, 0, n - 1, stop);
        assertEquals(ExitReason.STOP_LOSS, unfiltered.trades().get(0).reason());
        assertEquals(d[6], unfiltered.trades().get(0).exitDate());
        assertEquals(d[7], unfiltered.trades().get(1).entryDate());

        Recording refuseFirst = new Recording(0);
        Run filtered = BacktestEngine.run(d, c, s, 0, n - 1, stop, refuseFirst);
        assertEquals(List.of(0, 6), refuseFirst.asked, "le trade ignore sort par le stop-loss, puis le rachat est "
                + "examine");
        assertEquals(ExitReason.STOP_LOSS, filtered.examined().get(0).trade().reason());
        assertEquals(d[7], filtered.trades().get(0).entryDate());
    }

    @Test
    void filteredTradesAreExactlyTheAcceptedTradesOfTheUnfilteredRun() {
        int n = 600;
        PriceSeries series = wavy(n);
        for (StrategyType type : List.of(StrategyType.SMA_CROSS, StrategyType.RSI, StrategyType.MACD,
                StrategyType.BOLLINGER, StrategyType.EMA_CROSS)) {
            var params = StrategyRules.normalize(type, null);
            BacktestService.Simulation unfiltered = BacktestService.simulateWithFilter(series, type, params, SETTINGS,
                    null, null, null, (sig, e) -> true);
            List<Trade> all = unfiltered.result().trades();
            assertTrue(all.size() >= 4, type + " : assez de trades pour le test (" + all.size() + ")");
            // refuse une entree sur deux (selon la parite du jour du signal)
            BacktestService.Simulation filtered = BacktestService.simulateWithFilter(series, type, params, SETTINGS,
                    null, null, null, (sig, e) -> sig % 2 == 0);
            assertEquals(all.size(), filtered.examined().size(), type + " : chaque trade sans filtre est examine");
            List<Trade> kept = new ArrayList<>();
            for (int i = 0; i < all.size(); i++) {
                Examined x = filtered.examined().get(i);
                Trade expected = all.get(i);
                assertEquals(x.signalIndex() % 2 == 0, x.accepted());
                assertEquals(expected.entryDate(), x.trade().entryDate());
                assertEquals(expected.exitDate(), x.trade().exitDate());
                assertEquals(expected.reason(), x.trade().reason());
                assertEquals(expected.returnRate(), x.trade().rounded().returnRate(), 1e-6);
                if (x.accepted()) {
                    kept.add(expected);
                }
            }
            List<Trade> actual = filtered.result().trades();
            assertEquals(kept.size(), actual.size());
            for (int i = 0; i < kept.size(); i++) {
                assertEquals(kept.get(i).entryDate(), actual.get(i).entryDate());
                assertEquals(kept.get(i).exitDate(), actual.get(i).exitDate());
                assertEquals(kept.get(i).returnRate(), actual.get(i).returnRate(), 1e-6, "meme rendement, autres "
                        + "montants");
            }
        }
    }

    @Test
    void withASplitDateTheRuleAppliesInEachOfTheThreeRuns() {
        PriceSeries series = wavy(500);
        var params = StrategyRules.normalize(StrategyType.MACD, null);
        LocalDate split = LocalDate.of(2020, 10, 1);
        BacktestEngine.EntryFilter odd = (sig, e) -> sig % 3 != 0;
        BacktestResult withSplit = BacktestService.simulateWithFilter(series, StrategyType.MACD, params, SETTINGS,
                null, null, split, odd).result();
        // chaque segment = le meme moteur filtre lance seul sur sa periode
        BacktestResult train = BacktestService.simulateWithFilter(series, StrategyType.MACD, params, SETTINGS, null,
                split.minusDays(1), null, odd).result();
        BacktestResult test = BacktestService.simulateWithFilter(series, StrategyType.MACD, params, SETTINGS, split,
                null, null, odd).result();
        assertEquals(train.metrics(), withSplit.train().metrics());
        assertEquals(test.metrics(), withSplit.test().metrics());
    }

    /** Meme resultat : metriques, entrainement, test, trades, annualisation et les quatre courbes. */
    static void assertSameResult(BacktestResult expected, BacktestResult actual, String message) {
        assertEquals(expected.metrics(), actual.metrics(), message);
        assertEquals(expected.train(), actual.train(), message);
        assertEquals(expected.test(), actual.test(), message);
        assertEquals(expected.trades(), actual.trades(), message);
        assertEquals(expected.periodsPerYear(), actual.periodsPerYear(), message);
        assertArrayEquals(expected.curves().dates(), actual.curves().dates(), message);
        assertArrayEquals(expected.curves().equity(), actual.curves().equity(), message);
        assertArrayEquals(expected.curves().buyHold(), actual.curves().buyHold(), message);
        assertArrayEquals(expected.curves().drawdown(), actual.curves().drawdown(), message);
    }
}
