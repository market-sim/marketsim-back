package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;

/** Periode effective d'un telechargement : debut minimal, jour en cours exclu, fuseaux. */
class ResearchPeriodTest {

    /** 2 decembre 2026 a 15 h UTC : 10 h a New York, meme jour partout. */
    private static final Instant AFTERNOON_UTC = Instant.parse("2026-12-02T15:00:00Z");
    /** 2 decembre 2026 a 3 h UTC : encore le 1er decembre (22 h) a New York. */
    private static final Instant NIGHT_UTC = Instant.parse("2026-12-02T03:00:00Z");

    private static LocalDate d(String text) {
        return LocalDate.parse(text);
    }

    @Test
    void withoutDatesThePeriodGoesFrom2000ToYesterday() {
        ResearchPeriod p = ResearchPeriod.resolve(ProviderRoute.EQUITY, null, null, AFTERNOON_UTC);
        assertEquals(d("2000-01-03"), p.start());
        assertEquals(d("2026-12-01"), p.end());
    }

    @Test
    void startIsTheLatestOfTheRequestedDateAnd2000_01_03() {
        assertEquals(d("2000-01-03"),
                ResearchPeriod.resolve(ProviderRoute.EQUITY, d("1995-06-01"), null, AFTERNOON_UTC).start());
        assertEquals(d("2000-01-03"),
                ResearchPeriod.resolve(ProviderRoute.EQUITY, d("2000-01-02"), null, AFTERNOON_UTC).start());
        assertEquals(d("2000-01-03"),
                ResearchPeriod.resolve(ProviderRoute.EQUITY, d("2000-01-03"), null, AFTERNOON_UTC).start());
        assertEquals(d("2010-05-04"),
                ResearchPeriod.resolve(ProviderRoute.EQUITY, d("2010-05-04"), null, AFTERNOON_UTC).start());
    }

    @Test
    void endNeverReachesTheCurrentDay() {
        // fin demandee aujourd'hui ou plus tard : ramenee a la veille
        assertEquals(d("2026-12-01"),
                ResearchPeriod.resolve(ProviderRoute.EQUITY, null, d("2026-12-02"), AFTERNOON_UTC).end());
        assertEquals(d("2026-12-01"),
                ResearchPeriod.resolve(ProviderRoute.CRYPTO, null, d("2030-01-01"), AFTERNOON_UTC).end());
        // fin passee : gardee
        assertEquals(d("2020-09-04"),
                ResearchPeriod.resolve(ProviderRoute.EQUITY, null, d("2020-09-04"), AFTERNOON_UTC).end());
    }

    @Test
    void currentDayIsCountedInNewYorkForEquitiesAndInUtcForCrypto() {
        // a 3 h UTC le 2 decembre, il est 22 h le 1er a New York : la seance du 1er n'est pas finie de publier
        assertEquals(d("2026-11-30"), ResearchPeriod.lastCompleteDay(ProviderRoute.EQUITY, NIGHT_UTC));
        assertEquals(d("2026-12-01"), ResearchPeriod.lastCompleteDay(ProviderRoute.CRYPTO, NIGHT_UTC));
        assertEquals(d("2026-11-30"), ResearchPeriod.resolve(ProviderRoute.EQUITY, null, null, NIGHT_UTC).end());
        assertEquals(d("2026-12-01"), ResearchPeriod.resolve(ProviderRoute.CRYPTO, null, null, NIGHT_UTC).end());
    }

    @Test
    void startAfterEndIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ResearchPeriod.resolve(ProviderRoute.EQUITY, d("2021-01-05"), d("2021-01-04"), AFTERNOON_UTC));
        assertTrue(e.getMessage().contains("2021-01-05"), e.getMessage());
    }

    @Test
    void aPeriodWithoutCompleteDayIsRefused() {
        // seulement le jour en cours
        IllegalArgumentException today = assertThrows(IllegalArgumentException.class,
                () -> ResearchPeriod.resolve(ProviderRoute.CRYPTO, d("2026-12-02"), null, AFTERNOON_UTC));
        assertTrue(today.getMessage().contains("incomplète"), today.getMessage());
        // entierement avant 2000-01-03
        assertThrows(IllegalArgumentException.class,
                () -> ResearchPeriod.resolve(ProviderRoute.EQUITY, d("1990-01-01"), d("1999-12-31"), AFTERNOON_UTC));
    }

    @Test
    void aMinimumStartDateMovesTheStartLater() {
        LocalDate min = d("2015-01-01");
        assertEquals(min, ResearchPeriod.resolve(ProviderRoute.CRYPTO, min, null, null, AFTERNOON_UTC).start());
        assertEquals(min,
                ResearchPeriod.resolve(ProviderRoute.CRYPTO, min, d("2012-01-01"), null, AFTERNOON_UTC).start());
        assertEquals(d("2018-06-01"),
                ResearchPeriod.resolve(ProviderRoute.CRYPTO, min, d("2018-06-01"), null, AFTERNOON_UTC).start());
        // une date minimale avant 2000-01-03 ne recule pas le debut
        assertEquals(d("2000-01-03"),
                ResearchPeriod.resolve(ProviderRoute.EQUITY, d("1995-01-01"), null, null, AFTERNOON_UTC).start());
        // periode entierement avant la date minimale : refusee, avec la date dans le message
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> ResearchPeriod.resolve(
                ProviderRoute.CRYPTO, min, d("2012-01-01"), d("2014-12-31"), AFTERNOON_UTC));
        assertTrue(e.getMessage().contains("2015-01-01"), e.getMessage());
    }

    @Test
    void containsIncludesBothEnds() {
        ResearchPeriod p = ResearchPeriod.resolve(ProviderRoute.EQUITY, d("2020-08-26"), d("2020-09-01"),
                AFTERNOON_UTC);
        assertTrue(p.contains(d("2020-08-26")));
        assertTrue(p.contains(d("2020-09-01")));
        assertFalse(p.contains(d("2020-08-25")));
        assertFalse(p.contains(d("2020-09-02")));
        assertFalse(p.contains(null));
    }
}
