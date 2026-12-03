package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Sort;

import tn.esprit.marketsim.agent.realdata.MarketSeries;
import tn.esprit.marketsim.agent.realdata.MarketSeriesRepository;
import tn.esprit.marketsim.analysis.research.ResearchQualityService.Report;
import tn.esprit.marketsim.analysis.research.ResearchQualityService.Summary;
import tn.esprit.marketsim.common.NotFoundException;

/**
 * Rapport de qualite : calendrier de reference SPY, crypto 7 j/7, controle croise avec market_series en lecture
 * seule. Depots simules : ni base ni reseau, valeurs inventees.
 */
class ResearchQualityServiceTest {

    private ResearchInstrumentRepository instruments;
    private ResearchBarRepository bars;
    private MarketSeriesRepository marketSeries;
    private ResearchQualityService service;

    private final ResearchInstrument spy = instrument(1, "SPY", ProviderRoute.EQUITY, null);
    private final ResearchInstrument aapl = instrument(2, "AAPL", ProviderRoute.EQUITY, "AAPL");
    private final ResearchInstrument btc = instrument(3, "BTC/USD", ProviderRoute.CRYPTO, "BTC/USD");

    private static ResearchInstrument instrument(long id, String symbol, ProviderRoute route, String appSymbol) {
        boolean crypto = route == ProviderRoute.CRYPTO;
        ResearchInstrument i = ResearchInstrument.of(symbol, symbol, crypto ? ResearchCategory.CRYPTO
                : ResearchCategory.STOCK, ResearchProvider.TIINGO, symbol, route,
                crypto ? TradingCalendar.ALL_DAYS : TradingCalendar.TRADING_DAYS, !crypto, "Test", appSymbol);
        i.setId(id);
        return i;
    }

    private static LocalDate d(String text) {
        return LocalDate.parse(text);
    }

    private static List<ResearchBar> bars(String... datesAndAdjCloses) {
        List<ResearchBar> list = new ArrayList<>();
        for (String item : datesAndAdjCloses) {
            String[] parts = item.split("=");
            double adj = Double.parseDouble(parts[1]);
            list.add(ResearchQualityTest.bar(parts[0], adj * 2, adj));
        }
        return list;
    }

    @BeforeEach
    void setUp() {
        instruments = mock(ResearchInstrumentRepository.class);
        bars = mock(ResearchBarRepository.class);
        marketSeries = mock(MarketSeriesRepository.class);
        service = new ResearchQualityService(instruments, bars, marketSeries);

        when(instruments.findBySymbol("SPY")).thenReturn(Optional.of(spy));
        when(instruments.findBySymbol("AAPL")).thenReturn(Optional.of(aapl));
        when(instruments.findBySymbol("BTC/USD")).thenReturn(Optional.of(btc));
        when(instruments.findAll(any(Sort.class))).thenReturn(List.of(aapl, btc, spy));

        // SPY : 04, 05, 06 et 08 janvier 2021 (le 07 manque chez SPY mais existe chez AAPL)
        when(bars.findDates(spy)).thenReturn(List.of(d("2021-01-04"), d("2021-01-05"), d("2021-01-06"),
                d("2021-01-08")));
        when(bars.findByInstrumentOrderByDateAsc(spy)).thenReturn(bars("2021-01-04=100", "2021-01-05=101",
                "2021-01-06=102", "2021-01-08=103"));
        when(bars.findDatesOfOtherInstruments(ProviderRoute.EQUITY, spy)).thenReturn(List.of(d("2021-01-04"),
                d("2021-01-05"), d("2021-01-06"), d("2021-01-07"), d("2021-01-08")));
        // AAPL : manque le 05 (jour SPY), a le 07 (absent de SPY) ; +30 % le 08
        when(bars.findByInstrumentOrderByDateAsc(aapl)).thenReturn(bars("2021-01-04=100", "2021-01-06=100",
                "2021-01-07=100", "2021-01-08=130"));
        // BTC : le 02/01 manque
        when(bars.findByInstrumentOrderByDateAsc(btc)).thenReturn(bars("2021-01-01=30000", "2021-01-03=31000",
                "2021-01-04=32000"));
    }

    private void cachedSeries(String symbol, String data) {
        MarketSeries row = new MarketSeries();
        row.setSymbol(symbol);
        row.setSource("YAHOO");
        row.setData(data);
        row.setFetchedAt(LocalDateTime.of(2026, 11, 19, 15, 46));
        when(marketSeries.findBySymbol(symbol)).thenReturn(Optional.of(row));
    }

