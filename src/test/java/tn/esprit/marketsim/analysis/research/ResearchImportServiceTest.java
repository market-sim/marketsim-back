package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;

import tn.esprit.marketsim.analysis.research.ResearchDataProvider.Download;
import tn.esprit.marketsim.analysis.research.ResearchImportViews.Detail;
import tn.esprit.marketsim.common.NotFoundException;
import tn.esprit.marketsim.user.Role;
import tn.esprit.marketsim.user.User;
import tools.jackson.databind.json.JsonMapper;

/**
 * Orchestration des imports : un instrument apres l'autre, erreurs, arret propre sur limite de requetes, un seul
 * import a la fois. Depots et ecriture simules, faux fournisseur : ni base ni reseau.
 */
class ResearchImportServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ResearchInstrumentRepository instruments;
    private ResearchImportRepository imports;
    private ResearchImportLineRepository lines;
    private ResearchImportWriter writer;
    private FakeProvider provider;
    private TestClock clock;
    private ResearchImportService service;
    private User admin;

    /** Lignes de journal enregistrees (par l'ecriture simulee ou pour une erreur). */
    private final List<ResearchImportLine> savedLines = new ArrayList<>();
    private final List<ResearchInstrument> active = new ArrayList<>();

    /** Faux fournisseur : comportement choisi par symbole (barres, ou exception). */
    final class FakeProvider implements ResearchDataProvider {
        final Map<String, RuntimeException> failures = new HashMap<>();
        final List<String> called = new ArrayList<>();
        String problem;
        Runnable duringFirstCall;

        @Override
        public ResearchProvider provider() {
            return ResearchProvider.TIINGO;
        }

        @Override
        public String configurationProblem() {
            return problem;
        }

        @Override
        public Download dailyBars(ResearchInstrument instrument, ResearchPeriod period) {
            called.add(instrument.getSymbol());
            if (duringFirstCall != null && called.size() == 1) {
                duringFirstCall.run();
            }
            RuntimeException failure = failures.get(instrument.getSymbol());
            if (failure != null) {
                throw failure;
            }
            return new Download(List.of(), 1);
        }
    }

    private static ResearchInstrument instrument(long id, String symbol) {
        ResearchInstrument i = ResearchInstrument.of(symbol, symbol, ResearchCategory.ETF, ResearchProvider.TIINGO,
                symbol, ProviderRoute.EQUITY, TradingCalendar.TRADING_DAYS, true, "Test", null);
        i.setId(id);
        return i;
    }

    @BeforeEach
    void setUp() {
        instruments = mock(ResearchInstrumentRepository.class);
        imports = mock(ResearchImportRepository.class);
        lines = mock(ResearchImportLineRepository.class);
        writer = mock(ResearchImportWriter.class);
        provider = new FakeProvider();
        clock = new TestClock("2026-12-03T14:20:30Z");

        active.addAll(List.of(instrument(1, "AAA"), instrument(2, "BBB"), instrument(3, "CCC"), instrument(4, "DDD")));
        when(instruments.findByActiveTrueOrderBySymbolAsc()).thenReturn(active);
        active.forEach(i -> when(instruments.findBySymbol(i.getSymbol())).thenReturn(Optional.of(i)));
        when(imports.save(any())).thenAnswer(inv -> {
            ResearchImport r = inv.getArgument(0);
            if (r.getId() == null) {
                r.setId(10L);
            }
            return r;
        });
        when(lines.save(any())).thenAnswer(inv -> {
            savedLines.add(inv.getArgument(0));
            return inv.getArgument(0);
        });
        when(lines.findByImportRunOrderByIdAsc(any())).thenAnswer(inv -> List.copyOf(savedLines));
        // ecriture simulee : une ligne reussie par instrument
        when(writer.apply(any(), anyLong(), any(), any(), any(), anyLong())).thenAnswer(inv -> {
            ResearchImportLine line = new ResearchImportLine();
            line.setImportRun(inv.getArgument(0));
            Long id = inv.getArgument(1);
            line.setSymbol(active.stream().filter(i -> i.getId().equals(id)).findFirst().orElseThrow().getSymbol());
            line.setSuccess(true);
            line.setReceived(5);
            line.setAdded(5);
            line.setRequests(1);
            savedLines.add(line);
            return line;
        });
        service = new ResearchImportService(instruments, imports, lines, writer, List.of(provider), JSON, clock);

        admin = new User();
        admin.setId(1L);
        admin.setEmail("admin@test.local");
        admin.setRole(Role.ADMIN);
    }

    @Test
    void everyActiveInstrumentIsImportedInOrder() {
        Detail detail = service.importAllActive(admin);

        assertEquals(ImportStatus.COMPLETED, detail.run().status());
        assertEquals(ImportScope.ALL_ACTIVE, detail.run().scope());
        assertEquals("admin@test.local", detail.run().launchedByEmail());
        assertEquals(4, detail.run().instrumentCount());
        assertEquals(List.of("AAA", "BBB", "CCC", "DDD"), provider.called);
        assertEquals(List.of("AAA", "BBB", "CCC", "DDD"), detail.lines().stream().map(l -> l.symbol()).toList());
        assertEquals(4, detail.totals().imported());
        assertEquals(20, detail.totals().added());
        assertEquals(4, detail.totals().requests());
        assertEquals(LocalDateTime.of(2026, 12, 3, 14, 20, 30), detail.run().startedAt());
        assertEquals(List.of(), detail.run().remainingSymbols());
    }

    @Test
    void theWholeHistoryIsAlwaysRequested() {
        service.importOne("bbb", admin);
        verify(writer).apply(any(), eq(2L), any(), any(), any(), anyLong());
        // periode : de 2000-01-03 (aucune date minimale) a la veille a New York
        org.mockito.ArgumentCaptor<ResearchPeriod> period = org.mockito.ArgumentCaptor.forClass(ResearchPeriod.class);
        verify(writer).apply(any(), anyLong(), period.capture(), any(), any(), anyLong());
        assertEquals(LocalDate.of(2000, 1, 3), period.getValue().start());
        assertEquals(LocalDate.of(2026, 12, 2), period.getValue().end());
    }

    @Test
    void whenTheQuotaIsReachedTheImportStopsCleanlyAndSaysWhenToResume() {
        provider.failures.put("CCC", new QuotaExceededException("Limite de Tiingo (compte gratuit) atteinte : 50 "
                + "requêtes par heure. Réessayez dans 40 min.", Instant.parse("2026-12-03T15:00:10Z"))
                .withRequests(0));

        Detail detail = service.importAllActive(admin);

        assertEquals(ImportStatus.STOPPED_QUOTA, detail.run().status());
        assertEquals(List.of("CCC", "DDD"), detail.run().remainingSymbols());
        // 15:00:10 arrondi a la minute superieure (horloge du test en UTC)
        assertEquals(LocalDateTime.of(2026, 12, 3, 15, 1), detail.run().resumeAfter());
        assertTrue(detail.run().message().contains("après 2 instrument(s) importé(s) sur 4"), detail.run().message());
        assertTrue(detail.run().message().contains("Reprendre après le 2026-12-03 15:01 pour : CCC, DDD"),
                detail.run().message());
        assertEquals(List.of("AAA", "BBB", "CCC"), provider.called, "DDD n'est pas demande");
        verify(writer, times(2)).apply(any(), anyLong(), any(), any(), any(), anyLong());
        assertEquals(2, detail.totals().imported());
        assertEquals(1, detail.totals().failed());
        assertFalse(detail.lines().get(2).success());
        assertTrue(detail.lines().get(2).error().contains("50 requêtes par heure"));
        assertTrue(detail.run().finishedAt() != null);
    }

    @Test
    void anErrorOnOneInstrumentDoesNotStopTheOthers() {
        provider.failures.put("BBB", new ResearchSourceException(HttpStatus.NOT_FOUND,
                "Tiingo ne connaît pas le ticker « BBB » (HTTP 404) : Not found.").withRequests(1));

        Detail detail = service.importAllActive(admin);

        assertEquals(ImportStatus.COMPLETED_WITH_ERRORS, detail.run().status());
        assertEquals(List.of("AAA", "BBB", "CCC", "DDD"), provider.called);
        ResearchImportViews.Line failed = detail.lines().stream().filter(l -> l.symbol().equals("BBB")).findFirst()
                .orElseThrow();
        assertFalse(failed.success());
        assertEquals(1, failed.requests());
        assertTrue(failed.error().contains("HTTP 404"));
        assertEquals(LocalDate.of(2000, 1, 3), failed.requestedFrom());
        assertEquals(3, detail.totals().imported());
        assertTrue(detail.run().message().contains("3 instrument(s) importé(s), 1 en erreur"));
    }

    @Test
    void whenEveryInstrumentFailsTheImportFails() {
        provider.problem = "La source Tiingo n'est pas configurée sur le serveur.";

        Detail detail = service.importAllActive(admin);

        assertEquals(ImportStatus.FAILED, detail.run().status());
        assertEquals(List.of(), provider.called, "aucun appel sans configuration");
        assertEquals(4, detail.totals().failed());
        assertNull(detail.lines().get(0).requestedFrom());
        verify(writer, never()).apply(any(), anyLong(), any(), any(), any(), anyLong());
    }

    @Test
    void onlyOneImportAtATime() {
        List<ResearchSourceException> refused = new ArrayList<>();
        provider.duringFirstCall = () -> {
            try {
                service.importOne("AAA", admin);
            } catch (ResearchSourceException e) {
                refused.add(e);
            }
        };

        service.importAllActive(admin);

        assertEquals(1, refused.size());
        assertEquals(HttpStatus.CONFLICT, refused.get(0).status());
        // l'import fini, un nouveau est accepte
        provider.duringFirstCall = null;
        assertEquals(ImportStatus.COMPLETED, service.importOne("AAA", admin).run().status());
    }

    @Test
    void anUnknownOrBlankSymbolIsRefusedBeforeAnyJournal() {
        when(instruments.findBySymbol("ZZZ")).thenReturn(Optional.empty());
        assertThrows(NotFoundException.class, () -> service.importOne("ZZZ", admin));
        assertThrows(IllegalArgumentException.class, () -> service.importOne(" ", admin));
        verify(imports, never()).save(any());
    }

    @Test
    void theDetailReadsTheRejectedBarsBackFromTheJournal() {
        ResearchImport run = new ResearchImport();
        run.setId(7L);
        run.setScope(ImportScope.ALL_ACTIVE);
        run.setStatus(ImportStatus.STOPPED_QUOTA);
        run.setLaunchedByEmail("admin@test.local");
        run.setRemainingSymbols("CCC, DDD");
        ResearchImportLine line = new ResearchImportLine();
        line.setSymbol("AAA");
        line.setSuccess(true);
        line.setRejected(1);
        line.setRejectedByCodeJson("{\"HIGH_BELOW_LOW\":1,\"OPEN_ABOVE_HIGH\":1}");
        line.setRejectedBarsJson("[{\"date\":\"2020-01-03\",\"code\":\"HIGH_BELOW_LOW\",\"message\":\"m\"}]");
        when(imports.findById(7L)).thenReturn(Optional.of(run));
        when(lines.findByImportRunOrderByIdAsc(run)).thenReturn(List.of(line));

        Detail detail = service.detail(7L);

        assertEquals(List.of("CCC", "DDD"), detail.run().remainingSymbols());
        assertEquals(Map.of("HIGH_BELOW_LOW", 1, "OPEN_ABOVE_HIGH", 1), detail.lines().get(0).rejectedByCode());
        assertEquals(LocalDate.of(2020, 1, 3), detail.lines().get(0).rejectedBars().get(0).date());
        assertEquals(BarProblemCode.HIGH_BELOW_LOW, detail.lines().get(0).rejectedBars().get(0).code());
        when(imports.findById(8L)).thenReturn(Optional.empty());
        assertThrows(NotFoundException.class, () -> service.detail(8L));
    }

    @Test
    void theJournalListIsPagedAndBounded() {
        when(imports.findAllByOrderByStartedAtDescIdDesc(any(Pageable.class)))
                .thenAnswer(inv -> new PageImpl<>(List.of(), inv.getArgument(0), 0));
        assertEquals(ResearchImportService.MAX_PAGE_SIZE, service.list(-3, 10_000).size());
        assertEquals(0, service.list(-3, 10_000).page());
        assertEquals(1, service.list(0, 0).size());
    }
}
