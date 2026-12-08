package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.research.RegimePerformance.BlockRows;
import tn.esprit.marketsim.analysis.research.RegimePerformance.Row;
import tn.esprit.marketsim.analysis.research.RegimePerformance.Segment;
import tn.esprit.marketsim.analysis.research.RegimePerformance.Trade;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Assignment;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Example;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Exclusion;
import tn.esprit.marketsim.analysis.research.ResearchRegimeService.CsvRow;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.Block;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.LabeledTrade;
import tn.esprit.marketsim.analysis.research.ResearchTradeCountService.Prepared;

/** Performance par regime au jour du signal et controle des lignes du CSV des regimes (sans base). */
class RegimePerformanceTest {

    private static final double EPS = 1e-12;
    /** Dix seances consecutives : D[0] = 2020-01-01 ... D[9] = 2020-01-10. */
    static final LocalDate[] D = new LocalDate[10];

    static {
        for (int i = 0; i < D.length; i++) {
            D[i] = LocalDate.of(2020, 1, 1).plusDays(i);
        }
    }

    // ----- jour du signal -----

    @Test
    void theSignalDayIsTheSessionBeforeTheEntry() {
        assertEquals(D[2], RegimePerformance.signalDate(D, D[3]));
        assertEquals(D[0], RegimePerformance.signalDate(D, D[1]));
        assertNull(RegimePerformance.signalDate(D, D[0]), "premiere seance : pas de veille");
        assertNull(RegimePerformance.signalDate(D, LocalDate.of(2021, 1, 1)), "entree absente des seances");
    }

    // ----- cas synthetique -----

    static LabeledTrade trade(StrategyType strategy, LocalDate entry, double returnRate, boolean endOfPeriod) {
        return new LabeledTrade("AAA", strategy, entry, entry.plusDays(1), 100, 100 * (1 + returnRate), 1, 1,
                1000 * returnRate, returnRate, returnRate > 0, endOfPeriod, Block.TRAIN, false);
    }

    /**
     * Regimes : D[1], D[2] haussier calme, D[3] agite, D[4] baissier ; D[0] sans regime (chauffe).
     * Trades (strategie, entree -> jour du signal, rendement, bloc) :
     * RSI D[2]->D[1] +10 % TRAIN ; RSI D[3]->D[2] -2 % TRAIN ; RSI D[4]->D[3] +4 % TEST ;
     * MACD D[5]->D[4] -6 % TEST ; MACD D[1]->D[0] +1 % TRAIN (sans regime) ; MACD D[0] (aucune veille) +3 % TRAIN ;
     * SMA_CROSS ferme en fin de periode : exclu.
     */
    static Prepared synthetic() {
        List<Example> examples = new ArrayList<>();
        examples.add(new Example(trade(StrategyType.RSI, D[2], 0.10, false), Assignment.TRAIN, null));
        examples.add(new Example(trade(StrategyType.RSI, D[3], -0.02, false), Assignment.TRAIN, Exclusion.PURGE));
        examples.add(new Example(trade(StrategyType.RSI, D[4], 0.04, false), Assignment.TEST, null));
        examples.add(new Example(trade(StrategyType.MACD, D[5], -0.06, false), Assignment.TEST, null));
        examples.add(new Example(trade(StrategyType.MACD, D[1], 0.01, false), Assignment.TRAIN, Exclusion.MARGIN));
        examples.add(new Example(trade(StrategyType.MACD, D[0], 0.03, false), Assignment.TRAIN, null));
        examples.add(new Example(trade(StrategyType.SMA_CROSS, D[6], 0.50, true), Assignment.TRAIN,
                Exclusion.END_OF_PERIOD));
        double[] flat = new double[D.length];
        SnapshotSeries series = new SnapshotSeries(1L, "test", "a".repeat(64), "AAA", ProviderRoute.EQUITY, D,
                flat, flat, flat, flat, flat);
        return new Prepared(new ResearchSnapshot(), Map.of("AAA", series),
                examples.stream().map(Example::trade).toList(), examples);
    }

    static Map<String, Map<LocalDate, RegimeCode>> syntheticRegimes() {
        return Map.of("AAA", Map.of(D[1], RegimeCode.HAUSSIER_CALME, D[2], RegimeCode.HAUSSIER_CALME,
                D[3], RegimeCode.AGITE, D[4], RegimeCode.BAISSIER));
    }

    static void assertRow(Row row, StrategyType strategy, RegimeCode regime, int trades, int winners,
                          double winRate, double meanReturn) {
        assertEquals(strategy, row.strategy());
        assertEquals(regime, row.regime());
        assertEquals(trades, row.trades());
        assertEquals(winners, row.winners());
        assertEquals(winRate, row.winRate(), EPS);
        assertEquals(meanReturn, row.meanReturn(), EPS);
    }

