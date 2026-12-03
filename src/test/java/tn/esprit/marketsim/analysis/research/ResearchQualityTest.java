package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import tn.esprit.marketsim.analysis.research.ResearchQuality.Capped;
import tn.esprit.marketsim.analysis.research.ResearchQuality.ExtremeMove;
import tn.esprit.marketsim.analysis.research.ResearchQuality.FrozenRun;
import tn.esprit.marketsim.analysis.research.ResearchQuality.Gaps;

/** Controles de qualite (fonctions pures), sur des series inventees. */
class ResearchQualityTest {

    private static LocalDate d(String text) {
        return LocalDate.parse(text);
    }

    /** Barre : cloture brute et cloture ajustee donnees. */
    static ResearchBar bar(String date, double close, double adjClose) {
        ResearchBar b = new ResearchBar();
        b.setDate(d(date));
        b.setOpen(close);
        b.setHigh(close);
        b.setLow(close);
        b.setClose(close);
        b.setVolume(1000.0);
        b.setAdjOpen(adjClose);
        b.setAdjHigh(adjClose);
        b.setAdjLow(adjClose);
        b.setAdjClose(adjClose);
        b.setAdjVolume(1000.0);
        b.setDividendCash(0.0);
        b.setSplitFactor(1.0);
        return b;
    }

    /** Serie dont la cloture ajustee suit les valeurs donnees, un jour apres l'autre a partir du 01/03/2021. */
    private static List<ResearchBar> series(double... adjCloses) {
        List<ResearchBar> bars = new ArrayList<>();
        for (int i = 0; i < adjCloses.length; i++) {
            bars.add(bar(d("2021-03-01").plusDays(i).toString(), 10 + i, adjCloses[i]));
        }
        return bars;
    }

    // ----- calendrier -----

    /** Calendrier de reference : du lundi 04/01/2021 au vendredi 15/01/2021, jours ouvres. */
    private static final List<LocalDate> REFERENCE = List.of(d("2021-01-04"), d("2021-01-05"), d("2021-01-06"),
            d("2021-01-07"), d("2021-01-08"), d("2021-01-11"), d("2021-01-12"), d("2021-01-13"), d("2021-01-14"),
            d("2021-01-15"));

    @Test
    void missingDaysAreTheReferenceDaysAbsentDuringTheLifeOfTheInstrument() {
        // l'instrument commence le 06/01 (les 04 et 05 ne manquent pas) et finit le 14/01 (le 15 non plus)
        List<LocalDate> dates = List.of(d("2021-01-06"), d("2021-01-07"), d("2021-01-11"), d("2021-01-12"),
                d("2021-01-14"));
        assertEquals(List.of(d("2021-01-08"), d("2021-01-13")), ResearchQuality.missingAgainst(dates, REFERENCE));
        assertEquals(List.of(), ResearchQuality.missingAgainst(List.of(), REFERENCE));
    }

    @Test
    void extraDaysAreDatesAbsentFromTheReference() {
        List<LocalDate> dates = List.of(d("2021-01-04"), d("2021-01-09"), d("2021-01-11"), d("2021-01-20"));
        // le samedi 09/01 est en trop ; le 20/01, apres la fin de la reference, n'est pas juge
        assertEquals(List.of(d("2021-01-09")), ResearchQuality.extraAgainst(dates, REFERENCE));
        assertEquals(List.of(), ResearchQuality.extraAgainst(dates, List.of()));
    }

    @Test
    void cryptoMissingDaysCountEveryCalendarDay() {
        List<LocalDate> dates = List.of(d("2021-02-26"), d("2021-02-27"), d("2021-03-02"), d("2021-03-03"));
        assertEquals(List.of(d("2021-02-28"), d("2021-03-01")), ResearchQuality.missingCalendarDays(dates));
        assertEquals(List.of(), ResearchQuality.missingCalendarDays(List.of()));
    }

    // ----- variations extremes -----

