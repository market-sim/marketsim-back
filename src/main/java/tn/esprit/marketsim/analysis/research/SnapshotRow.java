package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;

/**
 * Module 3, donnees de recherche : une barre reduite aux champs de l'empreinte d'un instantane
 * ({@link SnapshotHash}). Construite en Java depuis research_bar, ou directement par une requete sur
 * research_snapshot_bar ({@code select new ...SnapshotRow(...)}).
 */
public record SnapshotRow(String symbol, LocalDate date, Double open, Double high, Double low, Double close,
                          Double volume, Double adjOpen, Double adjHigh, Double adjLow, Double adjClose,
                          Double adjVolume, Double dividendCash, Double splitFactor, ResearchProvider source) {

    static SnapshotRow of(String symbol, ResearchBar b) {
        return new SnapshotRow(symbol, b.getDate(), b.getOpen(), b.getHigh(), b.getLow(), b.getClose(), b.getVolume(),
                b.getAdjOpen(), b.getAdjHigh(), b.getAdjLow(), b.getAdjClose(), b.getAdjVolume(), b.getDividendCash(),
                b.getSplitFactor(), b.getSource());
    }

    /** Ligne canonique de l'empreinte (sans le saut de ligne). */
    String line() {
        return symbol + ';' + date + ';' + text(open) + ';' + text(high) + ';' + text(low) + ';' + text(close) + ';'
                + text(volume) + ';' + text(adjOpen) + ';' + text(adjHigh) + ';' + text(adjLow) + ';'
                + text(adjClose) + ';' + text(adjVolume) + ';' + text(dividendCash) + ';' + text(splitFactor) + ';'
                + (source == null ? "" : source.name());
    }

    private static String text(Double value) {
        return value == null ? "" : Double.toString(value);
    }
}