    @Test
    void eachTradeGetsTheRegimeOfItsSignalDayAndEndOfPeriodTradesAreLeftOut() {
        List<Trade> trades = ResearchRegimeService.trades(synthetic(), syntheticRegimes(), Map.of());

        assertEquals(6, trades.size(), "le trade ferme en fin de periode est exclu ; purge et marge comptent");
        assertEquals(RegimeCode.HAUSSIER_CALME, trades.get(0).regime());
        assertEquals(D[1], trades.get(0).signalDate());
        assertEquals(RegimeCode.AGITE, trades.get(2).regime());
        assertEquals(RegimeCode.BAISSIER, trades.get(3).regime());
        assertNull(trades.get(4).regime(), "signal le jour de chauffe : aucun regime");
        assertNull(trades.get(5).signalDate(), "entree a la premiere seance : aucun jour du signal");
        assertEquals(2, RegimePerformance.withoutRegime(trades));
    }

    @Test
    void tradesAreAggregatedByStrategyAndRegime() {
        List<Trade> trades = ResearchRegimeService.trades(synthetic(), syntheticRegimes(), Map.of());

        List<Row> overall = RegimePerformance.byStrategyAndRegime(trades);
        assertEquals(3, overall.size(), "seules les paires qui ont des trades");
        assertRow(overall.get(0), StrategyType.RSI, RegimeCode.HAUSSIER_CALME, 2, 1, 0.5, 0.04);
        assertRow(overall.get(1), StrategyType.RSI, RegimeCode.AGITE, 1, 1, 1.0, 0.04);
        assertRow(overall.get(2), StrategyType.MACD, RegimeCode.BAISSIER, 1, 0, 0.0, -0.06);

        List<Row> byStrategy = RegimePerformance.byStrategy(trades);
        assertEquals(2, byStrategy.size());
        assertRow(byStrategy.get(0), StrategyType.RSI, null, 3, 2, 2.0 / 3, 0.04);
        assertRow(byStrategy.get(1), StrategyType.MACD, null, 1, 0, 0.0, -0.06);

        List<Row> byRegime = RegimePerformance.byRegime(trades);
        assertEquals(3, byRegime.size());
        assertRow(byRegime.get(0), null, RegimeCode.HAUSSIER_CALME, 2, 1, 0.5, 0.04);
        assertRow(byRegime.get(1), null, RegimeCode.BAISSIER, 1, 0, 0.0, -0.06);
        assertRow(byRegime.get(2), null, RegimeCode.AGITE, 1, 1, 1.0, 0.04);
    }

    @Test
    void theSameTablesAreGivenBlockByBlock() {
        List<BlockRows> blocks = RegimePerformance.byBlock(ResearchRegimeService.trades(synthetic(),
                syntheticRegimes(), Map.of()));

        assertEquals(2, blocks.size());
        BlockRows train = blocks.get(0);
        assertEquals(Segment.TRAIN, train.block());
        assertEquals(4, train.trades());
        assertEquals(2, train.withoutRegime());
        assertEquals(1, train.rows().size());
        assertRow(train.rows().get(0), StrategyType.RSI, RegimeCode.HAUSSIER_CALME, 2, 1, 0.5, 0.04);

        BlockRows test = blocks.get(1);
        assertEquals(Segment.TEST, test.block());
        assertEquals(2, test.trades());
        assertEquals(0, test.withoutRegime());
        assertRow(test.rows().get(0), StrategyType.RSI, RegimeCode.AGITE, 1, 1, 1.0, 0.04);
        assertRow(test.rows().get(1), StrategyType.MACD, RegimeCode.BAISSIER, 1, 0, 0.0, -0.06);
    }

