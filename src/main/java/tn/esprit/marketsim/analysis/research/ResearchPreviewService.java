package tn.esprit.marketsim.analysis.research;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import tn.esprit.marketsim.common.NotFoundException;

/**
 * Module 3, donnees de recherche : apercu d'un telechargement, en LECTURE SEULE. Le service lit l'instrument du
 * catalogue, demande les barres au fournisseur, les controle avec {@link ResearchBarRules} et resume le tout.
 * Il n'ecrit rien : il ne depend d'aucun depot de barres et ne lit les instruments que par leur symbole.
 * L'enregistrement en base viendra a l'etape 3.
 */
@Service
public class ResearchPreviewService {

    static final int EDGE_BARS = 5;
    static final int MAX_PROBLEMS = 100;
    static final int MAX_DUPLICATE_DATES = 20;

    private final ResearchInstrumentRepository instruments;
    private final Map<ResearchProvider, ResearchDataProvider> providers = new EnumMap<>(ResearchProvider.class);
    private final Clock clock;

    @Autowired
    public ResearchPreviewService(ResearchInstrumentRepository instruments, List<ResearchDataProvider> providers) {
        this(instruments, providers, Clock.systemDefaultZone());
    }

    ResearchPreviewService(ResearchInstrumentRepository instruments, List<ResearchDataProvider> providers,
                           Clock clock) {
        this.instruments = instruments;
        providers.forEach(p -> this.providers.put(p.provider(), p));
        this.clock = clock;
    }

    /**
     * @param symbol symbole du catalogue de recherche (ex. SPY, BTC/USD), sans tenir compte des majuscules
     * @param from   debut demande, ou null (2000-01-03)
     * @param to     fin demandee, ou null (veille du jour en cours)
     * @throws NotFoundException        symbole absent du catalogue (404)
     * @throws IllegalArgumentException periode invalide ou vide (400)
     * @throws ResearchSourceException  fournisseur non configure, injoignable ou en erreur
     */
    public ResearchPreview preview(String symbol, LocalDate from, LocalDate to) {
        String wanted = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
        if (wanted.isEmpty()) {
            throw new IllegalArgumentException("Symbole manquant (ex. SPY ou BTC/USD).");
        }
        ResearchInstrument instrument = instruments.findBySymbol(wanted)
                .orElseThrow(() -> new NotFoundException("« " + wanted + " » n'est pas dans le catalogue de "
                        + "recherche du module 3."));
        ResearchDataProvider provider = providers.get(instrument.getProvider());
        if (provider == null) {
            throw ResearchSourceException.unavailable("Aucun fournisseur disponible pour " + instrument.getProvider()
                    + ".");
        }
        String problem = provider.configurationProblem();
        if (problem != null) {
            throw ResearchSourceException.unavailable(problem);
        }
        ResearchPeriod period = ResearchPeriod.resolve(instrument, from, to, clock.instant());
        ResearchDataProvider.Download download = provider.dailyBars(instrument, period);
        return summarize(instrument, from, to, period, download, LocalDateTime.now(clock));
    }

    /** Resume d'un telechargement (fonction pure). */
    static ResearchPreview summarize(ResearchInstrument instrument, LocalDate requestedFrom, LocalDate requestedTo,
                                     ResearchPeriod period, ResearchDataProvider.Download download,
                                     LocalDateTime fetchedAt) {
        List<ResearchBar> bars = download.bars();
        int count = bars.size();

        Map<BarProblemCode, Integer> byCode = new EnumMap<>(BarProblemCode.class);
        List<ResearchPreview.Problem> problems = new ArrayList<>();
        int problemCount = 0;
        int barsWithProblems = 0;
        Set<LocalDate> seen = new HashSet<>();
        Set<LocalDate> duplicates = new TreeSet<>();
        for (ResearchBar bar : bars) {
            if (!seen.add(bar.getDate())) {
                duplicates.add(bar.getDate());
            }
            List<BarProblem> found = ResearchBarRules.problems(bar);
            if (!found.isEmpty()) {
                barsWithProblems++;
            }
            for (BarProblem p : found) {
                problemCount++;
                byCode.merge(p.code(), 1, Integer::sum);
                if (problems.size() < MAX_PROBLEMS) {
                    problems.add(new ResearchPreview.Problem(bar.getDate(), p.code(), p.message()));
                }
            }
        }

        return new ResearchPreview(instrument.getSymbol(), instrument.getName(), instrument.getProvider(),
                instrument.getProviderTicker(), instrument.getRoute(), requestedFrom, requestedTo, period.start(),
                period.end(), count, count == 0 ? null : bars.get(0).getDate(),
                count == 0 ? null : bars.get(count - 1).getDate(),
                bars.subList(0, Math.min(EDGE_BARS, count)).stream().map(ResearchPreview.Bar::of).toList(),
                bars.subList(Math.max(0, count - EDGE_BARS), count).stream().map(ResearchPreview.Bar::of).toList(),
                problemCount, barsWithProblems, new LinkedHashMap<>(byCode), problems, problemCount > problems.size(),
                duplicates.stream().limit(MAX_DUPLICATE_DATES).toList(), download.requests(), fetchedAt);
    }
}
