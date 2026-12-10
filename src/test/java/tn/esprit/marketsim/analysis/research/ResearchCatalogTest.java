package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

/** Catalogue du pilote : les 14 instruments et leurs reglages, sans base de donnees. */
class ResearchCatalogTest {

    private static Map<String, ResearchInstrument> bySymbol() {
        return ResearchCatalog.pilot().stream()
                .collect(Collectors.toMap(ResearchInstrument::getSymbol, Function.identity()));
    }

    @Test
    void pilotHasTheFourteenInstrumentsOnce() {
        List<String> symbols = ResearchCatalog.pilot().stream().map(ResearchInstrument::getSymbol).toList();
        assertEquals(List.of("SPY", "QQQ", "IWM", "EEM", "TLT", "GLD", "DBC", "FXE",
                "AAPL", "MSFT", "JPM", "XOM", "JNJ", "BTC/USD"), symbols);
        assertEquals(14, symbols.stream().distinct().count());
    }

    @Test
    void bitcoinUsesTheCryptoRoute() {
        ResearchInstrument btc = bySymbol().get("BTC/USD");
        assertEquals(ResearchCategory.CRYPTO, btc.getCategory());
        assertEquals(ProviderRoute.CRYPTO, btc.getRoute());
        assertEquals("btcusd", btc.getProviderTicker());
        assertEquals(TradingCalendar.ALL_DAYS, btc.getCalendar());
        assertFalse(btc.isVolumeRelevant());
        assertEquals("BTC/USD", btc.getAppSymbol());
    }

    @Test
    void etfsAndStocksUseTheEquityRoute() {
        List<ResearchInstrument> equities = ResearchCatalog.pilot().stream()
                .filter(i -> !i.getSymbol().equals("BTC/USD")).toList();
        assertEquals(8, equities.stream().filter(i -> i.getCategory() == ResearchCategory.ETF).count());
        assertEquals(5, equities.stream().filter(i -> i.getCategory() == ResearchCategory.STOCK).count());
        for (ResearchInstrument i : equities) {
            assertEquals(ProviderRoute.EQUITY, i.getRoute(), i.getSymbol());
            assertEquals(TradingCalendar.TRADING_DAYS, i.getCalendar(), i.getSymbol());
            assertEquals(i.getSymbol(), i.getProviderTicker(), i.getSymbol());
            assertTrue(i.isVolumeRelevant(), i.getSymbol());
        }
    }

    @Test
    void onlyAaplAndBitcoinAreLinkedToAnAppAsset() {
        Map<String, ResearchInstrument> all = bySymbol();
        assertEquals("AAPL", all.get("AAPL").getAppSymbol());
        assertEquals("BTC/USD", all.get("BTC/USD").getAppSymbol());
        all.values().stream()
                .filter(i -> !i.getSymbol().equals("AAPL") && !i.getSymbol().equals("BTC/USD"))
                .forEach(i -> assertNull(i.getAppSymbol(), i.getSymbol()));
    }

    @Test
    void everyInstrumentIsActiveTiingoAndWithoutDatesYet() {
        for (ResearchInstrument i : ResearchCatalog.pilot()) {
            assertEquals(ResearchProvider.TIINGO, i.getProvider(), i.getSymbol());
            assertTrue(i.isActive(), i.getSymbol());
            assertNull(i.getFirstDate(), i.getSymbol());
            assertNull(i.getLastDate(), i.getSymbol());
            assertNull(i.getId(), i.getSymbol());
            // textes remplis et dans la taille des colonnes
            assertTrue(!i.getName().isBlank() && i.getName().length() <= 100, i.getSymbol());
            assertTrue(!i.getRepresents().isBlank() && i.getRepresents().length() <= 120, i.getSymbol());
            assertTrue(i.getSymbol().length() <= 32 && i.getProviderTicker().length() <= 32, i.getSymbol());
        }
    }

    @Test
    void onlyBitcoinHasAMinimumStartDate() {
        Map<String, ResearchInstrument> all = bySymbol();
        assertEquals(LocalDate.of(2019, 1, 1), all.get("BTC/USD").getMinStartDate());
        assertEquals(ResearchCatalog.BITCOIN_MIN_START, all.get("BTC/USD").getMinStartDate());
        all.values().stream().filter(i -> !i.getSymbol().equals("BTC/USD"))
                .forEach(i -> assertNull(i.getMinStartDate(), i.getSymbol()));
    }

