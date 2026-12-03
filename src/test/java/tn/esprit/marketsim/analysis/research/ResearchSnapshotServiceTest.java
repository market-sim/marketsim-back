package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

import tn.esprit.marketsim.agent.realdata.MarketSeriesRepository;
import tn.esprit.marketsim.analysis.research.ResearchDataProvider.Download;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotService.BarPage;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotService.CreateRequest;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotService.Integrity;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotService.InstrumentSummary;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotService.SnapshotDetail;
import tn.esprit.marketsim.common.NotFoundException;
import tn.esprit.marketsim.user.Role;
import tn.esprit.marketsim.user.User;
import tools.jackson.databind.json.JsonMapper;

/**
 * Instantanes figes, sur la vraie base MySQL : coupure, empreinte, independance vis-a-vis d'un nouvel import,
 * verification d'integrite, suppression. Chaque test tourne dans une transaction annulee, avec ses propres
 * instruments (symboles aleatoires) et des valeurs inventees : rien n'est suppose sur la base, rien n'y reste.
 * MySQL doit etre demarre.
 */
@DataJpaTest(showSql = false, properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ResearchSnapshotServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final LocalDate D1 = LocalDate.of(2020, 1, 2);
    private static final LocalDate D2 = LocalDate.of(2020, 1, 3);
    private static final LocalDate D3 = LocalDate.of(2020, 1, 6);
    private static final LocalDate D4 = LocalDate.of(2020, 1, 7);
    private static final LocalDate D5 = LocalDate.of(2020, 1, 8);

    @Autowired
    private ResearchInstrumentRepository instruments;
    @Autowired
    private ResearchBarRepository bars;
    @Autowired
    private ResearchSnapshotRepository snapshots;
    @Autowired
    private ResearchSnapshotBarRepository snapshotBars;
    @Autowired
    private ResearchImportRepository imports;
    @Autowired
    private ResearchImportLineRepository lines;
    @Autowired
    private MarketSeriesRepository marketSeries;
    @Autowired
    private TestEntityManager em;

    private ResearchImportService importService;
    /** Utilisations simulees de l'instantane (mecanisme de refus de suppression). */
    private final List<String> usedBy = new ArrayList<>();
    private ResearchSnapshotService service;
    private ResearchInstrument a;
    private ResearchInstrument b;
    private String tag;
    private User admin;

    @BeforeEach
    void setUp() {
        importService = mock(ResearchImportService.class);
        ResearchSnapshotUsage fakeUsage = snapshot -> List.copyOf(usedBy);
        service = new ResearchSnapshotService(instruments, bars, snapshots, snapshotBars,
                new ResearchQualityService(instruments, bars, marketSeries), importService, List.of(fakeUsage), JSON,
                new TestClock("2026-12-03T10:00:00Z"));
        tag = UUID.randomUUID().toString().substring(0, 8);
        a = newInstrument("TA-" + tag);
        b = newInstrument("TB-" + tag);
        for (LocalDate d : List.of(D1, D2, D3, D4, D5)) {
            bars.save(bar(a, d, 100 + d.getDayOfMonth()));
        }
        for (LocalDate d : List.of(D1, D2, D3)) {
            bars.save(bar(b, d, 50 + d.getDayOfMonth()));
        }
        bars.flush();
        admin = new User();
        admin.setId(1L);
        admin.setEmail("admin@test.local");
        admin.setRole(Role.ADMIN);
    }

    private ResearchInstrument newInstrument(String symbol) {
        return instruments.saveAndFlush(ResearchInstrument.of(symbol, "Instrument de test", ResearchCategory.ETF,
                ResearchProvider.TIINGO, symbol, ProviderRoute.EQUITY, TradingCalendar.TRADING_DAYS, true, "Test",
                null));
    }

    /** Barre valide : ajustes = moitie des bruts. */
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
        b.setImportedAt(LocalDateTime.of(2026, 12, 1, 0, 0));
        return b;
    }

    private SnapshotDetail create(String name, LocalDate cutoff, String... symbols) {
        SnapshotDetail detail = service.create(new CreateRequest(name, cutoff, List.of(symbols), "Notes de test"),
                admin);
        em.flush();
        em.clear();
        return detail;
    }

    private ResearchSnapshot stored(SnapshotDetail detail) {
        return snapshots.findById(detail.snapshot().id()).orElseThrow();
    }

    // ----- creation -----

    @Test
    void theCutoffDateIsRespectedAndCountsAreRight() {
        SnapshotDetail detail = create("test-" + tag, D3, a.getSymbol(), b.getSymbol());

        assertEquals(D3, detail.snapshot().cutoffDate());
        assertEquals(2, detail.snapshot().instrumentCount());
        assertEquals(6, detail.snapshot().totalBars());
        assertEquals(List.of(new InstrumentSummary(a.getSymbol(), 3, D1, D3),
                new InstrumentSummary(b.getSymbol(), 3, D1, D3)), detail.instruments());
        assertEquals("admin@test.local", detail.snapshot().createdByEmail());
        assertEquals("Notes de test", detail.notes());
        assertEquals(6, snapshotBars.countBySnapshot(stored(detail)));

        BarPage page = service.bars(detail.snapshot().id(), a.getSymbol().toLowerCase(), 0, 2);
        assertEquals(3, page.total());
        assertEquals(List.of(D1, D2), page.items().stream().map(ResearchPreview.Bar::date).toList());
        assertEquals(List.of(D3), service.bars(detail.snapshot().id(), a.getSymbol(), 1, 2).items().stream()
                .map(ResearchPreview.Bar::date).toList());
        assertEquals(51.0, page.items().get(0).adjClose());
    }

    @Test
    void theHashIsTheHashOfTheSourceRowsWhateverTheOrderOfInstruments() {
        SnapshotDetail first = create("test-" + tag, D5, a.getSymbol(), b.getSymbol());
        SnapshotDetail second = create("test-bis-" + tag, D5, b.getSymbol(), a.getSymbol());

        List<SnapshotRow> source = new ArrayList<>();
        bars.findByInstrumentOrderByDateAsc(a).forEach(x -> source.add(SnapshotRow.of(a.getSymbol(), x)));
        bars.findByInstrumentOrderByDateAsc(b).forEach(x -> source.add(SnapshotRow.of(b.getSymbol(), x)));
        assertEquals(SnapshotHash.of(source), first.snapshot().sha256());
        assertEquals(first.snapshot().sha256(), second.snapshot().sha256());
        assertEquals(64, first.snapshot().sha256().length());
    }

    @Test
    void theQualitySummaryAtFreezeTimeIsStored() {
        SnapshotDetail detail = create("test-" + tag, D3, a.getSymbol(), b.getSymbol());
        SnapshotDetail read = service.detail(detail.snapshot().id());
        assertEquals(List.of(a.getSymbol(), b.getSymbol()),
                read.quality().stream().map(ResearchQualityService.Summary::symbol).toList());
        assertEquals(3, read.quality().get(0).barCount());
        assertEquals(D3, read.quality().get(0).lastDate(), "calcule sur les barres figees, pas sur research_bar");
    }

    // ----- independance vis-a-vis de research_bar -----

    @Test
    void theSnapshotDoesNotChangeAfterAnImportThatChangesAdjustedPrices() {
        SnapshotDetail detail = create("test-" + tag, D5, a.getSymbol());
        String hash = detail.snapshot().sha256();

        // nouvel import : le prix ajuste du 03/01 baisse (dividende verse depuis)
        ResearchImport run = new ResearchImport();
        run.setScope(ImportScope.ONE_INSTRUMENT);
        run.setStatus(ImportStatus.RUNNING);
        run.setLaunchedByEmail("admin@test.local");
        run.setStartedAt(LocalDateTime.of(2026, 12, 4, 10, 0));
        run.setInstrumentCount(1);
        run = imports.saveAndFlush(run);
        List<ResearchBar> received = new ArrayList<>();
        for (LocalDate d : List.of(D1, D2, D3, D4, D5)) {
            received.add(bar(a, d, 100 + d.getDayOfMonth()));
        }
        received.get(1).setAdjClose(51.25);
        ResearchImportLine line = new ResearchImportWriter(bars, instruments, lines, JSON).apply(run, a.getId(),
                ResearchPeriod.resolve(ProviderRoute.EQUITY, D1, D5, Instant.parse("2026-12-03T10:00:00Z")),
                new Download(received, 1), LocalDateTime.of(2026, 12, 4, 10, 0), 0);
        em.flush();
        em.clear();
        assertEquals(1, line.getUpdated());
        assertEquals(51.25, bars.findByInstrumentAndDateBetweenOrderByDateAsc(a, D2, D2).get(0).getAdjClose());

        // l'instantane garde l'ancienne valeur et reste intact
        BarPage page = service.bars(detail.snapshot().id(), a.getSymbol(), 0, 10);
        assertEquals(51.5, page.items().get(1).adjClose());
        Integrity integrity = service.integrity(detail.snapshot().id());
        assertTrue(integrity.intact(), integrity.differences().toString());
        assertEquals(hash, integrity.computedSha256());
    }

    // ----- integrite -----

    @Test
    void theIntegrityCheckDetectsAModifiedBar() {
        SnapshotDetail detail = create("test-" + tag, D5, a.getSymbol(), b.getSymbol());
        assertTrue(service.integrity(detail.snapshot().id()).intact());

        em.getEntityManager().createNativeQuery("update research_snapshot_bar set adj_close = adj_close + 0.01 "
                        + "where snapshot_id = :snapshot and instrument_id = :instrument and bar_date = :date")
                .setParameter("snapshot", detail.snapshot().id()).setParameter("instrument", a.getId())
                .setParameter("date", D4).executeUpdate();
        em.clear();

        Integrity integrity = service.integrity(detail.snapshot().id());
        assertFalse(integrity.intact());
        assertNotEquals(integrity.storedSha256(), integrity.computedSha256());
        assertEquals(List.of("Empreinte différente : au moins une barre a été modifiée, ajoutée ou supprimée."),
                integrity.differences(), "meme nombre de barres : seule l'empreinte trahit la modification");
    }

    @Test
    void theIntegrityCheckDetectsAMissingBar() {
        SnapshotDetail detail = create("test-" + tag, D5, a.getSymbol(), b.getSymbol());
        em.getEntityManager().createNativeQuery("delete from research_snapshot_bar "
                        + "where snapshot_id = :snapshot and instrument_id = :instrument and bar_date = :date")
                .setParameter("snapshot", detail.snapshot().id()).setParameter("instrument", b.getId())
                .setParameter("date", D1).executeUpdate();
        em.clear();

        Integrity integrity = service.integrity(detail.snapshot().id());
        assertFalse(integrity.intact());
        assertEquals(8, integrity.storedTotal());
        assertEquals(7, integrity.actualTotal());
        assertTrue(integrity.differences().stream().anyMatch(d -> d.startsWith(b.getSymbol() + " : 3 barres")),
                integrity.differences().toString());
    }

    // ----- refus -----

    @Test
    void aNameAlreadyTakenIsRefusedWhateverTheCase() {
        create("Test-" + tag, D3, a.getSymbol());
        assertThrows(ResearchConflictException.class,
                () -> service.create(new CreateRequest(" test-" + tag.toUpperCase() + " ", D3,
                        List.of(a.getSymbol()), null), admin));
    }

    @Test
    void aSnapshotIsNotCreatedDuringAnImport() {
        when(importService.isRunning()).thenReturn(true);
        assertThrows(ResearchConflictException.class, () -> service.create(new CreateRequest("test-" + tag, D3,
                List.of(a.getSymbol()), null), admin));
        assertFalse(snapshots.existsByNameIgnoreCase("test-" + tag));
    }

    @Test
    void anInstrumentWithoutBarBeforeTheCutoffOrUnknownIsRefused() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> service.create(
                new CreateRequest("test-" + tag, LocalDate.of(2019, 12, 31), List.of(a.getSymbol(), b.getSymbol()),
                        null), admin));
        assertTrue(e.getMessage().contains(a.getSymbol()) && e.getMessage().contains(b.getSymbol()), e.getMessage());
        assertThrows(NotFoundException.class, () -> service.create(new CreateRequest("test-" + tag, D3,
                List.of("INCONNU-" + tag), null), admin));
        assertThrows(IllegalArgumentException.class, () -> service.create(new CreateRequest("  ", D3,
                List.of(a.getSymbol()), null), admin));
        assertFalse(snapshots.existsByNameIgnoreCase("test-" + tag));
    }

    @Test
    void barsOfAnInstrumentOutsideTheSnapshotGive404() {
        SnapshotDetail detail = create("test-" + tag, D3, a.getSymbol());
        assertThrows(NotFoundException.class, () -> service.bars(detail.snapshot().id(), b.getSymbol(), 0, 10));
        assertThrows(NotFoundException.class, () -> service.detail(-1L));
    }

    // ----- suppression -----

    @Test
    void aSnapshotInUseCannotBeDeleted() {
        SnapshotDetail detail = create("test-" + tag, D5, a.getSymbol(), b.getSymbol());
        usedBy.add("jeu de données « essai »");

        ResearchConflictException e = assertThrows(ResearchConflictException.class,
                () -> service.delete(detail.snapshot().id()));
        assertTrue(e.getMessage().contains("jeu de données « essai »"), e.getMessage());
        em.flush();
        em.clear();
        assertTrue(snapshots.findById(detail.snapshot().id()).isPresent());
        assertEquals(8, snapshotBars.countBySnapshot(stored(detail)));
    }

    @Test
    void anUnusedSnapshotIsDeletedWithItsBars() {
        SnapshotDetail detail = create("test-" + tag, D5, a.getSymbol(), b.getSymbol());
        ResearchSnapshot snapshot = stored(detail);

        service.delete(detail.snapshot().id());
        em.flush();
        em.clear();

        assertFalse(snapshots.findById(detail.snapshot().id()).isPresent());
        assertEquals(0, snapshotBars.countBySnapshot(snapshot));
        assertEquals(5, bars.countByInstrument(a), "research_bar n'est pas touche");
    }
}
