package tn.esprit.marketsim.analysis.research.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** Ecart des variables entre deux sources de prix : cas construits a la main. */
class FeatureSourceGapTest {

    private static final LocalDate D = LocalDate.of(2024, 1, 1);

    private static LocalDate[] dates(int... offsets) {
        LocalDate[] d = new LocalDate[offsets.length];
        for (int i = 0; i < offsets.length; i++) {
            d[i] = D.plusDays(offsets[i]);
        }
        return d;
    }

    @Test
    void identicalSeriesHaveNoGap() {
        LocalDate[] d = dates(0, 1, 2, 3);
        Map<String, double[]> f = Map.of("x", new double[] {1, 2, 3, 4});
        FeatureSourceGap.Gap g = FeatureSourceGap.gaps(d, f, d, f, List.of("x"), D, D.plusDays(3)).get(0);
        assertEquals(4, g.compared());
        assertEquals(0.0, g.median());
        assertEquals(0.0, g.max());
        assertEquals(0.0, g.medianOverStd());
    }

    @Test
    void onlyCommonFiniteDatesInsideTheWindowAreCompared() {
        LocalDate[] tiingo = dates(0, 1, 2, 3, 4, 5);
        LocalDate[] yahoo = dates(1, 2, 3, 5, 6);                     // jours 0 et 4 absents chez Yahoo
        Map<String, double[]> a = Map.of("x", new double[] {9, 1.0, 2.0, Double.NaN, 9, 4.0});
        Map<String, double[]> b = Map.of("x", new double[] {1.1, 2.5, 3.0, 4.2, 9});
        // fenetre du jour 1 au jour 5 : jours communs 1, 2, 3, 5 ; le jour 3 est NaN chez Tiingo
        FeatureSourceGap.Gap g = FeatureSourceGap.gaps(tiingo, a, yahoo, b, List.of("x"), D.plusDays(1),
                D.plusDays(5)).get(0);
        assertEquals(3, g.compared());
        assertEquals(0.2, g.median(), 1e-12);                          // ecarts 0.1, 0.5, 0.2
        assertEquals(0.5, g.max(), 1e-12);
        assertEquals(D.plusDays(2), g.maxDate());
        assertEquals(0.5, g.p95(), 1e-12);
        assertEquals(1.5275252316519468, g.tiingoStd(), 1e-12);        // ecart-type de 1, 2, 4

        FeatureSourceGap.Gap none = FeatureSourceGap.gaps(tiingo, a, yahoo, b, List.of("x"), D.plusDays(10),
                D.plusDays(20)).get(0);
        assertEquals(0, none.compared());
        assertNull(none.median());
    }

    @Test
    void percentileUsesTheNearestRank() {
        double[] sorted = new double[20];
        for (int i = 0; i < 20; i++) {
            sorted[i] = i + 1;
        }
        assertEquals(19.0, FeatureSourceGap.nearestRank(sorted, 0.95));
        assertEquals(10.5, FeatureSourceGap.median(sorted));
    }
}