    @Test
    void equitiesAreCheckedAgainstTheSpyCalendar() {
        Report r = service.report("aapl");

        assertEquals("SPY", r.calendarReference());
        assertEquals(List.of(d("2021-01-05")), r.missingDays().items());
        assertEquals(List.of(d("2021-01-07")), r.extraDays().items());
        assertEquals(1, r.extremeMoves().total());
        assertEquals(d("2021-01-08"), r.extremeMoves().items().get(0).date());
        assertEquals(ResearchQuality.EQUITY_EXTREME, r.extremeThreshold());
        assertEquals(4, r.barCount());
        assertEquals(d("2021-01-04"), r.firstDate());
        assertEquals(d("2021-01-08"), r.lastDate());
        // AAPL : 100 trois fois de suite en ajuste, mais les clotures brutes (200) aussi : prix fige signale
        assertEquals(1, r.frozenRuns().total());
        // jours de bourse : un ecart d'une seance a l'autre est normal, sauts cloture -> ouverture non controles
        assertNull(r.openJumpThreshold());
        assertNull(r.openJumps());
    }

    @Test
    void spyIsCheckedAgainstTheOtherEquityInstruments() {
        Report r = service.report("SPY");
        assertTrue(r.calendarReference().startsWith("SPY sert de référence"));
        assertEquals(List.of(d("2021-01-07")), r.missingDays().items());
        assertEquals(0, r.extraDays().total());
        assertNull(r.crossCheck(), "SPY n'est lie a aucun actif");
    }

    @Test
    void cryptoMissingDaysUseEveryCalendarDay() {
        Report r = service.report("BTC/USD");
        assertEquals(List.of(d("2021-01-02")), r.missingDays().items());
        assertEquals(ResearchQuality.CRYPTO_EXTREME, r.extremeThreshold());
        // 7 j/7 : sauts cloture -> ouverture controles (03 -> 04 : +3,2 %, sous le seuil ; 01 -> 03 non compare)
        assertEquals(ResearchQuality.OPEN_JUMP_THRESHOLD, r.openJumpThreshold());
        assertEquals(0, r.openJumps().total());
        assertTrue(r.notes().stream().anyMatch(n -> n.startsWith("Volume non pertinent")));
    }

    @Test
    void withoutSpyBarsMissingDaysAreNotComputed() {
        when(bars.findDates(spy)).thenReturn(List.of());
        Report r = service.report("AAPL");
        assertNull(r.calendarReference());
        assertEquals(0, r.missingDays().total());
        assertTrue(r.notes().contains("SPY n'a pas encore de barres en base : jours manquants non calculés."));
    }

    @Test
    void crossCheckReadsMarketSeriesOnly() {
        // Yahoo : 2 % de plus le 04, identique le 06, 10 % de moins le 08 ; le 05 n'est pas chez nous
        cachedSeries("AAPL", "2021-01-04,102.0\n2021-01-05,101.0\n2021-01-06,100.0\n2021-01-08,144.444444");

        Report r = service.report("AAPL");

        assertEquals(3, r.crossCheck().commonDates());
        assertEquals("YAHOO", r.crossCheck().source());
        assertEquals(2.0 / 102, r.crossCheck().medianGap(), 1e-12);
        assertEquals(d("2021-01-08"), r.crossCheck().maxGapDate());
        assertEquals(d("2021-01-08"), r.crossCheck().lastCommonDate());
        assertEquals(ResearchQualityService.CROSS_CHECK_NOTE, r.crossCheck().note());
        verify(marketSeries).findBySymbol("AAPL");
        verifyNoMoreInteractions(marketSeries);                          // aucune ecriture dans market_series
    }

    @Test
    void withoutCachedSeriesTheCrossCheckSaysSo() {
        when(marketSeries.findBySymbol("BTC/USD")).thenReturn(Optional.empty());
        Report r = service.report("BTC/USD");
        assertEquals(0, r.crossCheck().commonDates());
        assertTrue(r.crossCheck().note().contains("contrôle impossible"));
    }

    @Test
    void theOverviewHasOneLinePerInstrument() {
        when(marketSeries.findBySymbol(any())).thenReturn(Optional.empty());
        List<Summary> overview = service.overview();
        assertEquals(List.of("AAPL", "BTC/USD", "SPY"), overview.stream().map(Summary::symbol).toList());
        Summary aaplLine = overview.get(0);
        assertEquals(1, aaplLine.missingDays());
        assertEquals(1, aaplLine.extraDays());
        assertEquals(1, aaplLine.extremeMoves());
        assertNull(aaplLine.openJumps());
        assertEquals(0, overview.get(1).openJumps());
        assertNull(overview.get(2).crossCheckMedianGap());
    }

    @Test
    void anUnknownSymbolGives404() {
        when(instruments.findBySymbol("XYZ")).thenReturn(Optional.empty());
        assertThrows(NotFoundException.class, () -> service.report("XYZ"));
    }
}
