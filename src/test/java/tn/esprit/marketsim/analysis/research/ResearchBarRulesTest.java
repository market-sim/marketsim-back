package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static tn.esprit.marketsim.analysis.research.BarProblemCode.CLOSE_ABOVE_HIGH;
import static tn.esprit.marketsim.analysis.research.BarProblemCode.CLOSE_BELOW_LOW;
import static tn.esprit.marketsim.analysis.research.BarProblemCode.HIGH_BELOW_LOW;
import static tn.esprit.marketsim.analysis.research.BarProblemCode.MISSING_VALUE;
import static tn.esprit.marketsim.analysis.research.BarProblemCode.NEGATIVE_DIVIDEND;
import static tn.esprit.marketsim.analysis.research.BarProblemCode.NEGATIVE_VOLUME;
import static tn.esprit.marketsim.analysis.research.BarProblemCode.NON_FINITE_VALUE;
import static tn.esprit.marketsim.analysis.research.BarProblemCode.NON_POSITIVE_PRICE;
import static tn.esprit.marketsim.analysis.research.BarProblemCode.NON_POSITIVE_SPLIT_FACTOR;
import static tn.esprit.marketsim.analysis.research.BarProblemCode.OPEN_ABOVE_HIGH;
import static tn.esprit.marketsim.analysis.research.BarProblemCode.OPEN_BELOW_LOW;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Regles de validite d'une barre : cas valides, puis chaque cas invalide, sur les prix bruts et ajustes,
 * et la tolerance relative de 1e-9 reservee aux prix ajustes.
 */
class ResearchBarRulesTest {

    /** Barre valide : prix bruts, prix ajustes (x 0,498), volumes, ni dividende ni division ce jour-la. */
    static ResearchBar validBar() {
        ResearchBar b = new ResearchBar();
        b.setDate(LocalDate.of(2020, 3, 2));
        b.setOpen(100.0);
        b.setHigh(110.0);
        b.setLow(95.0);
        b.setClose(105.0);
        b.setVolume(1_000_000.0);
        b.setAdjOpen(49.8);
        b.setAdjHigh(54.78);
        b.setAdjLow(47.31);
        b.setAdjClose(52.29);
        b.setAdjVolume(2_000_000.0);
        b.setDividendCash(0.0);
        b.setSplitFactor(1.0);
        b.setSource(ResearchProvider.TIINGO);
        b.setImportedAt(LocalDateTime.of(2026, 12, 2, 10, 0));
        return b;
    }

    private static List<BarProblemCode> codes(ResearchBar bar) {
        return ResearchBarRules.problems(bar).stream().map(BarProblem::code).toList();
    }

    /** Les huit prix d'une barre, avec leur modificateur. */
    static Stream<Arguments> priceFields() {
        return Stream.of(
                Arguments.of("ouverture brute", (BiConsumer<ResearchBar, Double>) ResearchBar::setOpen),
                Arguments.of("plus haut brut", (BiConsumer<ResearchBar, Double>) ResearchBar::setHigh),
                Arguments.of("plus bas brut", (BiConsumer<ResearchBar, Double>) ResearchBar::setLow),
                Arguments.of("clôture brute", (BiConsumer<ResearchBar, Double>) ResearchBar::setClose),
                Arguments.of("ouverture ajustée", (BiConsumer<ResearchBar, Double>) ResearchBar::setAdjOpen),
                Arguments.of("plus haut ajusté", (BiConsumer<ResearchBar, Double>) ResearchBar::setAdjHigh),
                Arguments.of("plus bas ajusté", (BiConsumer<ResearchBar, Double>) ResearchBar::setAdjLow),
                Arguments.of("clôture ajustée", (BiConsumer<ResearchBar, Double>) ResearchBar::setAdjClose));
    }

    /** Remplace les quatre prix bruts ou les quatre prix ajustes. */
    private static void setPrices(ResearchBar b, boolean adjusted, double open, double high, double low, double close) {
        if (adjusted) {
            b.setAdjOpen(open);
            b.setAdjHigh(high);
            b.setAdjLow(low);
            b.setAdjClose(close);
        } else {
            b.setOpen(open);
            b.setHigh(high);
            b.setLow(low);
            b.setClose(close);
        }
    }

    // ----- cas valides -----

    @Test
    void validBarHasNoProblem() {
        assertEquals(List.of(), ResearchBarRules.problems(validBar()));
    }

    @Test
    void volumesMayBeAbsentOrZero() {
        ResearchBar b = validBar();
        b.setVolume(null);
        b.setAdjVolume(null);
        assertEquals(List.of(), codes(b));
        b.setVolume(0.0);
        b.setAdjVolume(0.0);
        assertEquals(List.of(), codes(b));
    }

