package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** Variables du jeu de meta-labeling et poids d'unicite, sur des series inventees. */
class ResearchFeaturesTest {

    /** Serie OHLC deterministe de n seances. */
    private static double[][] ohlc(int n) {
        double[] open = new double[n];
        double[] high = new double[n];
        double[] low = new double[n];
        double[] close = new double[n];
        for (int i = 0; i < n; i++) {
            close[i] = 100 + 0.03 * i + 6 * Math.sin(i / 11.0) + 2 * Math.sin(i / 3.0);
            open[i] = close[i] * (1 + 0.004 * Math.sin(i / 2.0));
            high[i] = Math.max(open[i], close[i]) * 1.01;
            low[i] = Math.min(open[i], close[i]) * 0.99;
        }
        return new double[][] { open, high, low, close };
    }

    @Test
    void changingFutureBarsChangesNoPastValue() {
        int n = 400;
        int k = 299;                                                     // derniere seance non modifiee
        double[][] a = ohlc(n);
        double[][] b = ohlc(n);
        double[] factors = { 0.4, 2.5, 0.3, 1.7 };                       // ouverture, plus haut, plus bas, cloture
        for (int i = k + 1; i < n; i++) {                                // avenir bouleverse
            for (int c = 0; c < 4; c++) {
                b[c][i] = b[c][i] * (i % 2 == 0 ? factors[c] : 1 / factors[c]);
            }
        }
        Map<String, double[]> before = ResearchFeatures.compute(a[0], a[1], a[2], a[3]);
        Map<String, double[]> after = ResearchFeatures.compute(b[0], b[1], b[2], b[3]);

        assertEquals(ResearchFeatures.NUMERIC.size(), before.size());
        for (ResearchFeatures.Feature f : ResearchFeatures.NUMERIC) {
            double[] x = before.get(f.name());
            double[] y = after.get(f.name());
            for (int i = 0; i <= k; i++) {
                assertEquals(Double.doubleToLongBits(x[i]), Double.doubleToLongBits(y[i]), f.name() + " a " + i);
            }
            // et l'avenir, lui, change bien (le test n'est pas vide)
            assertTrue(Double.compare(x[k + 2], y[k + 2]) != 0 || Double.isNaN(x[k + 2]), f.name());
        }
        // toutes les variables sont calculables apres 252 seances
        for (ResearchFeatures.Feature f : ResearchFeatures.NUMERIC) {
            assertTrue(Double.isFinite(before.get(f.name())[k]), f.name());
        }
    }

    @Test
    void returnsLocationAndGapAreRightByHand() {
        double[] close = { 10, 11, 12, 13, 14, 15, 16 };
        double[] open = { 10, 10.5, 12.1, 13, 14, 15, 16 };
        double[] high = { 10, 12, 12.5, 13, 14, 15, 16 };
        double[] low = { 10, 8, 11.5, 13, 14, 15, 16 };
        Map<String, double[]> f = ResearchFeatures.compute(open, high, low, close);

        double[] ret5 = f.get("ret_5");
        assertTrue(Double.isNaN(ret5[4]), "pas 5 seances d'historique : vide");
        assertEquals(0.5, ret5[5], 1e-15);                              // 15 / 10 - 1
        assertEquals(16.0 / 11 - 1, ret5[6], 1e-15);

        double[] location = f.get("close_location");
        assertEquals(0.75, location[1], 1e-15);                         // (11 - 8) / (12 - 8)
        assertTrue(Double.isNaN(location[0]), "plus haut = plus bas : vide, jamais 0,5 invente");

        double[] gap = f.get("gap_open");
        assertTrue(Double.isNaN(gap[0]));
        assertEquals(0.05, gap[1], 1e-15);                              // 10,5 / 10 - 1
        assertTrue(Double.isNaN(f.get("rsi_14")[6]), "RSI 14 : historique trop court, vide");
        assertTrue(Double.isNaN(f.get("drawdown_252")[6]));
    }

    @Test
    void atrFollowsWilderByHand() {
        double[] high = { 10, 12, 13, 11 };
        double[] low = { 9, 10, 11, 9 };
        double[] close = { 9.5, 11, 12, 10 };
        // TR1 = max(2 ; 2,5 ; 0,5) = 2,5 ; TR2 = 2 ; TR3 = max(2 ; 1 ; 3) = 3
        double[] atr = ResearchFeatures.atr(high, low, close, 2);
        assertTrue(Double.isNaN(atr[1]));
        assertEquals(2.25, atr[2], 1e-15);                              // (2,5 + 2) / 2
        assertEquals(2.625, atr[3], 1e-15);                             // (2,25 x 1 + 3) / 2
    }

    @Test
    void drawdownAndDistanceToTheAverage() {
        double[] close = { 10, 20, 15 };
        assertArrayEquals(new double[] { Double.NaN, 0.0, -0.25 }, ResearchFeatures.drawdown(close, 2), 1e-15);
        assertArrayEquals(new double[] { 0.25 }, ResearchFeatures.distance(new double[] { 12.5 },
                new double[] { 10 }), 1e-15);
    }

    @Test
    void weightsAreTheAverageUniquenessOfEachTrade() {
        // A : seances 0 a 3 ; B : 2 a 5 ; C : 7 seule. Ouverts : 1, 1, 2, 2, 1, 1, 0, 1
        List<int[]> trades = List.of(new int[] { 0, 3 }, new int[] { 2, 5 }, new int[] { 7, 7 });
        double[] w = ExampleWeights.averageUniqueness(10, trades, trades);
        assertEquals(0.75, w[0], 1e-15);                                // (1 + 1 + 1/2 + 1/2) / 4
        assertEquals(0.75, w[1], 1e-15);                                // (1/2 + 1/2 + 1 + 1) / 4
        assertEquals(1.0, w[2], 1e-15);
        // un trade exclu du jeu de donnees compte quand meme pour le chevauchement
        double[] onlyA = ExampleWeights.averageUniqueness(10, trades, List.of(new int[] { 0, 3 }));
        assertEquals(0.75, onlyA[0], 1e-15);
    }
}
