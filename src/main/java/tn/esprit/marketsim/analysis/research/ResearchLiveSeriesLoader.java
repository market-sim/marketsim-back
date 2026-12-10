package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/**
 * Module 3, filtre IA (phase 7) : barres de recherche ACTUELLES d'un actif de l'application (table
 * {@code research_bar}, lecture seule), en prix ajustes, au meme format que les instantanes ({@link SnapshotSeries},
 * sans instantane). L'actif est retrouve par le symbole de l'instrument ou par son symbole lie dans l'application
 * ({@code appSymbol}), sans tenir compte des majuscules ; jamais par un id.
 */
@Component
@RequiredArgsConstructor
public class ResearchLiveSeriesLoader {

    private final ResearchInstrumentRepository instruments;
    private final ResearchBarRepository bars;

    /** Instrument et ses barres actuelles. */
    public record Live(ResearchInstrument instrument, SnapshotSeries series) {

        public LocalDate firstDate() {
            return series.size() == 0 ? null : series.dates()[0];
        }

        public LocalDate lastDate() {
            return series.size() == 0 ? null : series.dates()[series.size() - 1];
        }
    }

    /** Instrument de recherche d'un actif de l'application : symbole identique d'abord, puis symbole lie. */
    @Transactional(readOnly = true)
    public Optional<ResearchInstrument> instrument(String appSymbol) {
        String wanted = appSymbol == null ? "" : appSymbol.trim().toUpperCase(Locale.ROOT);
        if (wanted.isEmpty()) {
            return Optional.empty();
        }
        List<ResearchInstrument> all = instruments.findAll().stream()
                .sorted(Comparator.comparing(ResearchInstrument::getSymbol)).toList();
        Optional<ResearchInstrument> bySymbol = all.stream()
                .filter(i -> i.getSymbol() != null && i.getSymbol().equalsIgnoreCase(wanted)).findFirst();
        if (bySymbol.isPresent()) {
            return bySymbol;
        }
        return all.stream().filter(i -> i.getAppSymbol() != null && i.getAppSymbol().equalsIgnoreCase(wanted))
                .findFirst();
    }

    /** Barres actuelles de l'actif ; vide s'il n'a pas d'instrument de recherche ou aucune barre. */
    @Transactional(readOnly = true)
    public Optional<Live> load(String appSymbol) {
        Optional<ResearchInstrument> found = instrument(appSymbol);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        ResearchInstrument instrument = found.get();
        List<ResearchBar> list = bars.findByInstrumentOrderByDateAsc(instrument);
        if (list.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new Live(instrument, toSeries(instrument, list)));
    }

    /** Barres triees par date -> serie en prix ajustes (fonction pure, comme {@link SnapshotSeriesLoader#toSeries}). */
    static SnapshotSeries toSeries(ResearchInstrument instrument, List<ResearchBar> list) {
        int n = list.size();
        LocalDate[] dates = new LocalDate[n];
        double[] open = new double[n];
        double[] high = new double[n];
        double[] low = new double[n];
        double[] close = new double[n];
        double[] volume = new double[n];
        for (int i = 0; i < n; i++) {
            ResearchBar b = list.get(i);
            dates[i] = b.getDate();
            open[i] = b.getAdjOpen();
            high[i] = b.getAdjHigh();
            low[i] = b.getAdjLow();
            close[i] = b.getAdjClose();
            volume[i] = b.getAdjVolume() == null ? Double.NaN : b.getAdjVolume();
        }
        return new SnapshotSeries(null, null, null, instrument.getSymbol(), instrument.getRoute(), dates, open, high,
                low, close, volume);
    }
}
