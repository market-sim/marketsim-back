package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.ExitReason;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Assignment;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.BlockSplit;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Example;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Exclusion;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.LabeledTrade;

/**
 * Bloc final des exemples (purge exacte, marge avant les frontieres) et reference « type de strategie seul », sur
 * des exemples synthetiques dont chaque resultat est connu d'avance.
 */
class ResearchDatasetSplitTest {

    private static LabeledTrade t(String symbol, StrategyType strategy, String entry, String exit, double pnl,
                                  ExitReason reason) {
        return ResearchTradeCount.label(symbol, strategy, new Trade(LocalDate.parse(entry), 100,
                LocalDate.parse(exit), 100 + pnl / 10, 10, 1000, pnl, pnl / 1000, 2, 10, 14, reason));
    }

    /** Jours ouvres de 2014 a 2023 (calendrier synthetique, sans jours feries). */
    private static LocalDate[] weekdays() {
        List<LocalDate> days = new ArrayList<>();
        for (LocalDate d = LocalDate.of(2014, 1, 1); d.isBefore(LocalDate.of(2024, 1, 1)); d = d.plusDays(1)) {
            if (d.getDayOfWeek().getValue() <= 5) {
                days.add(d);
            }
        }
        return days.toArray(new LocalDate[0]);
    }

    private static final Map<String, LocalDate[]> SESSIONS = Map.of("SPY", weekdays(), "AAPL", weekdays());

    private static final List<LabeledTrade> TRADES = List.of(
            t("SPY", StrategyType.SMA_CROSS, "2016-03-01", "2016-03-21", 50, ExitReason.SIGNAL),   // garde
            t("SPY", StrategyType.SMA_CROSS, "2017-12-20", "2018-01-10", -20, ExitReason.SIGNAL),  // purge
            t("SPY", StrategyType.RSI, "2017-12-05", "2017-12-15", 10, ExitReason.SIGNAL),         // marge (>= 04/12)
            t("SPY", StrategyType.RSI, "2017-12-01", "2017-12-15", 10, ExitReason.SIGNAL),         // garde (< 04/12)
            t("SPY", StrategyType.MACD, "2020-12-10", "2020-12-21", -5, ExitReason.SIGNAL),        // marge
            t("SPY", StrategyType.MACD, "2020-11-02", "2021-01-05", -5, ExitReason.SIGNAL),        // purge
            t("SPY", StrategyType.RSI, "2021-02-01", "2021-03-01", -5, ExitReason.SIGNAL),         // test, garde
            t("AAPL", StrategyType.MACD, "2023-10-02", "2023-12-29", 9, ExitReason.END_OF_PERIOD), // fin de periode
            t("BTC/USD", StrategyType.SMA_CROSS, "2019-02-01", "2019-03-01", 30, ExitReason.SIGNAL),
            t("BTC/USD", StrategyType.SMA_CROSS, "2020-12-25", "2021-01-10", -30, ExitReason.SIGNAL)); // pas de purge

    @Test
    void theMarginStartsAtTheTwentiethSessionBeforeTheBoundary() {
        // decembre 2017 : 20 jours ouvres du lundi 4 au vendredi 29
        assertEquals(LocalDate.of(2017, 12, 4), ResearchDatasetSplit.marginStart(weekdays(),
                LocalDate.of(2018, 1, 1), 20));
        assertEquals(LocalDate.of(2020, 12, 4), ResearchDatasetSplit.marginStart(weekdays(),
                LocalDate.of(2021, 1, 1), 20));
    }

    @Test
    void purgeThenMarginAreAppliedBlockByBlock() {
        List<Example> examples = ResearchDatasetSplit.split(TRADES, SESSIONS, 20);

        // null = garde
        assertEquals(java.util.Arrays.asList(null, Exclusion.PURGE, Exclusion.MARGIN, null, Exclusion.MARGIN,
                Exclusion.PURGE, null, Exclusion.END_OF_PERIOD, null, null),
                examples.stream().map(Example::exclusion).toList());
        assertEquals(Assignment.UNSEEN_ASSET, examples.get(9).assignment(), "BTC/USD : bloc a part, jamais purge");

        List<BlockSplit> blocks = ResearchDatasetSplit.summarize(examples);
        assertEquals(new BlockSplit(Assignment.TRAIN, 4, 1, 1, 2, 2, 0, 0.0), blocks.get(0));
        assertEquals(new BlockSplit(Assignment.VALIDATION, 2, 1, 1, 0, 0, 0, null), blocks.get(1));
        assertEquals(new BlockSplit(Assignment.TEST, 1, 0, 0, 1, 0, 1, 0.0), blocks.get(2));
        assertEquals(new BlockSplit(Assignment.UNSEEN_ASSET, 2, 0, 0, 2, 1, 1, 0.5), blocks.get(3));
    }

