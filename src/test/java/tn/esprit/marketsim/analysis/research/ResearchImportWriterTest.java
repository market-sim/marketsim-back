package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;

import tn.esprit.marketsim.analysis.research.ResearchDataProvider.Download;
import tools.jackson.databind.json.JsonMapper;

/**
 * Ecriture d'un import en base, sur la vraie base MySQL : ajout, mise a jour, barres inchangees, rejets et
 * journal. Chaque test tourne dans une transaction annulee et cree son propre instrument (symbole aleatoire) :
 * rien n'est suppose sur le contenu de la base, et rien n'y reste. Valeurs inventees. MySQL doit etre demarre.
 */
@DataJpaTest(showSql = false, properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ResearchImportWriterTest {

    private static final LocalDateTime FIRST_IMPORT = LocalDateTime.of(2026, 12, 3, 10, 0);
    private static final LocalDateTime SECOND_IMPORT = LocalDateTime.of(2026, 12, 4, 10, 0);
    private static final LocalDate D1 = LocalDate.of(2020, 1, 2);
    private static final LocalDate D2 = LocalDate.of(2020, 1, 3);
    private static final LocalDate D3 = LocalDate.of(2020, 1, 6);

    @Autowired
    private ResearchInstrumentRepository instruments;
    @Autowired
    private ResearchBarRepository bars;
    @Autowired
    private ResearchImportRepository imports;
    @Autowired
    private ResearchImportLineRepository lines;
    @Autowired
    private TestEntityManager em;

    private ResearchImportWriter writer;
    private ResearchInstrument instrument;
    private ResearchImport run;
    private ResearchPeriod period;

    @BeforeEach
    void setUp() {
        writer = new ResearchImportWriter(bars, instruments, lines, JsonMapper.builder().build());
        String symbol = "TEST-" + UUID.randomUUID().toString().substring(0, 8);
        instrument = instruments.saveAndFlush(ResearchInstrument.of(symbol, "Instrument de test",
                ResearchCategory.ETF, ResearchProvider.TIINGO, symbol, ProviderRoute.EQUITY,
                TradingCalendar.TRADING_DAYS, true, "Test", null));
        ResearchImport r = new ResearchImport();
        r.setScope(ImportScope.ONE_INSTRUMENT);
        r.setStatus(ImportStatus.RUNNING);
        r.setLaunchedByEmail("admin@test.local");
        r.setStartedAt(FIRST_IMPORT);
        r.setInstrumentCount(1);
        run = imports.saveAndFlush(r);
        period = ResearchPeriod.resolve(ProviderRoute.EQUITY, LocalDate.of(2020, 1, 1), LocalDate.of(2020, 1, 31),
                Instant.parse("2026-12-02T15:00:00Z"));
    }

    /** Barre recue du fournisseur (neuve a chaque appel), valide : ajustes = moitie des bruts. */
    private ResearchBar received(LocalDate date, double close) {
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
        b.setImportedAt(LocalDateTime.of(2026, 12, 1, 0, 0));
        return b;
    }

    private List<ResearchBar> threeDays() {
        return new ArrayList<>(List.of(received(D1, 100), received(D2, 101), received(D3, 102)));
    }

    /** Import, puis vidage du contexte : la suite relit la base. */
    private ResearchImportLine apply(List<ResearchBar> download, LocalDateTime when) {
        ResearchImportLine line = writer.apply(run, instrument.getId(), period, new Download(download, 1), when, 7);
        em.flush();
        em.clear();
        return line;
    }

    /** Lignes en base, sous une forme comparable (identifiant, date, valeurs, date d'import). */
    private List<String> storedRows() {
        return bars.findByInstrumentOrderByDateAsc(instrument).stream()
                .map(b -> b.getId() + "|" + b.getDate() + "|" + b.getOpen() + "|" + b.getHigh() + "|" + b.getLow()
                        + "|" + b.getClose() + "|" + b.getVolume() + "|" + b.getAdjOpen() + "|" + b.getAdjHigh() + "|"
                        + b.getAdjLow() + "|" + b.getAdjClose() + "|" + b.getAdjVolume() + "|" + b.getDividendCash()
                        + "|" + b.getSplitFactor() + "|" + b.getImportedAt())
                .toList();
    }

    @Test
    void aFirstImportAddsEveryValidBarAndUpdatesTheInstrumentDates() {
        ResearchImportLine line = apply(threeDays(), FIRST_IMPORT);

        assertEquals(3, line.getReceived());
        assertEquals(3, line.getAdded());
        assertEquals(0, line.getUpdated() + line.getUnchanged() + line.getRejected() + line.getNotReceived());
        assertEquals(1, line.getRequests());
        assertTrue(line.isSuccess());
        assertEquals(period.start(), line.getRequestedFrom());
        assertEquals(3, bars.countByInstrument(instrument));

        ResearchInstrument read = instruments.findById(instrument.getId()).orElseThrow();
        assertEquals(D1, read.getFirstDate());
        assertEquals(D3, read.getLastDate());
        assertEquals(D1, line.getFirstDate());
        assertEquals(D3, line.getLastDate());
        bars.findByInstrumentOrderByDateAsc(instrument)
                .forEach(b -> assertEquals(FIRST_IMPORT, b.getImportedAt()));
    }

    @Test
    void twoSuccessiveImportsGiveTheSameRows() {
        apply(threeDays(), FIRST_IMPORT);
        List<String> afterFirst = storedRows();

        ResearchImportLine second = apply(threeDays(), SECOND_IMPORT);

        assertEquals(0, second.getAdded());
        assertEquals(0, second.getUpdated());
        assertEquals(3, second.getUnchanged());
        assertEquals(afterFirst, storedRows(), "memes identifiants, memes valeurs, meme date d'import");
    }

    @Test
    void aBarWhoseAdjustedPriceChangedIsUpdated() {
        apply(threeDays(), FIRST_IMPORT);
        // un dividende verse depuis : le prix ajuste passe du 03/01 baisse un peu
        List<ResearchBar> again = threeDays();
        again.get(1).setAdjClose(50.45);

        ResearchImportLine second = apply(again, SECOND_IMPORT);

        assertEquals(1, second.getUpdated());
        assertEquals(2, second.getUnchanged());
        assertEquals(0, second.getAdded());
        assertEquals(3, bars.countByInstrument(instrument), "aucun doublon");
        ResearchBar updated = bars.findByInstrumentAndDateBetweenOrderByDateAsc(instrument, D2, D2).get(0);
        assertEquals(50.45, updated.getAdjClose());
        assertEquals(SECOND_IMPORT, updated.getImportedAt());
        ResearchBar untouched = bars.findByInstrumentAndDateBetweenOrderByDateAsc(instrument, D1, D1).get(0);
        assertEquals(FIRST_IMPORT, untouched.getImportedAt());
    }

    @Test
    void anInvalidBarIsNotStoredAndIsKeptInTheJournalWithItsCode() {
        List<ResearchBar> download = threeDays();
        download.get(1).setHigh(90.0);                                   // plus haut sous le plus bas (100)

        ResearchImportLine line = apply(download, FIRST_IMPORT);

        assertEquals(2, line.getAdded());
        assertEquals(1, line.getRejected());
        assertEquals(2, bars.countByInstrument(instrument));
        assertTrue(bars.findByInstrumentAndDateBetweenOrderByDateAsc(instrument, D2, D2).isEmpty());
        ResearchImportLine stored = lines.findById(line.getId()).orElseThrow();
        assertTrue(stored.getRejectedByCodeJson().contains("\"HIGH_BELOW_LOW\":1"), stored.getRejectedByCodeJson());
        assertTrue(stored.getRejectedBarsJson().contains("\"date\":\"2020-01-03\""), stored.getRejectedBarsJson());
        assertTrue(stored.getRejectedBarsJson().contains("\"code\":\"HIGH_BELOW_LOW\""), stored.getRejectedBarsJson());
        assertFalse(stored.isRejectedBarsTruncated());
    }

    @Test
    void anInvalidNewVersionOfAStoredBarKeepsTheOldOne() {
        apply(threeDays(), FIRST_IMPORT);
        List<ResearchBar> again = threeDays();
        again.get(2).setAdjClose(-1.0);

        ResearchImportLine second = apply(again, SECOND_IMPORT);

        assertEquals(1, second.getRejected());
        assertEquals(2, second.getUnchanged());
        assertEquals(0, second.getNotReceived(), "la date a bien ete recue");
        ResearchBar kept = bars.findByInstrumentAndDateBetweenOrderByDateAsc(instrument, D3, D3).get(0);
        assertEquals(51.0, kept.getAdjClose());
    }

    @Test
    void aDateReceivedTwiceKeepsTheFirstBar() {
        List<ResearchBar> download = threeDays();
        download.add(received(D2, 150));

        ResearchImportLine line = apply(download, FIRST_IMPORT);

        assertEquals(4, line.getReceived());
        assertEquals(3, line.getAdded());
        assertEquals(1, line.getRejected());
        assertTrue(line.getRejectedByCodeJson().contains("DUPLICATE_DATE"));
        assertEquals(101.0, bars.findByInstrumentAndDateBetweenOrderByDateAsc(instrument, D2, D2).get(0).getClose());
    }

    @Test
    void barsNoLongerReceivedAreCountedButNeverDeleted() {
        apply(threeDays(), FIRST_IMPORT);

        ResearchImportLine second = apply(new ArrayList<>(List.of(received(D2, 101), received(D3, 102))),
                SECOND_IMPORT);

        assertEquals(1, second.getNotReceived());
        assertEquals(3, bars.countByInstrument(instrument));
        assertEquals(D1, instruments.findById(instrument.getId()).orElseThrow().getFirstDate());
    }

    @Test
    void barsBeforeTheAllowedStartAreDeletedButBarsInsideThePeriodAreKept() {
        ResearchImportLine first = apply(threeDays(), FIRST_IMPORT);    // 02/01, 03/01 et 06/01
        assertEquals(0, first.getDeletedOutOfPeriod());
        // la date de debut minimale passe au 03/01 : la barre du 02/01 sort de la periode autorisee
        ResearchInstrument moved = instruments.findById(instrument.getId()).orElseThrow();
        moved.setMinStartDate(D2);
        instruments.saveAndFlush(moved);
        em.clear();

        // le fournisseur n'envoie plus que le 06/01 : le 03/01, DANS la periode, n'est plus recu
        ResearchImportLine second = apply(new ArrayList<>(List.of(received(D3, 102))), SECOND_IMPORT);

        assertEquals(1, second.getDeletedOutOfPeriod());
        assertEquals(1, second.getNotReceived());
        assertEquals(1, second.getUnchanged());
        assertEquals(List.of(D2, D3), bars.findDates(instrument), "02/01 supprimee, 03/01 gardee");
        assertEquals(D2, second.getFirstDate());
        assertEquals(D2, instruments.findById(instrument.getId()).orElseThrow().getFirstDate());
        assertEquals(1, lines.findById(second.getId()).orElseThrow().getDeletedOutOfPeriod());
    }

    @Test
    void sameValuesComparesEveryField() {
        ResearchBar a = received(D1, 100);
        ResearchBar b = received(D1, 100);
        assertTrue(ResearchImportWriter.sameValues(a, b));
        b.setVolume(null);
        assertFalse(ResearchImportWriter.sameValues(a, b));
        b = received(D1, 100);
        b.setDividendCash(0.1);
        assertFalse(ResearchImportWriter.sameValues(a, b));
        b = received(D1, 100);
        b.setSplitFactor(2.0);
        assertFalse(ResearchImportWriter.sameValues(a, b));
    }
}
