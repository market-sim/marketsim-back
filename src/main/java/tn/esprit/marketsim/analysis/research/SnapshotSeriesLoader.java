package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotService.InstrumentSummary;
import tn.esprit.marketsim.common.NotFoundException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, donnees de recherche : lit un instrument d'un instantane fige (lecture seule), en prix ajustes,
 * tries par date ({@link SnapshotSeries}).
 */
@Component
@RequiredArgsConstructor
public class SnapshotSeriesLoader {

    private final ResearchSnapshotRepository snapshots;
    private final ResearchSnapshotBarRepository snapshotBars;
    private final ResearchInstrumentRepository instruments;
    private final JsonMapper json;

    /** Instantane, ou 404. */
    @Transactional(readOnly = true)
    public ResearchSnapshot snapshot(Long id) {
        return snapshots.findById(id)
                .orElseThrow(() -> new NotFoundException("Instantané de recherche introuvable : " + id));
    }

    /** Symboles de l'instantane, dans l'ordre alphabetique. */
    @Transactional(readOnly = true)
    public List<String> symbols(ResearchSnapshot snapshot) {
        return Arrays.stream(json.readValue(snapshot.getInstrumentsJson(), InstrumentSummary[].class))
                .map(InstrumentSummary::symbol).sorted().toList();
    }

    /**
     * @param symbol symbole, sans tenir compte des majuscules
     * @throws NotFoundException instantane introuvable, ou instrument absent de l'instantane (404)
     */
    @Transactional(readOnly = true)
    public SnapshotSeries load(Long snapshotId, String symbol) {
        return load(snapshot(snapshotId), symbol);
    }

    @Transactional(readOnly = true)
    public SnapshotSeries load(ResearchSnapshot snapshot, String symbol) {
        String wanted = symbol == null ? "" : symbol.trim();
        String found = symbols(snapshot).stream().filter(s -> s.equalsIgnoreCase(wanted)).findFirst().orElse(null);
        ResearchInstrument instrument = found == null ? null : instruments.findBySymbol(found).orElse(null);
        if (instrument == null) {
            throw new NotFoundException("« " + wanted + " » n'est pas dans l'instantané « " + snapshot.getName()
                    + " ».");
        }
        return toSeries(snapshot, instrument, snapshotBars.findBySnapshotAndInstrumentOrderByDateAsc(snapshot,
                instrument));
    }

    /** Barres triees par date -> serie en prix ajustes (fonction pure). */
    static SnapshotSeries toSeries(ResearchSnapshot snapshot, ResearchInstrument instrument,
                                   List<ResearchSnapshotBar> bars) {
        int n = bars.size();
        LocalDate[] dates = new LocalDate[n];
        double[] open = new double[n];
        double[] high = new double[n];
        double[] low = new double[n];
        double[] close = new double[n];
        double[] volume = new double[n];
        for (int i = 0; i < n; i++) {
            ResearchSnapshotBar b = bars.get(i);
            dates[i] = b.getDate();
            open[i] = b.getAdjOpen();
            high[i] = b.getAdjHigh();
            low[i] = b.getAdjLow();
            close[i] = b.getAdjClose();
            volume[i] = b.getAdjVolume() == null ? Double.NaN : b.getAdjVolume();
        }
        return new SnapshotSeries(snapshot.getId(), snapshot.getName(), snapshot.getSha256(), instrument.getSymbol(),
                instrument.getRoute(), dates, open, high, low, close, volume);
    }
}
