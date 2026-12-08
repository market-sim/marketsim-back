package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;

import tn.esprit.marketsim.agent.realdata.MarketSeriesRepository;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.research.RegimePerformance.Row;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Assignment;
import tn.esprit.marketsim.analysis.research.ResearchDatasetSplit.Example;
import tn.esprit.marketsim.analysis.research.ResearchRegimeService.Performance;
import tn.esprit.marketsim.analysis.research.ResearchRegimeService.RegimeSetView;
import tn.esprit.marketsim.analysis.research.ResearchRegimeService.RegisterRequest;
import tn.esprit.marketsim.analysis.research.ResearchRegimeService.Series;
import tn.esprit.marketsim.analysis.research.ResearchTradeCountService.Prepared;
import tn.esprit.marketsim.common.Hashing;
import tn.esprit.marketsim.common.NotFoundException;
import tn.esprit.marketsim.user.Role;
import tn.esprit.marketsim.user.User;
import tools.jackson.databind.json.JsonMapper;

/**
 * Enregistrement et lecture des regimes de marche, sur la vraie base MySQL (transaction annulee) et un dossier
 * d'export temporaire : fichiers et instruments inventes, aucune donnee reelle. MySQL doit etre demarre.
 */
@DataJpaTest(showSql = false, properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ResearchRegimeServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final LocalDate D1 = LocalDate.of(2020, 3, 10);
    private static final LocalDate D2 = LocalDate.of(2020, 3, 11);
    private static final LocalDate D3 = LocalDate.of(2020, 3, 12);

    @Autowired
    private ResearchRegimeSetRepository sets;
    @Autowired
    private ResearchRegimeRepository regimes;
    @Autowired
    private ResearchSnapshotRepository snapshots;
    @Autowired
    private ResearchSnapshotBarRepository snapshotBars;
    @Autowired
    private ResearchInstrumentRepository instruments;
    @Autowired
    private ResearchBarRepository bars;
    @Autowired
    private MarketSeriesRepository marketSeries;
    @Autowired
    private DataSource dataSource;
    @Autowired
    private TestEntityManager em;

    @TempDir
    Path exportDir;

    private ResearchTradeCountService tradeCounts;
    private ResearchRegimeService service;
    private ResearchSnapshot snapshot;
    private String tag;
    private String symA;
    private String symB;
    private User admin;
    private List<String> lines;

    @BeforeEach
    void setUp() throws Exception {
        tradeCounts = mock(ResearchTradeCountService.class);
        service = new ResearchRegimeService(sets, regimes, snapshots, instruments, tradeCounts, JSON, dataSource,
                exportDir.toString());
        tag = UUID.randomUUID().toString().substring(0, 8);
        symA = "RA" + tag.toUpperCase(Locale.ROOT);
        symB = "RB" + tag.toUpperCase(Locale.ROOT);
        newInstrument(symA);
        newInstrument(symB);
        ResearchSnapshot s = new ResearchSnapshot();
        s.setName("test-" + tag);
        s.setCreatedAt(LocalDateTime.of(2026, 12, 4, 10, 0));
        s.setCreatedByEmail("admin@test.local");
        s.setCutoffDate(LocalDate.of(2026, 12, 1));
        s.setInstrumentCount(2);
        s.setTotalBars(0);
        s.setSha256("a".repeat(64));
        s.setInstrumentsJson("[]");
        snapshot = snapshots.saveAndFlush(s);
        admin = new User();
        admin.setId(1L);
        admin.setEmail("admin@test.local");
        admin.setRole(Role.ADMIN);

        lines = new ArrayList<>(List.of(ResearchRegimeService.HEADER,
                symA + "," + D1 + ",0.7,0.2,0.1,HAUSSIER_CALME",
                symA + "," + D2 + ",0.25,0.5,0.25,BAISSIER",
                symA + "," + D3 + ",0.05,0.15,0.8,AGITE",
                symB + "," + D1 + ",0.6,0.3,0.1,HAUSSIER_CALME",
                symB + "," + D2 + ",0.2,0.7,0.1,NEUTRE",
                symB + "," + D3 + ",0.1,0.1,0.8,AGITE"));
        writeFiles(lines, null);
    }

    private void newInstrument(String symbol) {
        instruments.saveAndFlush(ResearchInstrument.of(symbol, "Instrument de test", ResearchCategory.ETF,
                ResearchProvider.TIINGO, symbol, ProviderRoute.EQUITY, TradingCalendar.TRADING_DAYS, true, "Test",
                null));
    }

    /**
     * CSV (fins de ligne Windows) et description dans un sous-dossier du dossier d'export.
     *
     * @param declaredSha empreinte annoncee ; null = celle du CSV ecrit
     */
    private void writeFiles(List<String> csv, String declaredSha) throws Exception {
        Path dir = Files.createDirectories(exportDir.resolve("regimes-" + tag));
        Files.writeString(dir.resolve("research-regimes-" + tag + ".csv"), String.join("\r\n", csv) + "\r\n");
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", "regimes-" + tag);
        d.put("snapshotId", snapshot.getId());
        d.put("snapshotName", snapshot.getName());
        d.put("snapshotSha256", snapshot.getSha256());
        d.put("pricesFile", "research-prices-" + tag + ".csv");
        d.put("pricesSha256", "b".repeat(64));
        d.put("csvFile", "research-regimes-" + tag + ".csv");
        d.put("sha256", declaredSha != null ? declaredSha : Hashing.sha256Hex(String.join("\n", csv) + "\n"));
        d.put("rows", csv.size() - 1);
        d.put("model", Map.of("type", "GaussianHMM", "states", 3));
        d.put("namingRule", "agité = plus forte volatilité moyenne");
        d.put("instruments", Map.of(
                symA, Map.of("trainTo", "2020-03-11", "states", List.of(Map.of("label", "AGITE"))),
                symB, Map.of("trainTo", "2017-12-29", "states", List.of(Map.of("label", "NEUTRE")))));
        d.put("generatedAt", "2026-12-04T15:20:00");
        Files.writeString(dir.resolve("research-regimes-" + tag + ".json"), JSON.writeValueAsString(d));
    }

    private RegimeSetView register() {
        return service.register(new RegisterRequest("regimes-" + tag + "/research-regimes-" + tag + ".json"), admin);
    }

    // ----- enregistrement et lecture -----

    @Test
    void regimesAreRegisteredWithRelativePathsAndReadByInstrumentAndPeriod() {
        RegimeSetView v = register();

        assertEquals("regimes-" + tag, v.name());
        assertEquals(snapshot.getId(), v.snapshotId());
        assertEquals(6, v.rows());
        assertEquals("regimes-" + tag + "/research-regimes-" + tag + ".csv", v.csvFile(), "relatif, avec des /");
        assertEquals("regimes-" + tag + "/research-regimes-" + tag + ".json", v.descriptionFile());
        assertEquals("GaussianHMM", v.model().path("model").path("type").asString());
        assertEquals(LocalDateTime.of(2026, 12, 4, 15, 20), v.generatedAt());
        assertEquals(6, regimes.countByRegimeSet(sets.findById(v.id()).orElseThrow()));

        Series s = service.series(v.id(), symA.toLowerCase(Locale.ROOT), D2, D3);
        assertEquals(symA, s.symbol(), "symbole sans tenir compte des majuscules");
        assertEquals(2, s.count());
        assertEquals(D2, s.points().get(0).date());
        assertEquals(0.25, s.points().get(0).haussierCalme());
        assertEquals(0.5, s.points().get(0).baissierNeutre());
        assertEquals(RegimeCode.BAISSIER, s.points().get(0).regime());
        assertEquals(RegimeCode.AGITE, s.points().get(1).regime());
        assertEquals("AGITE", s.instrument().path("states").get(0).path("label").asString());
        assertEquals(3, service.series(v.id(), symB, null, null).count(), "sans dates : toute la serie");
        assertEquals(RegimeCode.NEUTRE, service.series(v.id(), symB, D2, D2).points().get(0).regime());

        assertThrows(NotFoundException.class, () -> service.series(v.id(), "INCONNU", null, null));
        assertThrows(IllegalArgumentException.class, () -> service.series(v.id(), symA, D3, D1));
        assertTrue(service.list().stream().anyMatch(x -> x.id().equals(v.id())));
    }

    @Test
    void aChangedCsvIsRefused() throws Exception {
        writeFiles(lines, "c".repeat(64));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, this::register);
        assertTrue(e.getMessage().contains("empreinte"), e.getMessage());
        assertTrue(sets.findBySnapshot(snapshot).isEmpty());
    }

    @Test
    void aFileOutsideTheExportFolderIsRefused() throws Exception {
        Path outside = exportDir.getParent().resolve("dehors-" + tag + ".json");
        Files.writeString(outside, "{}");
        try {
            assertThrows(IllegalArgumentException.class,
                    () -> service.register(new RegisterRequest("../dehors-" + tag + ".json"), admin));
            assertThrows(IllegalArgumentException.class,
                    () -> service.register(new RegisterRequest(outside.toString()), admin));
            assertThrows(NotFoundException.class, () -> service.register(new RegisterRequest("absent.json"), admin));
            assertThrows(IllegalArgumentException.class, () -> service.register(new RegisterRequest(" "), admin));
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void theSameRegimesAreRegisteredOnlyOnce() {
        register();
        ResearchConflictException e = assertThrows(ResearchConflictException.class, this::register);
        assertTrue(e.getMessage().contains("déjà enregistrés"), e.getMessage());
    }

    @Test
    void anInvalidLineIsRefusedAndNothingIsWritten() throws Exception {
        lines.set(2, symA + "," + D2 + ",0.25,0.5,0.25,AGITE");          // regime qui n'est pas le plus probable
        writeFiles(lines, null);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, this::register);
        assertTrue(e.getMessage().startsWith("Ligne 3 : "), e.getMessage());
        assertTrue(sets.findBySnapshot(snapshot).isEmpty());
    }

    @Test
    void regimesOfAnotherSnapshotAreRefused() throws Exception {
        snapshot.setSha256("d".repeat(64));
        snapshots.saveAndFlush(snapshot);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, this::register);
        assertTrue(e.getMessage().contains("ne viennent pas de lui"), e.getMessage());
    }

    // ----- instantane utilise -----

    @Test
    void aSnapshotUsedByRegimesCannotBeDeleted() {
        register();
        em.flush();
        ResearchSnapshotService snapshotService = new ResearchSnapshotService(instruments, bars, snapshots,
                snapshotBars, new ResearchQualityService(instruments, bars, marketSeries),
                mock(ResearchImportService.class), List.of(new ResearchRegistryUsages.RegimeUsage(sets)), JSON);

        ResearchConflictException e = assertThrows(ResearchConflictException.class,
                () -> snapshotService.delete(snapshot.getId()));
        assertTrue(e.getMessage().contains("régimes « regimes-" + tag + " »"), e.getMessage());
        assertTrue(snapshots.findById(snapshot.getId()).isPresent());
    }

    // ----- performance par regime -----

    @Test
    void performanceUsesTheRegimeOfTheSignalDayReadFromTheDatabase() {
        RegimeSetView v = register();
        LocalDate[] sessions = { D1, D2, D3, D3.plusDays(1) };
        double[] flat = new double[sessions.length];
        Map<String, SnapshotSeries> series = Map.of(symA, new SnapshotSeries(snapshot.getId(), snapshot.getName(),
                snapshot.getSha256(), symA, ProviderRoute.EQUITY, sessions, flat, flat, flat, flat, flat));
        List<Example> examples = List.of(
                example(StrategyType.RSI, D2, 0.03, Assignment.TEST),        // signal D1 : haussier calme
                example(StrategyType.RSI, D3, -0.01, Assignment.TEST),       // signal D2 : baissier
                example(StrategyType.MACD, D3.plusDays(1), 0.05, Assignment.TEST), // signal D3 : agite
                example(StrategyType.MACD, D1, 0.02, Assignment.TEST),       // premiere seance : aucun regime
                // actif jamais vu : signal D2 dans l'apprentissage de son HMM (trainTo 2020-03-11) -> mis a part
                example(StrategyType.BOLLINGER, D3, 0.07, Assignment.UNSEEN_ASSET));
        when(tradeCounts.prepare(snapshot.getId())).thenReturn(new Prepared(snapshot, series,
                examples.stream().map(Example::trade).toList(), examples));

        Performance p = service.performance(v.id());

        assertEquals(5, p.trades());
        assertEquals(1, p.setAside());
        assertEquals(3, p.withRegime());
        assertEquals(1, p.withoutRegime());
        List<Row> overall = p.overall();
        assertEquals(3, overall.size());
        assertEquals(StrategyType.RSI, overall.get(0).strategy());
        assertEquals(RegimeCode.HAUSSIER_CALME, overall.get(0).regime());
        assertEquals(0.03, overall.get(0).meanReturn(), 1e-12);
        assertEquals(RegimeCode.BAISSIER, overall.get(1).regime());
        assertEquals(0.0, overall.get(1).winRate());
        assertEquals(StrategyType.MACD, overall.get(2).strategy());
        assertEquals(RegimeCode.AGITE, overall.get(2).regime());
        assertEquals(2, p.byBlock().size());
        assertEquals(RegimePerformance.Segment.TEST, p.byBlock().get(0).block());
        assertEquals(RegimePerformance.Segment.UNSEEN_ASSET_HMM_TRAINING, p.byBlock().get(1).block());
        assertEquals(StrategyType.BOLLINGER, p.byBlock().get(1).rows().get(0).strategy());
    }

    private Example example(StrategyType strategy, LocalDate entry, double returnRate, Assignment assignment) {
        return new Example(new ResearchTradeCount.LabeledTrade(symA, strategy, entry, entry.plusDays(1), 100,
                100 * (1 + returnRate), 1, 1, 1000 * returnRate, returnRate, returnRate > 0, false,
                ResearchTradeCount.Block.TEST, false), assignment, null);
    }
}