    @Test
    void theUnseenAssetIsSetAsideWhileItsHmmLearns() {
        LocalDate end = LocalDate.of(2020, 12, 31);
        assertEquals(Segment.UNSEEN_ASSET_HMM_TRAINING, RegimePerformance.segment(Assignment.UNSEEN_ASSET,
                LocalDate.of(2019, 6, 3), end));
        assertEquals(Segment.UNSEEN_ASSET_HMM_TRAINING, RegimePerformance.segment(Assignment.UNSEEN_ASSET, end, end),
                "signal le dernier jour d'apprentissage : encore dedans");
        assertEquals(Segment.UNSEEN_ASSET, RegimePerformance.segment(Assignment.UNSEEN_ASSET,
                LocalDate.of(2021, 1, 1), end));
        assertEquals(Segment.UNSEEN_ASSET, RegimePerformance.segment(Assignment.UNSEEN_ASSET,
                LocalDate.of(2019, 6, 3), null), "fin d'apprentissage inconnue");
        assertEquals(Segment.TRAIN, RegimePerformance.segment(Assignment.TRAIN, LocalDate.of(2010, 1, 4),
                LocalDate.of(2017, 12, 29)), "seul l'actif jamais vu est coupe");

        // dans le cas synthetique, AAA joue l'actif jamais vu ; son HMM apprend jusqu'a D[2]
        Prepared p = synthetic();
        List<Example> unseen = p.examples().stream().map(e -> new Example(e.trade(), Assignment.UNSEEN_ASSET,
                e.exclusion())).toList();
        List<Trade> trades = ResearchRegimeService.trades(new Prepared(p.snapshot(), p.series(), p.trades(), unseen),
                syntheticRegimes(), Map.of("AAA", D[2]));
        // signaux D[1], D[2], D[0] et entree D[0] : mis a part ; signaux D[3], D[4] : apres l'apprentissage
        assertEquals(List.of(Segment.UNSEEN_ASSET_HMM_TRAINING, Segment.UNSEEN_ASSET_HMM_TRAINING,
                Segment.UNSEEN_ASSET, Segment.UNSEEN_ASSET, Segment.UNSEEN_ASSET_HMM_TRAINING,
                Segment.UNSEEN_ASSET_HMM_TRAINING), trades.stream().map(Trade::segment).toList());
        List<Trade> general = RegimePerformance.general(trades);
        assertEquals(2, general.size());
        assertRow(RegimePerformance.byStrategyAndRegime(general).get(0), StrategyType.RSI, RegimeCode.AGITE, 1, 1, 1.0,
                0.04);
        List<BlockRows> blocks = RegimePerformance.byBlock(trades);
        assertEquals(Segment.UNSEEN_ASSET_HMM_TRAINING, blocks.get(0).block());
        assertEquals(4, blocks.get(0).trades());
        assertEquals(Segment.UNSEEN_ASSET, blocks.get(1).block());
        assertEquals(2, blocks.get(1).trades());
    }

    // ----- lignes du CSV -----

    @Test
    void aValidLineIsRead() {
        CsvRow row = ResearchRegimeService.parseLine("BTC/USD,2020-03-12,0.01,0.04,0.95,AGITE", 2);
        assertEquals("BTC/USD", row.symbol());
        assertEquals(LocalDate.of(2020, 3, 12), row.date());
        assertEquals(0.95, row.agite());
        assertEquals(RegimeCode.AGITE, row.regime());
        assertEquals(RegimeCode.NEUTRE,
                ResearchRegimeService.parseLine("SPY,2020-03-12,0.2,0.7,0.1,NEUTRE", 2).regime(),
                "la colonne du milieu porte baissier ou neutre");
        assertEquals(RegimeCode.BAISSIER,
                ResearchRegimeService.parseLine("SPY,2020-03-12,0.2,0.7,0.1,BAISSIER", 2).regime());
    }

    @Test
    void invalidLinesAreRefusedWithTheirNumber() {
        List<String> bad = List.of(
                "SPY,2020-03-12,0.2,0.7,0.1,AGITE",            // regime qui n'est pas la colonne la plus probable
                "SPY,2020-03-12,0.2,0.7,0.2,BAISSIER",         // somme 1,1
                "SPY,2020-03-12,-0.1,0.6,0.5,BAISSIER",        // probabilite negative (somme 1)
                "SPY,2020-03-12,NaN,0.6,0.4,BAISSIER",
                "SPY,2020-03-12,0.2,0.7,0.1",                  // 5 colonnes
                "SPY,2020-13-12,0.2,0.7,0.1,BAISSIER",         // date
                "SPY,2020-03-12,0.2,0.7,0.1,BULL");            // regime inconnu
        for (String line : bad) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> ResearchRegimeService.parseLine(line, 7), line);
            assertTrue(e.getMessage().startsWith("Ligne 7 : "), e.getMessage());
        }
    }

    @Test
    void theHeaderAndDuplicateDatesAreChecked() {
        assertThrows(IllegalArgumentException.class, () -> ResearchRegimeService.parseCsv(
                List.of("symbol,date,p0,p1,p2,regime", "SPY,2020-03-12,0.2,0.7,0.1,NEUTRE")));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ResearchRegimeService.parseCsv(List.of(ResearchRegimeService.HEADER,
                        "SPY,2020-03-12,0.2,0.7,0.1,NEUTRE", "SPY,2020-03-12,0.1,0.8,0.1,NEUTRE")));
        assertTrue(e.getMessage().contains("Ligne 3") && e.getMessage().contains("double"), e.getMessage());
        assertEquals(2, ResearchRegimeService.parseCsv(List.of(ResearchRegimeService.HEADER,
                "SPY,2020-03-12,0.2,0.7,0.1,NEUTRE", "QQQ,2020-03-12,0.1,0.8,0.1,NEUTRE", "")).size());
    }
}
