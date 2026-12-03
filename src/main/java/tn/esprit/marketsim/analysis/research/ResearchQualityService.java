package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import tn.esprit.marketsim.agent.realdata.MarketSeries;
import tn.esprit.marketsim.agent.realdata.MarketSeriesRepository;
import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.research.ResearchQuality.Capped;
import tn.esprit.marketsim.analysis.research.ResearchQuality.CrossCheck;
import tn.esprit.marketsim.analysis.research.ResearchQuality.Dividend;
import tn.esprit.marketsim.analysis.research.ResearchQuality.ExtremeMove;
import tn.esprit.marketsim.analysis.research.ResearchQuality.FrozenRun;
import tn.esprit.marketsim.analysis.research.ResearchQuality.Gaps;
import tn.esprit.marketsim.analysis.research.ResearchQuality.OpenJump;
import tn.esprit.marketsim.analysis.research.ResearchQuality.Split;
import tn.esprit.marketsim.common.NotFoundException;

/**
 * Module 3, donnees de recherche : rapport de qualite, calcule sur les barres EN BASE (lecture seule). Les
 * controles sont dans {@link ResearchQuality}.
 *
 * <p>Calendrier de reference des actions et ETF : les dates de {@value #REFERENCE_SYMBOL} (bourse americaine).
 * SPY lui-meme est controle contre les dates des autres instruments actions.
 *
 * <p>Controle croise pour les instruments lies a un actif de l'application (AAPL, BTC/USD) : lecture de
 * market_series (cache Yahoo du module 6) par son depot, sans passer par {@code MarketDataService.series()}, qui
 * retelechargerait et reecrirait le cache s'il est ancien. Rien n'est jamais ecrit dans market_series.
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class ResearchQualityService {

    static final String REFERENCE_SYMBOL = "SPY";
    static final String CROSS_CHECK_NOTE = "Lecture seule de market_series (cache Yahoo du module 6), jamais "
            + "modifié. Yahoo et Tiingo n'ajustent pas les dividendes de la même façon, et un dividende ou une "
            + "division postérieurs au téléchargement du cache décalent tout son historique ajusté : un écart n'est "
            + "pas forcément une erreur. Rien n'est corrigé.";

    private final ResearchInstrumentRepository instruments;
    private final ResearchBarRepository bars;
    private final MarketSeriesRepository marketSeries;

    /**
     * Rapport complet d'un instrument.
     *
     * @param calendarReference calendrier utilise pour les jours manquants, ou null s'il n'a pas pu l'etre
     * @param missingDays       jours de la reference absents de l'instrument
     * @param extraDays         jours de l'instrument absents de la reference (actions et ETF)
     * @param extremeThreshold  seuil des variations extremes (fraction)
     * @param openJumpThreshold seuil des sauts cloture -> ouverture du lendemain, ou null hors calendrier 7 j/7
     * @param openJumps         sauts cloture -> ouverture du lendemain, ou null hors calendrier 7 j/7 (pour les
     *                          actions, un ecart d'une seance a l'autre est normal)
     * @param crossCheck        controle croise avec market_series, ou null si l'instrument n'est lie a aucun actif
     */
    public record Report(String symbol, String name, ResearchCategory category, ProviderRoute route,
                         boolean volumeRelevant, LocalDate minStartDate, int barCount, LocalDate firstDate,
                         LocalDate lastDate, String calendarReference, Capped<LocalDate> missingDays,
                         Capped<LocalDate> extraDays, double extremeThreshold, Capped<ExtremeMove> extremeMoves,
                         Double openJumpThreshold, Capped<OpenJump> openJumps, Capped<FrozenRun> frozenRuns,
                         Capped<LocalDate> zeroVolumeDays, int missingVolumeCount, Capped<Dividend> dividends,
                         Capped<Split> splits, CrossCheck crossCheck, List<String> notes) {
    }

    /**
     * Une ligne du rapport global.
     *
     * @param openJumps sauts cloture -> ouverture du lendemain, ou null hors calendrier 7 j/7
     */
    public record Summary(String symbol, ResearchCategory category, int barCount, LocalDate firstDate,
                          LocalDate lastDate, String calendarReference, int missingDays, int extraDays,
                          int extremeMoves, Integer openJumps, int frozenRuns, int zeroVolumeDays, int dividends,
                          int splits, Double crossCheckMedianGap, Double crossCheckMaxGap) {

        static Summary of(Report r) {
            return new Summary(r.symbol(), r.category(), r.barCount(), r.firstDate(), r.lastDate(),
                    r.calendarReference(), r.missingDays().total(), r.extraDays().total(), r.extremeMoves().total(),
                    r.openJumps() == null ? null : r.openJumps().total(),
                    r.frozenRuns().total(), r.zeroVolumeDays().total(), r.dividends().total(), r.splits().total(),
                    r.crossCheck() == null ? null : r.crossCheck().medianGap(),
                    r.crossCheck() == null ? null : r.crossCheck().maxGap());
        }
    }

    /** Calendrier de reference : SPY (null s'il n'est pas au catalogue) et ses dates en base. */
    private record Reference(ResearchInstrument spy, List<LocalDate> spyDates) {
    }

    /** Une ligne par instrument du catalogue, dans l'ordre des symboles. */
    public List<Summary> overview() {
        Reference reference = reference();
        return instruments.findAll(Sort.by("symbol")).stream()
                .map(i -> Summary.of(build(i, reference)))
                .toList();
    }

    /** @throws NotFoundException symbole absent du catalogue (404) */
    public Report report(String symbol) {
        String wanted = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
        ResearchInstrument instrument = instruments.findBySymbol(wanted)
                .orElseThrow(() -> new NotFoundException("« " + wanted + " » n'est pas dans le catalogue de "
                        + "recherche du module 3."));
        return build(instrument, reference());
    }

    /** Un instrument et ses barres, triees par date (ex. les barres figees d'un instantane). */
    public record InstrumentBars(ResearchInstrument instrument, List<ResearchBar> bars) {
    }

    /**
     * Resume de qualite de barres donnees, par exemple celles d'un instantane au moment du gel, dans l'ordre des
     * symboles. Calendrier de reference : les barres SPY donnees ; si SPY n'en fait pas partie, ses dates en base
     * jusqu'a la coupure. SPY lui-meme est controle contre les autres instruments actions donnes.
     */
    public List<Summary> summaries(List<InstrumentBars> given, LocalDate cutoff) {
        ResearchInstrument spy = instruments.findBySymbol(REFERENCE_SYMBOL).orElse(null);
        List<LocalDate> spyDates = given.stream().filter(g -> isSame(spy, g.instrument())).findFirst()
                .map(g -> g.bars().stream().map(ResearchBar::getDate).toList())
                .orElseGet(() -> spy == null ? List.of()
                        : bars.findDates(spy).stream().filter(d -> !d.isAfter(cutoff)).toList());
        Reference reference = new Reference(spy, spyDates);
        return given.stream()
                .sorted(java.util.Comparator.comparing(g -> g.instrument().getSymbol()))
                .map(g -> Summary.of(build(g.instrument(), g.bars(), reference, () -> given.stream()
                        .filter(o -> o.instrument().getRoute() == ProviderRoute.EQUITY
                                && !isSame(o.instrument(), g.instrument()))
                        .flatMap(o -> o.bars().stream().map(ResearchBar::getDate))
                        .distinct().toList())))
                .toList();
    }

    private static boolean isSame(ResearchInstrument a, ResearchInstrument b) {
        return a != null && b != null && a.getId() != null && a.getId().equals(b.getId());
    }

    private Reference reference() {
        ResearchInstrument spy = instruments.findBySymbol(REFERENCE_SYMBOL).orElse(null);
        return new Reference(spy, spy == null ? List.of() : bars.findDates(spy));
    }

    /** Rapport sur les barres en base de l'instrument. */
    private Report build(ResearchInstrument instrument, Reference reference) {
        return build(instrument, bars.findByInstrumentOrderByDateAsc(instrument), reference,
                () -> bars.findDatesOfOtherInstruments(ProviderRoute.EQUITY, instrument));
    }

    /**
     * @param list              barres de l'instrument, triees par date
     * @param otherEquityDates  dates des autres instruments actions (seulement pour controler SPY lui-meme)
     */
    private Report build(ResearchInstrument instrument, List<ResearchBar> list, Reference reference,
                         java.util.function.Supplier<List<LocalDate>> otherEquityDates) {
        List<LocalDate> dates = list.stream().map(ResearchBar::getDate).toList();
        List<String> notes = new ArrayList<>();
        if (list.isEmpty()) {
            notes.add("Aucune barre en base : importer l'instrument.");
        }

        String calendar;
        List<LocalDate> missing;
        List<LocalDate> extra = List.of();
        boolean crypto = instrument.getRoute() == ProviderRoute.CRYPTO;
        if (crypto) {
            calendar = "tous les jours (7 j/7)";
            missing = ResearchQuality.missingCalendarDays(dates);
        } else if (isSame(reference.spy(), instrument)) {
            calendar = "SPY sert de référence : dates présentes chez un autre instrument actions mais absentes de SPY";
            missing = ResearchQuality.extraAgainst(otherEquityDates.get(), dates);
        } else if (reference.spyDates().isEmpty()) {
            calendar = null;
            missing = List.of();
            notes.add("SPY n'a pas encore de barres en base : jours manquants non calculés.");
        } else {
            calendar = REFERENCE_SYMBOL;
            missing = ResearchQuality.missingAgainst(dates, reference.spyDates());
            extra = ResearchQuality.extraAgainst(dates, reference.spyDates());
        }

        double threshold = crypto ? ResearchQuality.CRYPTO_EXTREME : ResearchQuality.EQUITY_EXTREME;
        boolean allDays = instrument.getCalendar() == TradingCalendar.ALL_DAYS;
        Capped<OpenJump> openJumps = allDays
                ? Capped.of(ResearchQuality.openJumps(list, ResearchQuality.OPEN_JUMP_THRESHOLD)) : null;
        if (!instrument.isVolumeRelevant()) {
            notes.add("Volume non pertinent pour cet instrument : les jours à volume nul sont donnés pour "
                    + "information.");
        }
        CrossCheck cross = instrument.getAppSymbol() == null ? null : crossCheck(instrument.getAppSymbol(), list);

        return new Report(instrument.getSymbol(), instrument.getName(), instrument.getCategory(),
                instrument.getRoute(), instrument.isVolumeRelevant(), instrument.getMinStartDate(), list.size(),
                dates.isEmpty() ? null : dates.get(0), dates.isEmpty() ? null : dates.get(dates.size() - 1),
                calendar, Capped.of(missing), Capped.of(extra), threshold,
                Capped.of(ResearchQuality.extremeMoves(list, threshold)),
                allDays ? ResearchQuality.OPEN_JUMP_THRESHOLD : null, openJumps,
                Capped.of(ResearchQuality.frozenRuns(list, ResearchQuality.FROZEN_MIN_BARS)),
                Capped.of(ResearchQuality.zeroVolumeDays(list)), ResearchQuality.missingVolumeCount(list),
                Capped.of(ResearchQuality.dividends(list)), Capped.of(ResearchQuality.splits(list)), cross, notes);
    }

    /** Controle croise avec market_series (lecture seule). */
    private CrossCheck crossCheck(String appSymbol, List<ResearchBar> list) {
        MarketSeries stored = marketSeries.findBySymbol(appSymbol).orElse(null);
        if (stored == null || stored.getData() == null || stored.getData().isBlank()) {
            return new CrossCheck(appSymbol, null, null, 0, null, null, null, null, null,
                    "Aucune série en cache dans market_series pour " + appSymbol + " : contrôle impossible.");
        }
        PriceSeries other = PriceSeries.decode(stored.getSymbol(), stored.getSource(), stored.getData());
        Gaps g = ResearchQuality.gaps(list, other.dates(), other.closes());
        return new CrossCheck(appSymbol, stored.getSource(), stored.getFetchedAt(), g.commonDates(), g.median(),
                g.max(), g.maxDate(), g.last(), g.lastDate(), CROSS_CHECK_NOTE);
    }
}