    @Test
    void bitcoinDownloadsStartOn2019_01_01() {
        ResearchInstrument btc = bySymbol().get("BTC/USD");
        java.time.Instant now = java.time.Instant.parse("2026-12-03T12:00:00Z");
        assertEquals(LocalDate.of(2019, 1, 1), ResearchPeriod.resolve(btc, null, null, now).start());
        assertEquals(LocalDate.of(2019, 1, 1),
                ResearchPeriod.resolve(btc, LocalDate.of(2015, 1, 1), null, now).start());
        assertEquals(LocalDate.of(2021, 3, 1),
                ResearchPeriod.resolve(btc, LocalDate.of(2021, 3, 1), null, now).start());
        assertEquals(LocalDate.of(2000, 1, 3), ResearchPeriod.resolve(bySymbol().get("SPY"), null, null, now).start());
    }

    @Test
    void pilotReturnsNewEntitiesAtEachCall() {
        assertNotSame(ResearchCatalog.pilot().get(0), ResearchCatalog.pilot().get(0));
    }

    @Test
    void extendedHasTheTwentySixNewInstrumentsOnce() {
        List<String> symbols = ResearchCatalog.extended().stream().map(ResearchInstrument::getSymbol).toList();
        assertEquals(List.of("XLB", "XLE", "XLF", "XLI", "XLK", "XLP", "XLU", "XLV", "XLY",
                "EWJ", "EWG", "EWU", "EWC", "FXI", "EWZ", "IEF", "LQD", "HYG", "TIP", "SLV", "USO", "DBA",
                "INTC", "MCD", "MO", "C"), symbols);
        assertEquals(26, symbols.stream().distinct().count());
        List<String> pilot = ResearchCatalog.pilot().stream().map(ResearchInstrument::getSymbol).toList();
        symbols.forEach(s -> assertFalse(pilot.contains(s), s + " est déjà un instrument du pilote"));
    }

    @Test
    void extendedInstrumentsAreEtfsAndStocksOnTheEquityRouteWithoutLinkOrMinimumStart() {
        List<ResearchInstrument> extended = ResearchCatalog.extended();
        assertEquals(22, extended.stream().filter(i -> i.getCategory() == ResearchCategory.ETF).count());
        assertEquals(4, extended.stream().filter(i -> i.getCategory() == ResearchCategory.STOCK).count());
        for (ResearchInstrument i : extended) {
            assertEquals(ProviderRoute.EQUITY, i.getRoute(), i.getSymbol());
            assertEquals(TradingCalendar.TRADING_DAYS, i.getCalendar(), i.getSymbol());
            assertEquals(i.getSymbol(), i.getProviderTicker(), i.getSymbol());
            assertEquals(ResearchProvider.TIINGO, i.getProvider(), i.getSymbol());
            assertTrue(i.isVolumeRelevant() && i.isActive(), i.getSymbol());
            assertNull(i.getAppSymbol(), i.getSymbol());
            assertNull(i.getMinStartDate(), i.getSymbol());
            assertTrue(!i.getName().isBlank() && i.getName().length() <= 100, i.getSymbol());
            assertTrue(!i.getRepresents().isBlank() && i.getRepresents().length() <= 120, i.getSymbol());
        }
    }

    @Test
    void substitutesAreDbbThenUngOnTheEquityRoute() {
        List<ResearchInstrument> substitutes = ResearchCatalog.substitutes();
        assertEquals(List.of("DBB", "UNG"), substitutes.stream().map(ResearchInstrument::getSymbol).toList());
        for (ResearchInstrument i : substitutes) {
            assertEquals(ResearchCategory.ETF, i.getCategory(), i.getSymbol());
            assertEquals(ProviderRoute.EQUITY, i.getRoute(), i.getSymbol());
            assertEquals(TradingCalendar.TRADING_DAYS, i.getCalendar(), i.getSymbol());
            assertEquals(i.getSymbol(), i.getProviderTicker(), i.getSymbol());
            assertTrue(i.isVolumeRelevant() && i.isActive(), i.getSymbol());
            assertNull(i.getAppSymbol(), i.getSymbol());
            assertNull(i.getMinStartDate(), i.getSymbol());
        }
    }

    @Test
    void allIsThePilotThenTheExtendedTestThenTheSubstitutes() {
        List<String> all = ResearchCatalog.all().stream().map(ResearchInstrument::getSymbol).toList();
        assertEquals(42, all.size());
        assertEquals(42, all.stream().distinct().count());
        assertEquals("SPY", all.get(0));
        assertEquals("BTC/USD", all.get(13));
        assertEquals("XLB", all.get(14));
        assertEquals("C", all.get(39));
        assertEquals(List.of("DBB", "UNG"), all.subList(40, 42));
    }

    @Test
    void requestedStartIsTheThirdOfJanuary2000() {
        assertEquals(LocalDate.of(2000, 1, 3), ResearchCatalog.REQUESTED_START);
    }
}
