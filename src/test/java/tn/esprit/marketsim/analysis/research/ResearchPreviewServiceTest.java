package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import tn.esprit.marketsim.common.NotFoundException;

/**
 * Apercu d'un telechargement : resume, problemes, lecture seule. Le depot des instruments est simule et le
 * fournisseur est un faux : ni base ni reseau.
 */
class ResearchPreviewServiceTest {

    private static final ResearchInstrument SPY = ResearchInstrument.of("SPY", "SPDR S&P 500 ETF Trust",
            ResearchCategory.ETF, ResearchProvider.TIINGO, "SPY", ProviderRoute.EQUITY, TradingCalendar.TRADING_DAYS,
            true, "S&P 500", null);
    private static final ResearchInstrument BTC = ResearchInstrument.of("BTC/USD", "Bitcoin",
            ResearchCategory.CRYPTO, ResearchProvider.TIINGO, "btcusd", ProviderRoute.CRYPTO,
            TradingCalendar.ALL_DAYS, false, "Bitcoin face au dollar", "BTC/USD");

    /** Faux fournisseur : renvoie les barres preparees et garde la periode recue. */
    static final class FakeProvider implements ResearchDataProvider {
        List<ResearchBar> bars = new ArrayList<>();
        String problem;
        ResearchPeriod received;
        int calls;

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
            calls++;
            received = period;
            return new Download(bars, 2);
        }
    }

    private ResearchInstrumentRepository instruments;
    private FakeProvider provider;
    private ResearchPreviewService service;

    @BeforeEach
    void setUp() {
        instruments = mock(ResearchInstrumentRepository.class);
        when(instruments.findBySymbol("SPY")).thenReturn(Optional.of(SPY));
        when(instruments.findBySymbol("BTC/USD")).thenReturn(Optional.of(BTC));
        provider = new FakeProvider();
        // 2 decembre 2026 a 15 h UTC
        service = new ResearchPreviewService(instruments, List.of(provider), new TestClock("2026-12-02T15:00:00Z"));
    }

    /** Barre valide : cloture donnee, prix ajustes = moitie des prix bruts. */
    private static ResearchBar bar(LocalDate date, double close) {
        ResearchBar b = new ResearchBar();
        b.setInstrument(SPY);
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
        b.setImportedAt(LocalDateTime.of(2026, 12, 2, 16, 0));
        return b;
    }

    private static List<ResearchBar> days(int count) {
        List<ResearchBar> bars = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            bars.add(bar(LocalDate.of(2020, 1, 1).plusDays(i), 100 + i));
        }
        return bars;
    }

    @Test
    void previewSummarizesTheDownload() {
        provider.bars = days(12);

        ResearchPreview p = service.preview("SPY", LocalDate.of(2020, 1, 1), null);

        assertEquals("SPY", p.symbol());
        assertEquals("SPY", p.providerTicker());
        assertEquals(ResearchProvider.TIINGO, p.provider());
        assertEquals(LocalDate.of(2020, 1, 1), p.requestedFrom());
        assertNull(p.requestedTo());
        assertEquals(LocalDate.of(2020, 1, 1), p.from());
        assertEquals(LocalDate.of(2026, 12, 1), p.to());
        assertEquals(12, p.barCount());
        assertEquals(LocalDate.of(2020, 1, 1), p.firstDate());
        assertEquals(LocalDate.of(2020, 1, 12), p.lastDate());
        assertEquals(List.of(100.0, 101.0, 102.0, 103.0, 104.0),
                p.firstBars().stream().map(ResearchPreview.Bar::close).toList());
        assertEquals(List.of(107.0, 108.0, 109.0, 110.0, 111.0),
                p.lastBars().stream().map(ResearchPreview.Bar::close).toList());
        assertEquals(53.5, p.lastBars().get(0).adjClose());
        assertEquals(0, p.problemCount());
        assertEquals(Map.of(), p.problemsByCode());
        assertEquals(List.of(), p.duplicateDates());
        assertEquals(2, p.requests());
    }

    @Test
    void theProviderReceivesTheEffectivePeriod() {
        service.preview("SPY", LocalDate.of(1995, 1, 1), LocalDate.of(2030, 1, 1));
        assertEquals(LocalDate.of(2000, 1, 3), provider.received.start());
        assertEquals(LocalDate.of(2026, 12, 1), provider.received.end());
    }

    @Test
    void fewBarsAppearInBothEdgesAndNoBarGivesNoDate() {
        provider.bars = days(3);
        ResearchPreview three = service.preview("SPY", null, null);
        assertEquals(3, three.firstBars().size());
        assertEquals(3, three.lastBars().size());

        provider.bars = List.of();
        ResearchPreview none = service.preview("SPY", null, null);
        assertEquals(0, none.barCount());
        assertNull(none.firstDate());
        assertNull(none.lastDate());
        assertEquals(List.of(), none.firstBars());
    }

    @Test
    void problemsAreCountedByCodeAndListed() {
        List<ResearchBar> bars = days(4);
        bars.get(1).setOpen(0.0);                                        // NON_POSITIVE_PRICE (+ OPEN_BELOW_LOW)
        bars.get(3).setAdjClose(1000.0);                                 // CLOSE_ABOVE_HIGH
        bars.get(3).setVolume(-5.0);                                     // NEGATIVE_VOLUME
        provider.bars = bars;

        ResearchPreview p = service.preview("SPY", null, null);

        assertEquals(4, p.problemCount());
        assertEquals(2, p.barsWithProblems());
        assertEquals(List.of(BarProblemCode.NON_POSITIVE_PRICE, BarProblemCode.OPEN_BELOW_LOW,
                BarProblemCode.CLOSE_ABOVE_HIGH, BarProblemCode.NEGATIVE_VOLUME),
                List.copyOf(p.problemsByCode().keySet()));
        assertEquals(1, p.problemsByCode().get(BarProblemCode.CLOSE_ABOVE_HIGH));
        assertEquals(LocalDate.of(2020, 1, 2), p.problems().get(0).date());
        assertEquals(LocalDate.of(2020, 1, 4), p.problems().get(3).date());
        assertFalse(p.problemsTruncated());
    }

    @Test
    void theProblemListIsCappedButTheCountIsComplete() {
        List<ResearchBar> bars = days(ResearchPreviewService.MAX_PROBLEMS + 20);
        bars.forEach(b -> b.setSplitFactor(0.0));                         // un probleme par barre
        provider.bars = bars;

        ResearchPreview p = service.preview("SPY", null, null);

        assertEquals(ResearchPreviewService.MAX_PROBLEMS + 20, p.problemCount());
        assertEquals(ResearchPreviewService.MAX_PROBLEMS, p.problems().size());
        assertTrue(p.problemsTruncated());
        assertEquals(ResearchPreviewService.MAX_PROBLEMS + 20,
                p.problemsByCode().get(BarProblemCode.NON_POSITIVE_SPLIT_FACTOR));
    }

    @Test
    void duplicateDatesAreReported() {
        List<ResearchBar> bars = new ArrayList<>(days(3));
        bars.add(1, bar(LocalDate.of(2020, 1, 1), 99));
        provider.bars = bars;
        assertEquals(List.of(LocalDate.of(2020, 1, 1)), service.preview("SPY", null, null).duplicateDates());
    }

    @Test
    void symbolIsFoundWhateverTheCaseAndMayContainASlash() {
        provider.bars = days(1);
        assertEquals("BTC/USD", service.preview(" btc/usd ", null, null).symbol());
        // crypto : la fin est la veille en UTC
        assertEquals(LocalDate.of(2026, 12, 1), provider.received.end());
    }

    @Test
    void anUnknownSymbolGives404AndABlankOne400() {
        when(instruments.findBySymbol("XYZ")).thenReturn(Optional.empty());
        assertThrows(NotFoundException.class, () -> service.preview("XYZ", null, null));
        assertThrows(IllegalArgumentException.class, () -> service.preview("  ", null, null));
        assertEquals(0, provider.calls);
    }

    @Test
    void anInvalidPeriodGives400WithoutCall() {
        assertThrows(IllegalArgumentException.class,
                () -> service.preview("SPY", LocalDate.of(2021, 2, 1), LocalDate.of(2021, 1, 1)));
        assertEquals(0, provider.calls);
    }

    @Test
    void aConfigurationProblemStopsBeforeAnyCall() {
        provider.problem = "Clé absente";
        ResearchSourceException e = assertThrows(ResearchSourceException.class,
                () -> service.preview("SPY", null, null));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.status());
        assertEquals("Clé absente", e.getMessage());
        assertEquals(0, provider.calls);
    }

    @Test
    void thePreviewOnlyReadsTheInstrumentBySymbol() {
        provider.bars = days(5);
        service.preview("SPY", null, null);
        verify(instruments).findBySymbol("SPY");
        verifyNoMoreInteractions(instruments);                          // aucune ecriture, aucune autre lecture
    }
}
