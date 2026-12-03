package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Module 3, donnees de recherche : controles de qualite d'une serie de barres en base (fonctions pures). Rien
 * n'est corrige ni supprime : chaque anomalie est seulement signalee, pour etre expliquee (vrai evenement de
 * marche ou probleme de donnees).
 *
 * <ul>
 *   <li>Jours manquants : actions et ETF par rapport au calendrier de reference (les dates de SPY) pendant la
 *       vie de l'instrument ; crypto par rapport a tous les jours. Jours « en trop » : dates absentes de la
 *       reference.</li>
 *   <li>Variations extremes : rendement ajuste d'une barre a la suivante au-dela de {@value #EQUITY_EXTREME}
 *       (actions, ETF) ou {@value #CRYPTO_EXTREME} (crypto), en valeur absolue.</li>
 *   <li>Sauts cloture -> ouverture du lendemain au-dela de {@value #OPEN_JUMP_THRESHOLD}, pour les instruments au
 *       calendrier 7 jours sur 7 : le marche ne ferme pas, l'ouverture d'un jour doit donc etre tres proche de la
 *       cloture de la veille (pour les actions, un ecart d'une seance a l'autre est normal).</li>
 *   <li>Prix figes : au moins {@value #FROZEN_MIN_BARS} barres de suite avec la meme cloture brute (avec 2, un ETF
 *       cote a 2 decimales donnerait trop de faux signaux).</li>
 *   <li>Volumes nuls ou absents, dividendes, divisions.</li>
 *   <li>Controle croise des clotures ajustees avec une autre source (market_series) : ecart relatif
 *       {@code |nous - autre| / autre} sur les dates communes.</li>
 * </ul>
 */
public final class ResearchQuality {

    public static final double EQUITY_EXTREME = 0.25;
    public static final double CRYPTO_EXTREME = 0.40;
    /** Seuil des sauts entre la cloture d'un jour et l'ouverture du lendemain (instruments 7 jours sur 7). */
    public static final double OPEN_JUMP_THRESHOLD = 0.05;
    public static final int FROZEN_MIN_BARS = 3;
    /** Longueur maximale d'une liste dans le rapport (le total reste exact). */
    public static final int MAX_LISTED = 500;

    private ResearchQuality() {
    }

    /** Liste coupee a {@value #MAX_LISTED} elements, avec le total exact. */
    public record Capped<T>(int total, List<T> items) {

        static <T> Capped<T> of(List<T> all) {
            return new Capped<>(all.size(), all.size() <= MAX_LISTED ? List.copyOf(all)
                    : List.copyOf(all.subList(0, MAX_LISTED)));
        }

        public boolean truncated() {
            return total > items.size();
        }
    }

    /** Variation ajustee d'une barre a la suivante ({@code change} en fraction : 0.3 = +30 %). */
    public record ExtremeMove(LocalDate date, LocalDate previousDate, double previousAdjClose, double adjClose,
                              double change) {
    }

    /** Suite de barres consecutives avec la meme cloture brute. */
    public record FrozenRun(LocalDate from, LocalDate to, int bars, double close) {
    }

    /**
     * Ecart entre la cloture ajustee d'un jour et l'ouverture ajustee du lendemain ({@code change} en fraction :
     * 0.08 = ouverture 8 % au-dessus de la cloture de la veille).
     */
    public record OpenJump(LocalDate previousDate, LocalDate date, double previousClose, double open, double change) {
    }

    public record Dividend(LocalDate date, double amount) {
    }

    public record Split(LocalDate date, double factor) {
    }

    /**
     * Controle croise avec une autre source, en lecture seule.
     *
     * @param medianGap ecart relatif median des clotures ajustees sur les dates communes (0.01 = 1 %)
     * @param lastGap   ecart a la derniere date commune
     */
    public record CrossCheck(String appSymbol, String source, LocalDateTime fetchedAt, int commonDates,
                             Double medianGap, Double maxGap, LocalDate maxGapDate, Double lastGap,
                             LocalDate lastCommonDate, String note) {
    }

    /** Ecarts sur les dates communes (sans source ni note). */
    public record Gaps(int commonDates, Double median, Double max, LocalDate maxDate, Double last,
                       LocalDate lastDate) {
    }

    // ----- calendrier -----

    /** Dates de la reference, entre la premiere et la derniere date de la serie, absentes de la serie. */
    public static List<LocalDate> missingAgainst(List<LocalDate> dates, List<LocalDate> reference) {
        if (dates.isEmpty()) {
            return List.of();
        }
        LocalDate first = dates.get(0);
        LocalDate last = dates.get(dates.size() - 1);
        Set<LocalDate> own = new HashSet<>(dates);
        return reference.stream()
                .filter(d -> !d.isBefore(first) && !d.isAfter(last) && !own.contains(d))
                .sorted().toList();
    }

    /** Dates de la serie, entre la premiere et la derniere date de la reference, absentes de la reference. */
    public static List<LocalDate> extraAgainst(List<LocalDate> dates, List<LocalDate> reference) {
        if (reference.isEmpty()) {
            return List.of();
        }
        LocalDate first = reference.stream().min(LocalDate::compareTo).orElseThrow();
        LocalDate last = reference.stream().max(LocalDate::compareTo).orElseThrow();
        Set<LocalDate> ref = new HashSet<>(reference);
        return dates.stream()
                .filter(d -> !d.isBefore(first) && !d.isAfter(last) && !ref.contains(d))
                .sorted().toList();
    }

    /** Jours du calendrier (7 jours sur 7) entre la premiere et la derniere date, absents de la serie. */
    public static List<LocalDate> missingCalendarDays(List<LocalDate> dates) {
        if (dates.isEmpty()) {
            return List.of();
        }
        Set<LocalDate> own = new HashSet<>(dates);
        List<LocalDate> missing = new ArrayList<>();
        for (LocalDate d = dates.get(0); !d.isAfter(dates.get(dates.size() - 1)); d = d.plusDays(1)) {
            if (!own.contains(d)) {
                missing.add(d);
            }
        }
        return missing;
    }

    // ----- prix et volumes -----

    /** Rendements ajustes d'une barre a la suivante au-dela du seuil (valeur absolue). Barres triees par date. */
    public static List<ExtremeMove> extremeMoves(List<ResearchBar> bars, double threshold) {
        List<ExtremeMove> moves = new ArrayList<>();
        for (int i = 1; i < bars.size(); i++) {
            double previous = bars.get(i - 1).getAdjClose();
            double current = bars.get(i).getAdjClose();
            double change = current / previous - 1;
            if (Math.abs(change) > threshold) {
                moves.add(new ExtremeMove(bars.get(i).getDate(), bars.get(i - 1).getDate(), previous, current, change));
            }
        }
        return moves;
    }

    /**
     * Sauts entre la cloture ajustee d'un jour et l'ouverture ajustee du lendemain au-dela du seuil (valeur
     * absolue). Seules deux barres de jours calendaires consecutifs sont comparees : un jour manquant est deja
     * signale par les jours manquants. Barres triees par date.
     */
    public static List<OpenJump> openJumps(List<ResearchBar> bars, double threshold) {
        List<OpenJump> jumps = new ArrayList<>();
        for (int i = 1; i < bars.size(); i++) {
            ResearchBar previous = bars.get(i - 1);
            ResearchBar current = bars.get(i);
            if (!current.getDate().equals(previous.getDate().plusDays(1))) {
                continue;
            }
            double change = current.getAdjOpen() / previous.getAdjClose() - 1;
            if (Math.abs(change) > threshold) {
                jumps.add(new OpenJump(previous.getDate(), current.getDate(), previous.getAdjClose(),
                        current.getAdjOpen(), change));
            }
        }
        return jumps;
    }

    /** Suites d'au moins {@code minBars} barres consecutives a la meme cloture brute. Barres triees par date. */
    public static List<FrozenRun> frozenRuns(List<ResearchBar> bars, int minBars) {
        List<FrozenRun> runs = new ArrayList<>();
        int start = 0;
        for (int i = 1; i <= bars.size(); i++) {
            boolean same = i < bars.size() && bars.get(i).getClose().equals(bars.get(start).getClose());
            if (!same) {
                int length = i - start;
                if (length >= minBars) {
                    runs.add(new FrozenRun(bars.get(start).getDate(), bars.get(i - 1).getDate(), length,
                            bars.get(start).getClose()));
                }
                start = i;
            }
        }
        return runs;
    }

    /** Dates ou le volume brut vaut 0. */
    public static List<LocalDate> zeroVolumeDays(List<ResearchBar> bars) {
        return bars.stream().filter(b -> b.getVolume() != null && b.getVolume() == 0.0).map(ResearchBar::getDate)
                .toList();
    }

    /** Nombre de barres sans volume brut. */
    public static int missingVolumeCount(List<ResearchBar> bars) {
        return (int) bars.stream().filter(b -> b.getVolume() == null).count();
    }

    public static List<Dividend> dividends(List<ResearchBar> bars) {
        return bars.stream().filter(b -> b.getDividendCash() > 0)
                .map(b -> new Dividend(b.getDate(), b.getDividendCash())).toList();
    }

    public static List<Split> splits(List<ResearchBar> bars) {
        return bars.stream().filter(b -> b.getSplitFactor() != 1.0)
                .map(b -> new Split(b.getDate(), b.getSplitFactor())).toList();
    }

    // ----- controle croise -----

    /**
     * Ecarts relatifs entre nos clotures ajustees et celles d'une autre source, sur les dates communes.
     *
     * @param otherDates  dates de l'autre source
     * @param otherCloses clotures ajustees de l'autre source, dans le meme ordre
     */
    public static Gaps gaps(List<ResearchBar> bars, LocalDate[] otherDates, double[] otherCloses) {
        Map<LocalDate, Double> ours = new HashMap<>();
        for (ResearchBar b : bars) {
            ours.put(b.getDate(), b.getAdjClose());
        }
        List<Double> values = new ArrayList<>();
        Double max = null;
        LocalDate maxDate = null;
        Double last = null;
        LocalDate lastDate = null;
        for (int i = 0; i < otherDates.length; i++) {
            Double our = ours.get(otherDates[i]);
            if (our == null || otherCloses[i] <= 0) {
                continue;
            }
            double gap = Math.abs(our - otherCloses[i]) / otherCloses[i];
            values.add(gap);
            if (max == null || gap > max) {
                max = gap;
                maxDate = otherDates[i];
            }
            if (lastDate == null || otherDates[i].isAfter(lastDate)) {
                lastDate = otherDates[i];
                last = gap;
            }
        }
        return new Gaps(values.size(), median(values), max, maxDate, last, lastDate);
    }

    /** Mediane (moyenne des deux valeurs du milieu pour un nombre pair) ; null si vide. */
    static Double median(List<Double> values) {
        if (values.isEmpty()) {
            return null;
        }
        double[] sorted = values.stream().mapToDouble(Double::doubleValue).toArray();
        Arrays.sort(sorted);
        int mid = sorted.length / 2;
        return sorted.length % 2 == 1 ? sorted[mid] : (sorted[mid - 1] + sorted[mid]) / 2;
    }
}