    @Test
    void boundsAreInclusive() {
        // seance sans mouvement : ouverture = plus haut = plus bas = cloture
        ResearchBar b = validBar();
        setPrices(b, false, 100, 100, 100, 100);
        setPrices(b, true, 49.8, 49.8, 49.8, 49.8);
        assertEquals(List.of(), codes(b));
        // ouverture au plus bas, cloture au plus haut
        setPrices(b, false, 95, 110, 95, 110);
        setPrices(b, true, 47.31, 54.78, 47.31, 54.78);
        assertEquals(List.of(), codes(b));
    }

    @Test
    void dividendAndSplitDayIsValid() {
        ResearchBar b = validBar();
        b.setDividendCash(0.82);
        b.setSplitFactor(4.0);
        assertEquals(List.of(), codes(b));
        b.setSplitFactor(0.1);                                          // regroupement d'actions (1 pour 10)
        assertEquals(List.of(), codes(b));
    }

    @Test
    void cryptoBarCopiesRawPricesIntoAdjusted() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 2, 10, 0);
        ResearchBar b = ResearchBar.crypto(null, LocalDate.of(2024, 3, 9), 68_000.12345678, 69_100.5, 67_850.25,
                68_313.27, 1234.56789, ResearchProvider.TIINGO, now);
        assertEquals(b.getOpen(), b.getAdjOpen());
        assertEquals(b.getHigh(), b.getAdjHigh());
        assertEquals(b.getLow(), b.getAdjLow());
        assertEquals(b.getClose(), b.getAdjClose());
        assertEquals(b.getVolume(), b.getAdjVolume());
        assertEquals(0.0, b.getDividendCash());
        assertEquals(1.0, b.getSplitFactor());
        assertEquals(ResearchProvider.TIINGO, b.getSource());
        assertEquals(now, b.getImportedAt());
        assertEquals(List.of(), codes(b));
    }

    // ----- prix -----

    @ParameterizedTest(name = "{0}")
    @MethodSource("priceFields")
    void zeroOrNegativePriceIsReported(String field, BiConsumer<ResearchBar, Double> setter) {
        for (double value : new double[] { 0.0, -1.0 }) {
            ResearchBar b = validBar();
            setter.accept(b, value);
            List<BarProblemCode> found = codes(b);
            // un prix nul peut aussi casser l'ordre des prix : on ne compte ici que NON_POSITIVE_PRICE
            assertEquals(1, found.stream().filter(c -> c == NON_POSITIVE_PRICE).count(), field + " = " + value);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("priceFields")
    void missingPriceIsReportedWithoutCheckingOrder(String field, BiConsumer<ResearchBar, Double> setter) {
        ResearchBar b = validBar();
        setter.accept(b, null);
        assertEquals(List.of(MISSING_VALUE), codes(b));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("priceFields")
    void nonFinitePriceIsReported(String field, BiConsumer<ResearchBar, Double> setter) {
        for (double value : new double[] { Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY }) {
            ResearchBar b = validBar();
            setter.accept(b, value);
            assertEquals(List.of(NON_FINITE_VALUE), codes(b), field + " = " + value);
        }
    }

    /** Prix en desordre (ouverture, plus haut, plus bas, cloture) et problemes attendus, pour chaque jeu de prix. */
    static Stream<Arguments> disorderedPrices() {
        Stream.Builder<Arguments> cases = Stream.builder();
        for (boolean adjusted : new boolean[] { false, true }) {
            cases.add(Arguments.of(adjusted, 94.0, 110.0, 95.0, 105.0, List.of(OPEN_BELOW_LOW)));
            cases.add(Arguments.of(adjusted, 111.0, 110.0, 95.0, 105.0, List.of(OPEN_ABOVE_HIGH)));
            cases.add(Arguments.of(adjusted, 100.0, 110.0, 95.0, 94.0, List.of(CLOSE_BELOW_LOW)));
            cases.add(Arguments.of(adjusted, 100.0, 110.0, 95.0, 111.0, List.of(CLOSE_ABOVE_HIGH)));
            // plus haut et plus bas inverses : l'ouverture et la cloture depassent forcement l'un des deux
            cases.add(Arguments.of(adjusted, 100.0, 94.0, 95.0, 100.0,
                    List.of(HIGH_BELOW_LOW, OPEN_ABOVE_HIGH, CLOSE_ABOVE_HIGH)));
        }
        return cases.build();
    }

    @ParameterizedTest(name = "ajustés={0} : O={1} H={2} B={3} C={4}")
    @MethodSource("disorderedPrices")
    void disorderedPricesAreReported(boolean adjusted, double open, double high, double low, double close,
            List<BarProblemCode> expected) {
        ResearchBar b = validBar();
        setPrices(b, adjusted, open, high, low, close);
        List<BarProblem> problems = ResearchBarRules.problems(b);
        assertEquals(expected, problems.stream().map(BarProblem::code).toList());
        String set = adjusted ? "prix ajustés" : "prix bruts";
        problems.forEach(p -> assertTrue(p.message().startsWith(set), p.message()));
    }

    // ----- tolerance des prix ajustes -----

    @Test
    void adjustedRoundingGapWithinToleranceIsAccepted() {
        ResearchBar b = validBar();
        b.setAdjClose(54.78 * (1 + 5e-10));                             // cloture a peine au-dessus du plus haut
        b.setAdjLow(49.8 * (1 + 5e-10));                                // plus bas a peine au-dessus de l'ouverture
        assertTrue(b.getAdjClose() > b.getAdjHigh() && b.getAdjLow() > b.getAdjOpen(), "l'ecart existe bien");
        assertEquals(List.of(), codes(b));
    }

    @Test
    void sameGapOnRawPricesIsReported() {
        ResearchBar b = validBar();
        b.setClose(110.0 * (1 + 5e-10));
        b.setLow(100.0 * (1 + 5e-10));
        assertEquals(List.of(OPEN_BELOW_LOW, CLOSE_ABOVE_HIGH), codes(b));
    }

    @Test
    void adjustedGapBeyondToleranceIsReported() {
        ResearchBar b = validBar();
        b.setAdjClose(54.78 * (1 + 1e-8));
        assertEquals(List.of(CLOSE_ABOVE_HIGH), codes(b));
    }

    @Test
    void atMostIsStrictWithoutToleranceAndRelativeWithIt() {
        assertTrue(ResearchBarRules.atMost(1.0, 1.0, 0));
        assertFalse(ResearchBarRules.atMost(Math.nextUp(1.0), 1.0, 0));
        assertTrue(ResearchBarRules.atMost(100 * (1 + 5e-10), 100, 1e-9));
        assertFalse(ResearchBarRules.atMost(100 * (1 + 2e-9), 100, 1e-9));
        // relative : le meme ecart absolu passe sur un grand prix, pas sur un petit
        assertTrue(ResearchBarRules.atMost(50_000 + 1e-5, 50_000, 1e-9));
        assertFalse(ResearchBarRules.atMost(0.5 + 1e-5, 0.5, 1e-9));
    }

    // ----- volumes, dividende, division -----

    @Test
    void negativeVolumeIsReported() {
        ResearchBar b = validBar();
        b.setVolume(-1.0);
        List<BarProblem> raw = ResearchBarRules.problems(b);
        assertEquals(List.of(NEGATIVE_VOLUME), raw.stream().map(BarProblem::code).toList());
        assertTrue(raw.get(0).message().startsWith("volume brut"));

        b = validBar();
        b.setAdjVolume(-0.5);
        List<BarProblem> adjusted = ResearchBarRules.problems(b);
        assertEquals(List.of(NEGATIVE_VOLUME), adjusted.stream().map(BarProblem::code).toList());
        assertTrue(adjusted.get(0).message().startsWith("volume ajusté"));
    }

    @Test
    void nonFiniteVolumeIsReported() {
        ResearchBar b = validBar();
        b.setVolume(Double.NaN);
        b.setAdjVolume(Double.POSITIVE_INFINITY);
        assertEquals(List.of(NON_FINITE_VALUE, NON_FINITE_VALUE), codes(b));
    }

    @ParameterizedTest
    @ValueSource(doubles = { 0.0, -2.0 })
    void zeroOrNegativeSplitFactorIsReported(double factor) {
        ResearchBar b = validBar();
        b.setSplitFactor(factor);
        assertEquals(List.of(NON_POSITIVE_SPLIT_FACTOR), codes(b));
    }

    @Test
    void negativeDividendIsReported() {
        ResearchBar b = validBar();
        b.setDividendCash(-0.01);
        assertEquals(List.of(NEGATIVE_DIVIDEND), codes(b));
    }

    @Test
    void missingOrNonFiniteDividendAndSplitFactorAreReported() {
        ResearchBar b = validBar();
        b.setDividendCash(null);
        b.setSplitFactor(null);
        assertEquals(List.of(MISSING_VALUE, MISSING_VALUE), codes(b));
        b.setDividendCash(Double.NaN);
        b.setSplitFactor(Double.POSITIVE_INFINITY);
        assertEquals(List.of(NON_FINITE_VALUE, NON_FINITE_VALUE), codes(b));
    }

    // ----- plusieurs problemes -----

    @Test
    void allProblemsAreListedInOrderWithAMessage() {
        ResearchBar b = validBar();
        b.setOpen(0.0);                                                 // nul, donc aussi sous le plus bas
        b.setAdjVolume(-1.0);
        b.setDividendCash(-1.0);
        b.setSplitFactor(0.0);
        List<BarProblem> problems = ResearchBarRules.problems(b);
        assertEquals(List.of(NON_POSITIVE_PRICE, OPEN_BELOW_LOW, NEGATIVE_VOLUME, NEGATIVE_DIVIDEND,
                NON_POSITIVE_SPLIT_FACTOR), problems.stream().map(BarProblem::code).toList());
        problems.forEach(p -> assertFalse(p.message().isBlank()));
    }
}