    @Test
    void equityMovesBeyond25PercentAreReported() {
        // +30 %, puis -26,92 %, puis exactement +25 % (non signale : strictement au-dela), puis +20 %
        List<ResearchBar> bars = series(100, 130, 95, 118.75, 142.5);
        List<ExtremeMove> moves = ResearchQuality.extremeMoves(bars, ResearchQuality.EQUITY_EXTREME);
        assertEquals(List.of(d("2021-03-02"), d("2021-03-03")), moves.stream().map(ExtremeMove::date).toList());
        ExtremeMove up = moves.get(0);
        assertEquals(d("2021-03-01"), up.previousDate());
        assertEquals(100.0, up.previousAdjClose());
        assertEquals(130.0, up.adjClose());
        assertEquals(0.3, up.change(), 1e-12);
        assertEquals(95.0 / 130 - 1, moves.get(1).change(), 1e-12);
    }

    @Test
    void cryptoUsesA40PercentThreshold() {
        List<ResearchBar> bars = series(100, 135, 74);                   // +35 % (non), -45,2 % (oui)
        List<ExtremeMove> moves = ResearchQuality.extremeMoves(bars, ResearchQuality.CRYPTO_EXTREME);
        assertEquals(1, moves.size());
        assertEquals(d("2021-03-03"), moves.get(0).date());
        assertEquals(2, ResearchQuality.extremeMoves(bars, ResearchQuality.EQUITY_EXTREME).size());
    }

    // ----- sauts cloture -> ouverture du lendemain (7 jours sur 7) -----

    /** Barre dont l'ouverture et la cloture ajustees sont donnees. */
    private static ResearchBar openClose(String date, double adjOpen, double adjClose) {
        ResearchBar b = bar(date, adjClose, adjClose);
        b.setAdjOpen(adjOpen);
        return b;
    }

    @Test
    void jumpsBetweenACloseAndTheNextOpenBeyond5PercentAreReported() {
        List<ResearchBar> bars = List.of(
                openClose("2017-12-05", 100, 100),
                openClose("2017-12-06", 100.5, 110),                    // +0,5 % : normal
                openClose("2017-12-07", 121, 120),                      // +10 % depuis 110 : saut
                openClose("2017-12-08", 115.2, 116),                    // -4 % : normal
                openClose("2017-12-09", 108, 108));                     // -6,9 % depuis 116 : saut
        List<ResearchQuality.OpenJump> jumps = ResearchQuality.openJumps(bars, ResearchQuality.OPEN_JUMP_THRESHOLD);

        assertEquals(List.of(d("2017-12-07"), d("2017-12-09")),
                jumps.stream().map(ResearchQuality.OpenJump::date).toList());
        ResearchQuality.OpenJump up = jumps.get(0);
        assertEquals(d("2017-12-06"), up.previousDate());
        assertEquals(110.0, up.previousClose());
        assertEquals(121.0, up.open());
        assertEquals(0.1, up.change(), 1e-12);
        assertEquals(108.0 / 116 - 1, jumps.get(1).change(), 1e-12);
    }

    @Test
    void onlyConsecutiveCalendarDaysAreCompared() {
        // le 02/01 manque : 01/01 -> 03/01 n'est pas compare (le trou est signale par les jours manquants)
        List<ResearchBar> bars = List.of(openClose("2015-01-01", 100, 100), openClose("2015-01-03", 150, 150));
        assertEquals(List.of(), ResearchQuality.openJumps(bars, ResearchQuality.OPEN_JUMP_THRESHOLD));
        assertEquals(List.of(), ResearchQuality.openJumps(List.of(), ResearchQuality.OPEN_JUMP_THRESHOLD));
    }

    // ----- prix figes -----

    @Test
    void runsOfThreeIdenticalClosesAreReported() {
        double[] closes = { 10, 10, 10, 11, 11, 12, 12, 12, 12, 13 };
        List<ResearchBar> bars = new ArrayList<>();
        for (int i = 0; i < closes.length; i++) {
            bars.add(bar(d("2021-03-01").plusDays(i).toString(), closes[i], closes[i]));
        }
        List<FrozenRun> runs = ResearchQuality.frozenRuns(bars, ResearchQuality.FROZEN_MIN_BARS);
        assertEquals(List.of(new FrozenRun(d("2021-03-01"), d("2021-03-03"), 3, 10.0),
                new FrozenRun(d("2021-03-06"), d("2021-03-09"), 4, 12.0)), runs);
    }

