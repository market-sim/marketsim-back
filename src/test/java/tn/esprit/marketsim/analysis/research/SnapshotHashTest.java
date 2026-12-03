package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

/** Empreinte d'un instantane (fonctions pures) : independante de l'ordre, sensible a chaque champ. */
class SnapshotHashTest {

    private static SnapshotRow row(String symbol, String date, double adjClose) {
        return new SnapshotRow(symbol, LocalDate.parse(date), 100.0, 110.0, 95.0, 105.0, 1000.0, 50.0, 55.0, 47.5,
                adjClose, 2000.0, 0.0, 1.0, ResearchProvider.TIINGO);
    }

    private static List<SnapshotRow> sample() {
        return List.of(row("AAPL", "2020-01-02", 52.5), row("AAPL", "2020-01-03", 52.25),
                row("BTC/USD", "2020-01-01", 7200.5), row("SPY", "2020-01-02", 300.125),
                row("SPY", "2020-01-03", 299.0));
    }

    @Test
    void theHashDoesNotDependOnTheInsertionOrder() {
        String reference = SnapshotHash.of(sample());
        Random random = new Random(42);
        for (int i = 0; i < 20; i++) {
            List<SnapshotRow> shuffled = new ArrayList<>(sample());
            Collections.shuffle(shuffled, random);
            assertEquals(reference, SnapshotHash.of(shuffled));
        }
        List<SnapshotRow> reversed = new ArrayList<>(sample());
        Collections.reverse(reversed);
        assertEquals(reference, SnapshotHash.of(reversed));
    }

    @Test
    void changingAnyFieldChangesTheHash() {
        String reference = SnapshotHash.of(sample());
        List<SnapshotRow> changed = new ArrayList<>(sample());
        SnapshotRow r = changed.get(1);
        // ajuste modifie au dernier chiffre (prix reajuste apres un dividende)
        changed.set(1, new SnapshotRow(r.symbol(), r.date(), r.open(), r.high(), r.low(), r.close(), r.volume(),
                r.adjOpen(), r.adjHigh(), r.adjLow(), Math.nextUp(r.adjClose()), r.adjVolume(), r.dividendCash(),
                r.splitFactor(), r.source()));
        assertNotEquals(reference, SnapshotHash.of(changed));

        changed = new ArrayList<>(sample());
        changed.set(1, new SnapshotRow(r.symbol(), r.date(), r.open(), r.high(), r.low(), r.close(), null,
                r.adjOpen(), r.adjHigh(), r.adjLow(), r.adjClose(), r.adjVolume(), r.dividendCash(),
                r.splitFactor(), r.source()));
        assertNotEquals(reference, SnapshotHash.of(changed), "volume absent ≠ volume present");

        changed = new ArrayList<>(sample());
        changed.set(1, new SnapshotRow(r.symbol(), r.date().plusDays(1), r.open(), r.high(), r.low(), r.close(),
                r.volume(), r.adjOpen(), r.adjHigh(), r.adjLow(), r.adjClose(), r.adjVolume(), r.dividendCash(),
                r.splitFactor(), r.source()));
        assertNotEquals(reference, SnapshotHash.of(changed));

        assertNotEquals(reference, SnapshotHash.of(sample().subList(0, 4)), "une barre en moins");
    }

    @Test
    void theCanonicalLineListsEveryFieldInOrder() {
        SnapshotRow r = new SnapshotRow("BTC/USD", LocalDate.parse("2020-01-01"), 7200.5, 7250.0, 7100.0, 7210.25,
                null, 7200.5, 7250.0, 7100.0, 7210.25, null, 0.0, 1.0, ResearchProvider.TIINGO);
        assertEquals("BTC/USD;2020-01-01;7200.5;7250.0;7100.0;7210.25;;7200.5;7250.0;7100.0;7210.25;;0.0;1.0;TIINGO",
                r.line());
        assertEquals("0.30000000000000004", Double.toString(0.1 + 0.2), "pleine precision, sans arrondi");
    }

    @Test
    void anEmptySnapshotHasTheHashOfAnEmptyText() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", SnapshotHash.of(List.of()));
    }
}
