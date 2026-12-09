package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.Trade;
import tn.esprit.marketsim.analysis.research.ResearchDatasetService.Row;
import tn.esprit.marketsim.analysis.research.ResearchTradeCount.LabeledTrade;
import tn.esprit.marketsim.analysis.research.ResearchTradeCountService.Prepared;

/**
 * Jeu de meta-labeling sur un instantane synthetique : meme instantane = meme empreinte, et chaque ligne reprend
 * bien l'exemple garde, le jour du signal, l'etiquette et les variables de ce jour. Ni base ni reseau.
 */
class ResearchDatasetServiceTest {

    /** Deux instruments synthetiques de 900 jours ouvres a partir de 2015, et leurs trades des 6 strategies. */
    private static Prepared prepared() {
        ResearchSnapshot snapshot = new ResearchSnapshot();
        snapshot.setId(1L);
        snapshot.setName("test");
        snapshot.setSha256("empreinte");
        Map<String, SnapshotSeries> series = new LinkedHashMap<>();
        List<LabeledTrade> trades = new ArrayList<>();
        for (String symbol : List.of("AAA", "BBB")) {
            int n = 900;
            LocalDate[] dates = new LocalDate[n];
            double[] o = new double[n];
            double[] h = new double[n];
            double[] l = new double[n];
            double[] c = new double[n];
            double[] v = new double[n];
            LocalDate d = LocalDate.of(2015, 1, 5);
            double phase = symbol.equals("AAA") ? 0 : 1.3;
            for (int i = 0; i < n; i++) {
                while (d.getDayOfWeek().getValue() > 5) {
                    d = d.plusDays(1);
                }
                dates[i] = d;
                d = d.plusDays(1);
                c[i] = 100 + 0.02 * i + 7 * Math.sin(i / 13.0 + phase) + 2 * Math.sin(i / 3.0);
                o[i] = c[i] * (1 + 0.003 * Math.cos(i));
                h[i] = Math.max(o[i], c[i]) * 1.008;
                l[i] = Math.min(o[i], c[i]) * 0.992;
                v[i] = Double.NaN;
            }
            SnapshotSeries s = new SnapshotSeries(1L, "test", "empreinte", symbol, ProviderRoute.EQUITY, dates, o, h,
                    l, c, v);
            series.put(symbol, s);
            for (StrategyType type : StrategyType.values()) {
                for (Trade t : ResearchBacktestService.run(s, type, null, null, null).trades()) {
                    trades.add(ResearchTradeCount.label(symbol, type, t));
                }
            }
        }
        trades.sort(ResearchTradeCount.ORDER);
        Map<String, LocalDate[]> sessions = new HashMap<>();
        series.forEach((k, s) -> sessions.put(k, s.dates()));
        return new Prepared(snapshot, series, trades, ResearchDatasetSplit.split(trades, sessions,
                ResearchDatasetSplit.MARGIN_SESSIONS));
    }

    private static final Map<String, ResearchCategory> CATEGORIES = Map.of("AAA", ResearchCategory.ETF, "BBB",
            ResearchCategory.STOCK);

    @Test
    void theSameSnapshotGivesTheSameDatasetHash() {
        List<String> first = ResearchDatasetService.csv(ResearchDatasetService.rows(prepared(), CATEGORIES));
        List<String> second = ResearchDatasetService.csv(ResearchDatasetService.rows(prepared(), CATEGORIES));
        assertEquals(first, second);
        assertEquals(ResearchDatasetService.sha256(first), ResearchDatasetService.sha256(second));
        assertEquals(64, ResearchDatasetService.sha256(first).length());

        List<String> changed = new ArrayList<>(first);
        changed.set(1, changed.get(1).replaceFirst(",0,", ",1,"));
        assertNotEquals(ResearchDatasetService.sha256(first), ResearchDatasetService.sha256(changed));
    }

