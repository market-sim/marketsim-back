package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.ExitReason;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.Block;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.BlockCount;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.Counts;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.LabeledTrade;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.PairCount;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.YearCount;

/** Comptage des trades sur une liste synthetique dont chaque compte est connu d'avance. */
class ResearchTradeCountTest {

    private static LabeledTrade t(String symbol, StrategyType strategy, String entry, String exit, double pnl, int bars,
                                  ExitReason reason) {
        Trade trade = new Trade(LocalDate.parse(entry), 100, LocalDate.parse(exit), 100 + pnl / 10, 10, 1000, pnl,
                pnl / 1000, 2, bars, bars + bars / 2, reason);
        return ResearchTradeCount.label(symbol, strategy, trade);
    }

    private static final List<LabeledTrade> TRADES = List.of(
            t("SPY", StrategyType.SMA_CROSS, "2016-03-01", "2016-03-21", 50, 14, ExitReason.SIGNAL),   // entr., gagnant
            t("SPY", StrategyType.SMA_CROSS, "2017-12-20", "2018-01-10", -20, 13, ExitReason.SIGNAL),  // entr., a cheval
            t("SPY", StrategyType.RSI, "2019-05-01", "2019-06-03", 10, 22, ExitReason.SIGNAL),         // validation
            t("SPY", StrategyType.RSI, "2021-02-01", "2021-03-01", -5, 19, ExitReason.SIGNAL),         // test
            t("AAPL", StrategyType.MACD, "2015-01-05", "2015-04-06", 0, 63, ExitReason.SIGNAL),        // entr., nul = perdant
            t("AAPL", StrategyType.MACD, "2026-10-01", "2026-12-01", 100, 43, ExitReason.END_OF_PERIOD), // exclu
            t("BTC/USD", StrategyType.SMA_CROSS, "2019-02-01", "2019-03-01", 30, 28, ExitReason.SIGNAL), // a part
            t("BTC/USD", StrategyType.SMA_CROSS, "2022-01-01", "2022-02-01", -30, 31, ExitReason.SIGNAL));

    @Test
    void blocksCountOnlyClosedTradesOutsideTheUnseenAsset() {
        Counts c = ResearchTradeCount.count(TRADES);

        assertEquals(5, c.examples());
        assertEquals(1, c.endOfPeriodExcluded());
        assertEquals(new BlockCount(Block.TRAIN, 3, 1, 2, 1.0 / 3, 1), c.blocks().get(0));
        assertEquals(new BlockCount(Block.VALIDATION, 1, 1, 0, 0.0, 0), c.blocks().get(1));
        assertEquals(new BlockCount(Block.TEST, 1, 0, 1, 0.0, 0), c.blocks().get(2));
        // BTC/USD a part : un exemple de la periode de validation, un de la periode de test
        assertEquals(new BlockCount(Block.TRAIN, 0, 0, 0, null, 0), c.unseenAsset().get(0));
        assertEquals(1, c.unseenAsset().get(1).examples());
        assertEquals(1, c.unseenAsset().get(2).examples());
    }

    @Test
    void durationsUseClosedTradesEndedBefore2021WithoutTheUnseenAsset() {
        // 14, 13, 22 et 63 seances (le test de 2021, le trade exclu et BTC/USD n'en font pas partie)
        ResearchTradeCount.Durations d = ResearchTradeCount.count(TRADES).durations();
        assertEquals(4, d.trades());
        assertEquals(63, d.max());
        assertEquals(63, d.p95());
        assertEquals(63, d.p99());

        List<Integer> oneToTwenty = IntStream.rangeClosed(1, 20).boxed().toList();
        assertEquals(19, ResearchTradeCount.percentile(oneToTwenty, 95));
        assertEquals(20, ResearchTradeCount.percentile(oneToTwenty, 99));
        List<Integer> oneToHundred = IntStream.rangeClosed(1, 100).boxed().toList();
        assertEquals(95, ResearchTradeCount.percentile(oneToHundred, 95));
        assertEquals(99, ResearchTradeCount.percentile(oneToHundred, 99));
    }

    @Test
    void countsPerInstrumentStrategyAndYear() {
        Counts c = ResearchTradeCount.count(TRADES);
        assertTrue(c.pairs().contains(new PairCount("AAPL", StrategyType.MACD, 1, 0, 1)));
        assertTrue(c.pairs().contains(new PairCount("SPY", StrategyType.SMA_CROSS, 2, 1, 0)));
        assertTrue(c.pairs().contains(new PairCount("BTC/USD", StrategyType.SMA_CROSS, 2, 1, 0)));
        assertEquals(List.of(
                new YearCount("AAPL", StrategyType.MACD, 2015, 1, 0),
                new YearCount("BTC/USD", StrategyType.SMA_CROSS, 2019, 1, 1),
                new YearCount("BTC/USD", StrategyType.SMA_CROSS, 2022, 1, 0),
                new YearCount("SPY", StrategyType.RSI, 2019, 1, 1),
                new YearCount("SPY", StrategyType.RSI, 2021, 1, 0),
                new YearCount("SPY", StrategyType.SMA_CROSS, 2016, 1, 1),
                new YearCount("SPY", StrategyType.SMA_CROSS, 2017, 1, 0)), c.years());
    }

    @Test
    void criteriaAreCheckedAgainstTheirThresholds() {
        Counts c = ResearchTradeCount.count(TRADES);
        assertFalse(c.criteria().get(0).met(), "3 exemples d'entrainement < 1 000");
        assertTrue(c.criteria().get(1).met(), "classe minoritaire (gagnants) 33,3 % >= 25 %");
        assertEquals("33,3 %", c.criteria().get(1).value());
        assertFalse(c.criteria().get(2).met(), "1 exemple de test < 150");
        assertFalse(c.criteriaMet());
    }

    @Test
    void theTradesCsvHasOneLinePerExampleWithItsFinalBlock() {
        // marge 0 : seule la purge joue (les seances ne servent pas)
        List<String> lines = ResearchTradeCountService.tradesCsv(ResearchDatasetSplit.split(TRADES, java.util.Map.of(),
                0));
        assertEquals(TRADES.size() + 1, lines.size());
        assertEquals("SPY,SMA_CROSS,2017-12-20,2018-01-10,100.0,98.0,13,19,-20.0,-0.02,0,0,TRAIN,1,0,TRAIN,PURGE",
                lines.get(2));
        assertEquals("BTC/USD,SMA_CROSS,2019-02-01,2019-03-01,100.0,103.0,28,42,30.0,0.03,1,0,VALIDATION,0,1,"
                + "UNSEEN_ASSET,", lines.get(7));
        assertTrue(lines.get(6).endsWith(",TEST,END_OF_PERIOD"), lines.get(6));
    }
}
