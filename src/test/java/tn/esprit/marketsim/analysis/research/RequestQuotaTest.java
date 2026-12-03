package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** Limiteur des appels : espacement, heure glissante, jour et mois (heure de New York), refus immediat. */
class RequestQuotaTest {

    private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    private TestClock clock;
    /** Attentes demandees ; chaque attente fait avancer l'horloge. */
    private List<Duration> sleeps;

    @BeforeEach
    void setUp() {
        clock = new TestClock("2026-12-02T15:00:00Z");
        sleeps = new ArrayList<>();
    }

    private RequestQuota quota(int perHour, int perDay, int symbolsPerMonth) {
        RequestQuota.Limits limits = new RequestQuota.Limits("Test (compte gratuit)", Duration.ofSeconds(1),
                perHour, perDay, symbolsPerMonth, NEW_YORK);
        return new RequestQuota(limits, clock, d -> {
            sleeps.add(d);
            clock.advance(d);
        });
    }

    @Test
    void consecutiveCallsAreSpacedByOneSecond() throws Exception {
        RequestQuota q = quota(50, 1000, 500);
        q.acquire("SPY");
        q.acquire("SPY");                                                // tout de suite apres : attend 1 s
        clock.advance(Duration.ofMillis(300));
        q.acquire("SPY");                                                // 300 ms apres : attend 700 ms
        clock.advance(Duration.ofSeconds(5));
        q.acquire("SPY");                                                // bien apres : n'attend pas
        assertEquals(List.of(Duration.ofSeconds(1), Duration.ofMillis(700)), sleeps);
    }

    @Test
    void theFiftyFirstCallOfTheHourIsRefusedWithoutWaiting() throws Exception {
        RequestQuota q = quota(50, 1000, 500);
        for (int i = 0; i < 50; i++) {
            q.acquire("SPY");
            clock.advance(Duration.ofSeconds(10));
        }
        assertEquals(50, q.usedLastHour());
        int sleepsBefore = sleeps.size();

        QuotaExceededException e = assertThrows(QuotaExceededException.class, () -> q.acquire("SPY"));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.status());
        assertTrue(e.getMessage().contains("50 requêtes par heure"), e.getMessage());
        // le premier appel (15:00:00) sort de l'heure glissante a 16:00:00
        assertEquals(java.time.Instant.parse("2026-12-02T16:00:00Z"), e.retryAt());
        // le premier appel (il y a 500 s) se libere dans 3 600 - 500 = 3 100 s, soit 52 min (arrondi au-dessus)
        assertTrue(e.getMessage().contains("Réessayez dans 52 min"), e.getMessage());
        assertEquals(sleepsBefore, sleeps.size(), "un refus n'attend pas");
        assertEquals(50, q.usedLastHour(), "un refus n'est pas compte");
        assertEquals(50, q.usedToday());
    }

    @Test
    void aCallLeavesTheHourAfterExactlyOneHour() throws Exception {
        RequestQuota q = quota(2, 1000, 500);
        q.acquire("SPY");                                                // t = 0
        clock.advance(Duration.ofMinutes(10));
        q.acquire("SPY");                                                // t = 10 min
        clock.advance(Duration.ofMinutes(49));                           // t = 59 min : toujours 2 dans l'heure
        assertThrows(ResearchSourceException.class, () -> q.acquire("SPY"));
        clock.advance(Duration.ofMinutes(1));                            // t = 60 min : le premier sort
        assertDoesNotThrow(() -> q.acquire("SPY"));
        assertEquals(2, q.usedLastHour());
    }

    @Test
    void theDailyCounterRestartsAtMidnightInNewYork() throws Exception {
        clock = new TestClock("2026-12-02T04:58:00Z");                    // 23 h 58 le 1er decembre a New York
        RequestQuota q = quota(1000, 3, 500);
        for (int i = 0; i < 3; i++) {
            q.acquire("SPY");
        }
        QuotaExceededException e = assertThrows(QuotaExceededException.class, () -> q.acquire("SPY"));
        assertTrue(e.getMessage().contains("3 requêtes par jour"), e.getMessage());
        assertTrue(e.getMessage().contains("America/New_York"), e.getMessage());
        // minuit a New York = 5 h UTC en decembre
        assertEquals(java.time.Instant.parse("2026-12-02T05:00:00Z"), e.retryAt());

        clock.now = java.time.Instant.parse("2026-12-02T04:59:59Z");    // minuit UTC passe, pas a New York
        assertThrows(ResearchSourceException.class, () -> q.acquire("SPY"));
        clock.now = java.time.Instant.parse("2026-12-02T05:00:00Z");    // minuit a New York
        assertDoesNotThrow(() -> q.acquire("SPY"));
        assertEquals(1, q.usedToday());
    }

    @Test
    void distinctSymbolsOfTheMonthAreLimited() throws Exception {
        clock = new TestClock("2026-12-31T12:00:00Z");
        RequestQuota q = quota(1000, 1000, 2);
        q.acquire("SPY");
        q.acquire("btcusd");
        q.acquire("spy");                                                // deja vu ce mois-ci (majuscules ignorees)
        assertEquals(2, q.symbolsThisMonth());
        QuotaExceededException e = assertThrows(QuotaExceededException.class, () -> q.acquire("QQQ"));
        assertTrue(e.getMessage().contains("2 symboles différents par mois"), e.getMessage());
        assertEquals(java.time.Instant.parse("2027-01-01T05:00:00Z"), e.retryAt());

        clock.now = java.time.Instant.parse("2027-01-01T05:00:00Z");    // 1er janvier, minuit a New York
        assertDoesNotThrow(() -> q.acquire("QQQ"));
        assertEquals(1, q.symbolsThisMonth());
    }

    @Test
    void waitingTimeIsRoundedUpToTheMinute() {
        assertEquals("1 min", RequestQuota.minutes(Duration.ZERO));
        assertEquals("1 min", RequestQuota.minutes(Duration.ofSeconds(1)));
        assertEquals("1 min", RequestQuota.minutes(Duration.ofSeconds(60)));
        assertEquals("2 min", RequestQuota.minutes(Duration.ofSeconds(61)));
        assertEquals("2 min", RequestQuota.minutes(Duration.ofMillis(60_001)));
        assertEquals("60 min", RequestQuota.minutes(Duration.ofHours(1)));
    }
}
