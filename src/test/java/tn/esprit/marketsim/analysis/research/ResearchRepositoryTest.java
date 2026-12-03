package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * Tables de recherche sur la vraie base MySQL (le projet n'a pas de base en memoire) : unicite
 * (instrument, date), requetes des depots, pleine precision des prix.
 *
 * <p>Chaque test tourne dans une transaction annulee a la fin et cree ses propres instruments, au symbole
 * aleatoire : rien n'est suppose sur le contenu de la base, et rien n'y reste. {@code ddl-auto=update} est
 * force ici pour qu'un reglage par defaut des tests ne puisse jamais recreer ou vider les tables.
 * MySQL doit etre demarre.
 */
@DataJpaTest(showSql = false, properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ResearchRepositoryTest {

    @Autowired
    private ResearchInstrumentRepository instruments;

    @Autowired
    private ResearchBarRepository bars;

    @Autowired
    private TestEntityManager em;

    /** Instrument de test au symbole aleatoire, enregistre dans la transaction du test. */
    private ResearchInstrument newInstrument() {
        String symbol = "TEST-" + UUID.randomUUID().toString().substring(0, 8);
        return instruments.saveAndFlush(ResearchInstrument.of(symbol, "Instrument de test", ResearchCategory.ETF,
                ResearchProvider.TIINGO, symbol, ProviderRoute.EQUITY, TradingCalendar.TRADING_DAYS, true,
                "Test", null));
    }

    /** Barre valide d'un instrument a une date, cloture donnee. */
    private static ResearchBar bar(ResearchInstrument instrument, LocalDate date, double close) {
        ResearchBar b = new ResearchBar();
        b.setInstrument(instrument);
        b.setDate(date);
        b.setOpen(close);
        b.setHigh(close + 1);
        b.setLow(close - 1);
        b.setClose(close);
        b.setVolume(1000.0);
        b.setAdjOpen(close / 2);
        b.setAdjHigh((close + 1) / 2);
        b.setAdjLow((close - 1) / 2);
        b.setAdjClose(close / 2);
        b.setAdjVolume(2000.0);
        b.setDividendCash(0.0);
        b.setSplitFactor(1.0);
        b.setSource(ResearchProvider.TIINGO);
        b.setImportedAt(LocalDateTime.of(2026, 12, 2, 10, 0));
        return b;
    }

    private static List<LocalDate> dates(List<ResearchBar> list) {
        return list.stream().map(ResearchBar::getDate).toList();
    }

    // ----- unicite -----

    @Test
    void secondBarForSameInstrumentAndDateIsRejected() {
        ResearchInstrument spy = newInstrument();
        LocalDate day = LocalDate.of(2020, 1, 2);
        bars.saveAndFlush(bar(spy, day, 100));
        assertThrows(DataIntegrityViolationException.class, () -> bars.saveAndFlush(bar(spy, day, 101)));
    }

    @Test
    void sameDateIsAllowedForAnotherInstrument() {
        ResearchInstrument first = newInstrument();
        ResearchInstrument second = newInstrument();
        LocalDate day = LocalDate.of(2020, 1, 2);
        bars.saveAndFlush(bar(first, day, 100));
        bars.saveAndFlush(bar(second, day, 50));
        assertEquals(1, bars.countByInstrument(first));
        assertEquals(1, bars.countByInstrument(second));
    }

    @Test
    void secondInstrumentWithSameSymbolIsRejected() {
        ResearchInstrument existing = newInstrument();
        ResearchInstrument copy = ResearchInstrument.of(existing.getSymbol(), "Copie", ResearchCategory.ETF,
                ResearchProvider.TIINGO, existing.getSymbol(), ProviderRoute.EQUITY, TradingCalendar.TRADING_DAYS,
                true, "Test", null);
        assertThrows(DataIntegrityViolationException.class, () -> instruments.saveAndFlush(copy));
    }

    // ----- requetes -----

    @Test
    void barsOfAPeriodAreSortedByDateWithBothEndsIncluded() {
        ResearchInstrument instrument = newInstrument();
        ResearchInstrument other = newInstrument();
        // enregistrees dans le desordre, dont deux hors periode
        for (LocalDate d : List.of(LocalDate.of(2020, 1, 6), LocalDate.of(2020, 1, 2), LocalDate.of(2020, 1, 7),
                LocalDate.of(2020, 1, 3), LocalDate.of(2019, 12, 31))) {
            bars.save(bar(instrument, d, 100));
        }
        bars.save(bar(other, LocalDate.of(2020, 1, 3), 50));             // autre instrument, meme periode
        bars.flush();
        em.clear();

        List<ResearchBar> found = bars.findByInstrumentAndDateBetweenOrderByDateAsc(instrument,
                LocalDate.of(2020, 1, 2), LocalDate.of(2020, 1, 6));
        assertEquals(List.of(LocalDate.of(2020, 1, 2), LocalDate.of(2020, 1, 3), LocalDate.of(2020, 1, 6)),
                dates(found));
    }

    @Test
    void lastDateAndCountOfAnInstrument() {
        ResearchInstrument instrument = newInstrument();
        assertEquals(Optional.empty(), bars.findLastDate(instrument));
        assertEquals(0, bars.countByInstrument(instrument));

        bars.save(bar(instrument, LocalDate.of(2021, 3, 1), 100));
        bars.save(bar(instrument, LocalDate.of(2021, 3, 3), 101));
        bars.save(bar(instrument, LocalDate.of(2021, 3, 2), 102));
        bars.save(bar(newInstrument(), LocalDate.of(2024, 1, 2), 50));   // plus recente, mais d'un autre instrument
        bars.flush();

        assertEquals(Optional.of(LocalDate.of(2021, 3, 3)), bars.findLastDate(instrument));
        assertEquals(3, bars.countByInstrument(instrument));
    }

    @Test
    void activeInstrumentsAreSortedBySymbolAndFoundBySymbol() {
        ResearchInstrument active = newInstrument();
        ResearchInstrument inactive = newInstrument();
        inactive.setActive(false);
        instruments.saveAndFlush(inactive);

        List<String> activeSymbols = instruments.findByActiveTrueOrderBySymbolAsc().stream()
                .map(ResearchInstrument::getSymbol).toList();
        assertEquals(true, activeSymbols.contains(active.getSymbol()));
        assertEquals(false, activeSymbols.contains(inactive.getSymbol()));
        assertEquals(activeSymbols.stream().sorted().toList(), activeSymbols);
        assertEquals(active.getId(), instruments.findBySymbol(active.getSymbol()).orElseThrow().getId());
        assertEquals(true, instruments.existsBySymbol(inactive.getSymbol()));
    }

    @Test
    void instrumentFieldsAreReadBackAsSaved() {
        String symbol = "TEST/" + UUID.randomUUID().toString().substring(0, 8);
        ResearchInstrument saved = ResearchInstrument.of(symbol, "Crypto de test", ResearchCategory.CRYPTO,
                ResearchProvider.TIINGO, "testusd", ProviderRoute.CRYPTO, TradingCalendar.ALL_DAYS, false,
                "Test face au dollar", symbol);
        saved.setFirstDate(LocalDate.of(2014, 1, 1));
        saved.setLastDate(LocalDate.of(2026, 12, 1));
        Long id = instruments.saveAndFlush(saved).getId();
        em.clear();

        ResearchInstrument read = instruments.findById(id).orElseThrow();
        assertEquals(symbol, read.getSymbol());
        assertEquals("Crypto de test", read.getName());
        assertEquals(ResearchCategory.CRYPTO, read.getCategory());
        assertEquals(ResearchProvider.TIINGO, read.getProvider());
        assertEquals("testusd", read.getProviderTicker());
        assertEquals(ProviderRoute.CRYPTO, read.getRoute());
        assertEquals(TradingCalendar.ALL_DAYS, read.getCalendar());
        assertEquals(false, read.isVolumeRelevant());
        assertEquals("Test face au dollar", read.getRepresents());
        assertEquals(symbol, read.getAppSymbol());
        assertEquals(true, read.isActive());
        assertEquals(LocalDate.of(2014, 1, 1), read.getFirstDate());
        assertEquals(LocalDate.of(2026, 12, 1), read.getLastDate());
    }

    // ----- precision -----

    @Test
    void pricesAreStoredWithFullPrecision() {
        ResearchBar b = bar(newInstrument(), LocalDate.of(2022, 6, 1), 100);
        b.setAdjOpen(98.76543210987654);
        b.setAdjHigh(0.1 + 0.2);                                         // 0.30000000000000004
        b.setAdjLow(1.0 / 3.0);
        b.setAdjClose(123.45678901234567);
        b.setAdjVolume(1234.567890123456);
        b.setDividendCash(0.0123456789012345);
        b.setSplitFactor(1.0 / 7.0);
        Long id = bars.saveAndFlush(b).getId();
        em.clear();                                                      // relecture depuis la base

        ResearchBar read = bars.findById(id).orElseThrow();
        assertEquals(98.76543210987654, read.getAdjOpen());
        assertEquals(0.1 + 0.2, read.getAdjHigh());
        assertEquals(1.0 / 3.0, read.getAdjLow());
        assertEquals(123.45678901234567, read.getAdjClose());
        assertEquals(1234.567890123456, read.getAdjVolume());
        assertEquals(0.0123456789012345, read.getDividendCash());
        assertEquals(1.0 / 7.0, read.getSplitFactor());
    }
}
