package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.research.ResearchYahooComparisonService.Comparison;
import tn.esprit.marketsim.analysis.research.ResearchYahooComparisonService.Row;

/** Comparaison des sources de prix (calcul pur) : series inventees, ni base ni reseau. */
class ResearchYahooComparisonTest {

    /** n jours ouvres a partir de {@code start}, cloture deterministe decalee de {@code offset} seances. */
    private static PriceSeries series(LocalDate start, int n, int offset) {
        List<LocalDate> dates = new ArrayList<>();
        List<Double> closes = new ArrayList<>();
        LocalDate d = start;
        for (int i = 0; i < n; i++) {
            while (d.getDayOfWeek().getValue() > 5) {
                d = d.plusDays(1);
            }
            int k = i + offset;
            dates.add(d);
            closes.add(100 + 0.04 * k + 8 * Math.sin(k / 14.0) + 2 * Math.sin(k / 3.0));
            d = d.plusDays(1);
        }
        return PriceSeries.of("TEST", "test", dates, closes);
    }

    @Test
    void identicalPricesGiveIdenticalBacktests() {
        PriceSeries a = series(LocalDate.of(2016, 1, 4), 700, 0);
        Comparison c = ResearchYahooComparisonService.compare(a, a, null, List.of(StrategyType.values()));

        assertEquals(0.0, c.gaps().median());
        assertEquals(0.0, c.gaps().max());
        assertEquals(700, c.gaps().commonDates());
        assertFalse(c.lastYahooDayExcluded());
        for (Row r : c.rows()) {
            assertEquals(0.0, r.returnGap(), r.type().name());
            assertEquals(0.0, r.sharpeGap(), r.type().name());
            assertEquals(0, r.tradeGap());
            assertEquals(r.tiingo().trades(), r.sameTrades(), r.type().name());
            assertEquals(0, r.tiingoOnlyTrades() + r.yahooOnlyTrades());
        }
    }

    @Test
    void bothSeriesAreCutToTheirCommonDatesAndTheCacheDayIsExcluded() {
        // Tiingo commence 100 seances plus tot ; Yahoo finit le jour de son telechargement
        PriceSeries tiingo = series(LocalDate.of(2016, 1, 4), 800, 0);
        PriceSeries yahoo = new PriceSeries(tiingo.symbol(), "YAHOO",
                java.util.Arrays.copyOfRange(tiingo.dates(), 100, 800),
                java.util.Arrays.copyOfRange(tiingo.closes(), 100, 800), null);
        LocalDate fetchedDay = yahoo.dates()[yahoo.dates().length - 1];

        Comparison c = ResearchYahooComparisonService.compare(tiingo, yahoo, fetchedDay,
                List.of(StrategyType.SMA_CROSS));

        assertTrue(c.lastYahooDayExcluded());
        assertEquals(tiingo.dates()[100], c.from());
        assertEquals(tiingo.dates()[798], c.to(), "derniere seance Yahoo ecartee");
        assertEquals(699, c.tiingoSessions());
        assertEquals(699, c.yahooSessions());
        // meme fenetre et meme chauffe : resultats identiques
        assertEquals(0.0, c.rows().get(0).returnGap());
    }

    @Test
    void priceGapsAreMeasuredOnCommonDates() {
        PriceSeries a = series(LocalDate.of(2016, 1, 4), 300, 0);
        double[] shifted = a.closes().clone();
        shifted[150] = shifted[150] * 1.02;                               // 2 % d'ecart un jour
        PriceSeries b = new PriceSeries("TEST", "YAHOO", a.dates(), shifted, null);

        ResearchYahooComparisonService.PriceGaps g = ResearchYahooComparisonService.gaps(a, b);

        assertEquals(300, g.commonDates());
        assertEquals(1, g.over1Percent());
        assertEquals(a.dates()[150], g.maxDate());
        assertEquals(0.02 / 1.02, g.max(), 1e-12);
        assertEquals(0.0, g.median());
    }
}
