package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.Arrays;

import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.Prices;

/**
 * Module 3, donnees de recherche : un instrument d'un instantane fige, en prix AJUSTES (convention du CLAUDE.md :
 * tous les calculs sur les prix ajustes des divisions et des dividendes), tries par date. Un volume absent vaut
 * {@code NaN}. Pret pour les variables explicatives (etape 7) ; pour le moteur de backtest, {@link #closeSeries()}.
 *
 * @param snapshotSha256 empreinte de l'instantane d'origine (tracabilite des resultats)
 */
public record SnapshotSeries(Long snapshotId, String snapshotName, String snapshotSha256, String symbol,
                             ProviderRoute route, LocalDate[] dates, double[] adjOpen, double[] adjHigh,
                             double[] adjLow, double[] adjClose, double[] adjVolume) {

    public int size() {
        return dates.length;
    }

    /**
     * Serie du moteur : dates et clotures AJUSTEES seulement, arrondies a 6 decimales par {@link Prices#normalized},
     * exactement comme les cours d'un backtest de l'application.
     */
    public PriceSeries closeSeries() {
        return Prices.normalized(PriceSeries.of(symbol, "TIINGO (instantané " + snapshotName + ")",
                Arrays.asList(dates), Arrays.stream(adjClose).boxed().toList()));
    }
}