    @Test
    void eachRowIsAKeptExampleWithItsSignalDayFeaturesAndLabel() {
        Prepared p = prepared();
        List<Row> rows = ResearchDatasetService.rows(p, CATEGORIES);

        long kept = p.examples().stream().filter(ResearchDatasetSplit.Example::kept).count();
        assertEquals(kept, rows.size());
        assertTrue(rows.size() > 50, "assez d'exemples pour que le test ait un sens : " + rows.size());

        for (Row r : rows) {
            SnapshotSeries s = p.series().get(r.symbol());
            int entry = Arrays.binarySearch(s.dates(), r.entryDate());
            assertEquals(s.dates()[entry - 1], r.signalDate(), "signal = seance qui precede l'entree");
            assertEquals(r.pnl() > 0 ? 1 : 0, r.label());
            assertTrue(r.weight() > 0 && r.weight() <= 1, "poids dans ]0, 1] : " + r.weight());
            // variables = valeurs du jour du signal
            Map<String, double[]> f = ResearchFeatures.compute(s.adjOpen(), s.adjHigh(), s.adjLow(), s.adjClose());
            for (int k = 0; k < ResearchFeatures.NUMERIC.size(); k++) {
                assertEquals(Double.doubleToLongBits(f.get(ResearchFeatures.NUMERIC.get(k).name())[entry - 1]),
                        Double.doubleToLongBits(r.features()[k]), r.id() + " " + ResearchFeatures.NUMERIC.get(k).name());
            }
        }
        // CSV : en-tete + une ligne par exemple, meme nombre de colonnes partout
        List<String> csv = ResearchDatasetService.csv(rows);
        int columns = ResearchDatasetService.header().size();
        assertEquals(rows.size() + 1, csv.size());
        csv.forEach(line -> assertEquals(columns, line.split(",", -1).length, line));
    }

    /**
     * Jeu complet (phase 4) : tous les trades fermes par leur strategie, purges et marges compris ; les lignes gardees
     * sont exactement celles du jeu de meta-labeling (memes variables, meme poids) ; aucun trade ferme de force.
     */
    @Test
    void theCompleteDatasetAddsPurgedAndMarginTradesAndKeepsTheOtherRowsUnchanged() {
        Prepared p = prepared();
        List<Row> kept = ResearchDatasetService.rows(p, CATEGORIES);
        List<Row> all = ResearchDatasetService.rows(p, CATEGORIES, ResearchDatasetService.Scope.ALL_CLOSED);

        long closed = p.examples().stream()
                .filter(e -> e.exclusion() != ResearchDatasetSplit.Exclusion.END_OF_PERIOD).count();
        long removed = p.examples().stream().filter(e -> e.exclusion() == ResearchDatasetSplit.Exclusion.PURGE
                || e.exclusion() == ResearchDatasetSplit.Exclusion.MARGIN).count();
        assertEquals(closed, all.size());
        assertEquals(kept.size() + removed, all.size());
        assertTrue(removed > 0, "le cas synthetique doit contenir des trades purges ou dans la marge");
        assertTrue(p.examples().stream().anyMatch(e -> e.exclusion() == ResearchDatasetSplit.Exclusion.END_OF_PERIOD),
                "le cas synthetique doit contenir des trades fermes en fin de periode");

        // lignes gardees : identiques champ a champ, poids compris
        List<Row> keptInAll = all.stream().filter(r -> r.exclusion() == null).toList();
        assertEquals(kept.size(), keptInAll.size());
        for (int i = 0; i < kept.size(); i++) {
            Row a = kept.get(i);
            Row b = keptInAll.get(i);
            assertEquals(a.id(), b.id());
            assertEquals(Double.doubleToLongBits(a.weight()), Double.doubleToLongBits(b.weight()), a.id());
            assertEquals(Arrays.toString(a.features()), Arrays.toString(b.features()), a.id());
            assertEquals(a.label(), b.label());
            assertEquals(a.returnRate(), b.returnRate());
        }
        // lignes ajoutees : purge ou marge, jamais une fin de periode
        all.stream().filter(r -> r.exclusion() != null).forEach(r -> assertTrue(
                r.exclusion() == ResearchDatasetSplit.Exclusion.PURGE
                        || r.exclusion() == ResearchDatasetSplit.Exclusion.MARGIN, r.id()));

        // CSV : colonne exclusion apres assignment ; le CSV du jeu de meta-labeling ne change pas
        List<String> csv = ResearchDatasetService.csv(all, ResearchDatasetService.Scope.ALL_CLOSED);
        List<String> header = ResearchDatasetService.header(ResearchDatasetService.Scope.ALL_CLOSED);
        assertEquals(ResearchDatasetService.header().size() + 1, header.size());
        assertEquals(header.indexOf("assignment") + 1, header.indexOf("exclusion"));
        assertEquals(String.join(",", header), csv.get(0));
        csv.forEach(line -> assertEquals(header.size(), line.split(",", -1).length, line));
        assertEquals(ResearchDatasetService.csv(kept), ResearchDatasetService.csv(kept, ResearchDatasetService.Scope.KEPT));
        assertTrue(csv.stream().skip(1).anyMatch(line -> line.contains(",PURGE,") || line.contains(",MARGIN,")));
    }
}