    @Test
    void aRunAtTheEndOfTheSeriesIsReported() {
        List<ResearchBar> bars = List.of(bar("2021-03-01", 9, 9), bar("2021-03-02", 10, 10),
                bar("2021-03-03", 10, 10), bar("2021-03-04", 10, 10));
        assertEquals(1, ResearchQuality.frozenRuns(bars, 3).size());
        assertEquals(List.of(), ResearchQuality.frozenRuns(List.of(), 3));
    }

    // ----- volumes et evenements -----

    @Test
    void zeroAndMissingVolumesDividendsAndSplitsAreListed() {
        List<ResearchBar> bars = series(100, 101, 102, 103);
        bars.get(1).setVolume(0.0);
        bars.get(2).setVolume(null);
        bars.get(2).setDividendCash(0.82);
        bars.get(3).setSplitFactor(4.0);

        assertEquals(List.of(d("2021-03-02")), ResearchQuality.zeroVolumeDays(bars));
        assertEquals(1, ResearchQuality.missingVolumeCount(bars));
        assertEquals(List.of(new ResearchQuality.Dividend(d("2021-03-03"), 0.82)), ResearchQuality.dividends(bars));
        assertEquals(List.of(new ResearchQuality.Split(d("2021-03-04"), 4.0)), ResearchQuality.splits(bars));
    }

    // ----- controle croise -----

    @Test
    void gapsAreMeasuredOnCommonDatesOnly() {
        List<ResearchBar> ours = List.of(bar("2021-03-01", 1, 100), bar("2021-03-02", 1, 200),
                bar("2021-03-03", 1, 300), bar("2021-03-05", 1, 400));
        LocalDate[] otherDates = { d("2021-02-26"), d("2021-03-01"), d("2021-03-02"), d("2021-03-03"),
                d("2021-03-04") };
        double[] otherCloses = { 50, 101, 190, 300, 350 };

        Gaps g = ResearchQuality.gaps(ours, otherDates, otherCloses);

        assertEquals(3, g.commonDates());
        assertEquals(1.0 / 101, g.median(), 1e-12);                     // ecarts : 0,0099 ; 0,0526 ; 0
        assertEquals(10.0 / 190, g.max(), 1e-12);
        assertEquals(d("2021-03-02"), g.maxDate());
        assertEquals(0.0, g.last(), 1e-12);
        assertEquals(d("2021-03-03"), g.lastDate());
    }

    @Test
    void withoutCommonDateThereIsNoGap() {
        Gaps g = ResearchQuality.gaps(List.of(bar("2021-03-01", 1, 100)), new LocalDate[] { d("2020-01-01") },
                new double[] { 100 });
        assertEquals(0, g.commonDates());
        assertNull(g.median());
        assertNull(g.max());
    }

    @Test
    void medianOfAnEvenCountIsTheMeanOfTheTwoMiddleValues() {
        assertEquals(2.5, ResearchQuality.median(List.of(4.0, 1.0, 3.0, 2.0)));
        assertEquals(3.0, ResearchQuality.median(List.of(5.0, 3.0, 1.0)));
        assertNull(ResearchQuality.median(List.of()));
    }

    @Test
    void longListsAreCappedButTheTotalIsExact() {
        List<LocalDate> many = new ArrayList<>();
        for (int i = 0; i < ResearchQuality.MAX_LISTED + 7; i++) {
            many.add(d("2000-01-01").plusDays(i));
        }
        Capped<LocalDate> capped = Capped.of(many);
        assertEquals(ResearchQuality.MAX_LISTED + 7, capped.total());
        assertEquals(ResearchQuality.MAX_LISTED, capped.items().size());
        assertTrue(capped.truncated());
        assertFalse(Capped.of(List.of(d("2000-01-01"))).truncated());
    }
}
