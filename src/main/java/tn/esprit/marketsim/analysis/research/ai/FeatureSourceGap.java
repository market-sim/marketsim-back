package tn.esprit.marketsim.analysis.research.ai;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Module 3, filtre IA (phase 7) : ecart des variables du modele selon la source des prix (Tiingo, barres de recherche,
 * contre Yahoo, cache du module 6). Fonctions pures, mesure seulement : aucune conclusion sur la performance.
 *
 * <p>Pour chaque variable, sur les dates communes de la fenetre ou elle est calculable des deux cotes : ecart absolu
 * |Tiingo − Yahoo| (dans l'unite de la variable : points pour le RSI, fraction pour les autres), mediane, 95e centile
 * (rang le plus proche), maximum et sa date, et ecart-type des valeurs Tiingo pour donner l'echelle.
 */
public final class FeatureSourceGap {

    private FeatureSourceGap() {
    }

    /**
     * @param compared  dates communes ou la variable est finie des deux cotes
     * @param tiingoStd ecart-type (n − 1) des valeurs Tiingo sur ces dates : echelle de la variable
     */
    public record Gap(String variable, int compared, Double median, Double p95, Double max, LocalDate maxDate,
                      Double tiingoStd) {

        /** Ecart median rapporte a l'echelle de la variable. */
        public Double medianOverStd() {
            return median == null || tiingoStd == null || tiingoStd == 0 ? null : median / tiingoStd;
        }
    }

    /**
     * @param from premiere date comparee (incluse), par exemple apres la chauffe des deux series
     * @param to   derniere date comparee (incluse)
     */
    public static List<Gap> gaps(LocalDate[] tiingoDates, Map<String, double[]> tiingo, LocalDate[] yahooDates,
                                 Map<String, double[]> yahoo, List<String> variables, LocalDate from, LocalDate to) {
        Map<LocalDate, Integer> yahooIndex = new HashMap<>();
        for (int i = 0; i < yahooDates.length; i++) {
            yahooIndex.put(yahooDates[i], i);
        }
        List<Gap> out = new ArrayList<>();
        for (String v : variables) {
            double[] a = tiingo.get(v);
            double[] b = yahoo.get(v);
            List<Double> diffs = new ArrayList<>();
            List<Double> values = new ArrayList<>();
            double max = -1;
            LocalDate maxDate = null;
            for (int i = 0; i < tiingoDates.length; i++) {
                LocalDate d = tiingoDates[i];
                Integer j = yahooIndex.get(d);
                if (j == null || d.isBefore(from) || d.isAfter(to)) {
                    continue;
                }
                if (!Double.isFinite(a[i]) || !Double.isFinite(b[j])) {
                    continue;
                }
                double diff = Math.abs(a[i] - b[j]);
                diffs.add(diff);
                values.add(a[i]);
                if (diff > max) {
                    max = diff;
                    maxDate = d;
                }
            }
            if (diffs.isEmpty()) {
                out.add(new Gap(v, 0, null, null, null, null, null));
                continue;
            }
            double[] sorted = diffs.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            out.add(new Gap(v, sorted.length, median(sorted), nearestRank(sorted, 0.95), max, maxDate, std(values)));
        }
        return out;
    }

    static double median(double[] sorted) {
        int n = sorted.length;
        return n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2;
    }

    /** Centile au rang le plus proche (comme pour les durees de trades de l'etape 6). */
    static double nearestRank(double[] sorted, double q) {
        int rank = (int) Math.ceil(q * sorted.length);
        return sorted[Math.max(0, Math.min(sorted.length - 1, rank - 1))];
    }

    private static Double std(List<Double> values) {
        if (values.size() < 2) {
            return null;
        }
        double mean = values.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double sum = 0;
        for (double x : values) {
            sum += (x - mean) * (x - mean);
        }
        return Math.sqrt(sum / (values.size() - 1));
    }
}