    @Test
    void aWiderMarginRemovesMoreExamples() {
        assertEquals(2, ResearchDatasetSplit.removedWith(TRADES, SESSIONS, 0), "purge seule");
        assertEquals(4, ResearchDatasetSplit.removedWith(TRADES, SESSIONS, 20));
        // 95 seances : l'entree du 01/12/2017 tombe aussi dans la marge
        assertEquals(5, ResearchDatasetSplit.removedWith(TRADES, SESSIONS, 95));
    }

    // ----- reference « type de strategie seul » -----

    private static Example ex(StrategyType type, boolean win, Assignment block) {
        return new Example(t("SPY", type, "2016-03-01", "2016-03-21", win ? 10 : -10, ExitReason.SIGNAL), block,
                null);
    }

    @Test
    void theStrategyTypeBaselineUsesTheTrainingWinRateOfEachStrategy() {
        List<Example> examples = List.of(
                ex(StrategyType.RSI, true, Assignment.TRAIN), ex(StrategyType.RSI, true, Assignment.TRAIN),
                ex(StrategyType.RSI, true, Assignment.TRAIN), ex(StrategyType.RSI, false, Assignment.TRAIN),
                ex(StrategyType.MACD, true, Assignment.TRAIN), ex(StrategyType.MACD, false, Assignment.TRAIN),
                ex(StrategyType.MACD, false, Assignment.TRAIN), ex(StrategyType.MACD, false, Assignment.TRAIN),
                // test : probabilites 0,75 ; 0,75 ; 0,25 ; 0,25 ; 0,5 (SMA absente de l'entrainement -> taux global)
                ex(StrategyType.RSI, true, Assignment.TEST), ex(StrategyType.RSI, false, Assignment.TEST),
                ex(StrategyType.MACD, false, Assignment.TEST), ex(StrategyType.MACD, true, Assignment.TEST),
                ex(StrategyType.SMA_CROSS, true, Assignment.TEST),
                // un exemple retire ne compte pas
                new Example(ex(StrategyType.RSI, false, Assignment.TEST).trade(), Assignment.TEST, Exclusion.MARGIN));

        StrategyTypeBaseline.Result r = StrategyTypeBaseline.evaluate(examples);

        assertEquals(0.75, r.trainWinRate().get(StrategyType.RSI));
        assertEquals(0.25, r.trainWinRate().get(StrategyType.MACD));
        assertEquals(0.5, r.overallTrainRate());
        StrategyTypeBaseline.Evaluation test = r.evaluations().get(1);
        assertEquals(Assignment.TEST, test.block());
        assertEquals(5, test.examples());
        assertEquals(0.6, test.winnerShare(), 1e-12);
        assertEquals(0.4, test.accuracy(), 1e-12);                     // 0,5 n'est pas > 0,5 : predit perdant
        assertEquals(0.3, test.brier(), 1e-12);
        assertEquals(0.5, test.auc(), 1e-12);
        assertEquals(0, r.evaluations().get(0).examples(), "aucun exemple de validation");
        assertNull(r.evaluations().get(0).auc());
    }

    @Test
    void aucHandlesTiesWithAverageRanks() {
        assertEquals(1.0, StrategyTypeBaseline.auc(new double[] { 0.2, 0.4, 0.6, 0.8 },
                new boolean[] { false, false, true, true }));
        assertEquals(0.0, StrategyTypeBaseline.auc(new double[] { 0.2, 0.4, 0.6, 0.8 },
                new boolean[] { true, true, false, false }));
        assertEquals(0.5, StrategyTypeBaseline.auc(new double[] { 0.7, 0.7, 0.7 },
                new boolean[] { true, false, true }));
        assertEquals(1.0, StrategyTypeBaseline.auc(new double[] { 0.75, 0.75, 0.25, 0.25 },
                new boolean[] { true, true, false, false }));
        assertNull(StrategyTypeBaseline.auc(new double[] { 0.3, 0.6 }, new boolean[] { true, true }));
    }
}
