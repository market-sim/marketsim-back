package tn.esprit.marketsim.analysis.research;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tn.esprit.marketsim.analysis.indicator.Indicators;

/**
 * Module 3, donnees de recherche : variables explicatives du jeu de meta-labeling (fonctions pures), sur les prix
 * AJUSTES d'un instrument. La valeur a l'indice {@code s} n'utilise que les seances 0 a {@code s} : calculee au jour
 * du signal (cloture J, veille de l'execution), elle ne contient aucune information future. Une variable qui ne peut
 * pas etre calculee (historique trop court, division par zero) vaut {@code NaN}, ecrit vide dans le CSV : jamais
 * inventee. Pas de volume.
 */
public final class ResearchFeatures {

    /**
     * Version de la definition des variables (noms, formules, ordre). A changer des qu'une variable change : un jeu
     * de donnees enregistre garde la version avec laquelle il a ete construit.
     */
    public static final String VERSION = "m3-features-v1";

    private ResearchFeatures() {
    }

    /** Une variable et sa definition (reprise dans le fichier de description). */
    public record Feature(String name, String definition) {
    }

    /** Variables numeriques, dans l'ordre des colonnes. */
    public static final List<Feature> NUMERIC = List.of(
            new Feature("rsi_14", "RSI 14 (moyennes de Wilder) de la clôture ajustée, de 0 à 100"),
            new Feature("macd_hist_rel", "Histogramme MACD (12, 26, 9) divisé par la clôture ajustée"),
            new Feature("dist_sma_20", "Clôture / SMA 20 - 1"),
            new Feature("dist_sma_50", "Clôture / SMA 50 - 1"),
            new Feature("dist_sma_200", "Clôture / SMA 200 - 1"),
            new Feature("vol_20", "Écart-type (n - 1) des 20 derniers rendements journaliers, non annualisé"),
            new Feature("vol_60", "Écart-type (n - 1) des 60 derniers rendements journaliers, non annualisé"),
            new Feature("ret_5", "Clôture / clôture 5 séances avant - 1"),
            new Feature("ret_20", "Clôture / clôture 20 séances avant - 1"),
            new Feature("ret_60", "Clôture / clôture 60 séances avant - 1"),
            new Feature("drawdown_252", "Clôture / plus haute clôture des 252 dernières séances (jour compris) - 1"),
            new Feature("bollinger_pos", "(Clôture - bande basse) / (bande haute - bande basse), Bollinger 20 et 2 "
                    + "écarts-types ; 0 = bande basse, 1 = bande haute"),
            new Feature("atr_14_pct", "ATR 14 (Wilder, sur plus haut, plus bas et clôture ajustés) / clôture"),
            new Feature("close_location", "(Clôture - plus bas) / (plus haut - plus bas) du jour ; vide si plus haut "
                    + "= plus bas"),
            new Feature("gap_open", "Ouverture du jour / clôture de la veille - 1"));

    /** Valeur de chaque variable numerique a chaque seance ({@code NaN} = non calculable). */
    public static Map<String, double[]> compute(double[] open, double[] high, double[] low, double[] close) {
        int n = close.length;
        Map<String, double[]> out = new LinkedHashMap<>();
        out.put("rsi_14", Indicators.rsi(close, 14));
        double[] hist = Indicators.macd(close, 12, 26, 9).histogram();
        out.put("macd_hist_rel", ratio(hist, close));
        out.put("dist_sma_20", distance(close, Indicators.sma(close, 20)));
        out.put("dist_sma_50", distance(close, Indicators.sma(close, 50)));
        out.put("dist_sma_200", distance(close, Indicators.sma(close, 200)));
        out.put("vol_20", volatility(close, 20));
        out.put("vol_60", volatility(close, 60));
        out.put("ret_5", change(close, 5));
        out.put("ret_20", change(close, 20));
        out.put("ret_60", change(close, 60));
        out.put("drawdown_252", drawdown(close, 252));
        out.put("bollinger_pos", bollingerPosition(close, Indicators.bollinger(close, 20, 2)));
        out.put("atr_14_pct", ratio(atr(high, low, close, 14), close));
        double[] location = new double[n];
        double[] gap = new double[n];
        for (int i = 0; i < n; i++) {
            location[i] = high[i] > low[i] ? (close[i] - low[i]) / (high[i] - low[i]) : Double.NaN;
            gap[i] = i == 0 ? Double.NaN : open[i] / close[i - 1] - 1;
        }
        out.put("close_location", location);
        out.put("gap_open", gap);
        out.replaceAll((name, values) -> finite(values));
        return out;
    }

    /** a[i] / b[i] (NaN si a[i] est NaN). */
    static double[] ratio(double[] a, double[] b) {
        double[] out = new double[a.length];
        for (int i = 0; i < a.length; i++) {
            out[i] = a[i] / b[i];
        }
        return out;
    }

    /** close / moyenne - 1. */
    static double[] distance(double[] close, double[] average) {
        double[] out = new double[close.length];
        for (int i = 0; i < close.length; i++) {
            out[i] = close[i] / average[i] - 1;
        }
        return out;
    }

    /** close[i] / close[i - k] - 1 ; NaN si i < k. */
    static double[] change(double[] close, int k) {
        double[] out = new double[close.length];
        for (int i = 0; i < close.length; i++) {
            out[i] = i < k ? Double.NaN : close[i] / close[i - k] - 1;
        }
        return out;
    }

    /** Ecart-type (n - 1) des {@code w} derniers rendements journaliers ; il en faut w, donc i >= w. */
    static double[] volatility(double[] close, int w) {
        double[] out = new double[close.length];
        for (int i = 0; i < close.length; i++) {
            if (i < w) {
                out[i] = Double.NaN;
                continue;
            }
            double sum = 0;
            for (int k = i - w + 1; k <= i; k++) {
                sum += close[k] / close[k - 1] - 1;
            }
            double mean = sum / w;
            double squares = 0;
            for (int k = i - w + 1; k <= i; k++) {
                double r = close[k] / close[k - 1] - 1;
                squares += (r - mean) * (r - mean);
            }
            out[i] = Math.sqrt(squares / (w - 1));
        }
        return out;
    }

    /** close / plus haute cloture des {@code w} dernieres seances (jour compris) - 1 ; NaN si i < w - 1. */
    static double[] drawdown(double[] close, int w) {
        double[] out = new double[close.length];
        for (int i = 0; i < close.length; i++) {
            if (i < w - 1) {
                out[i] = Double.NaN;
                continue;
            }
            double max = Double.NEGATIVE_INFINITY;
            for (int k = i - w + 1; k <= i; k++) {
                max = Math.max(max, close[k]);
            }
            out[i] = close[i] / max - 1;
        }
        return out;
    }

    /** Position dans les bandes : 0 = bande basse, 1 = bande haute ; NaN si les bandes sont confondues. */
    static double[] bollingerPosition(double[] close, Indicators.Bands bands) {
        double[] out = new double[close.length];
        for (int i = 0; i < close.length; i++) {
            double width = bands.upper()[i] - bands.lower()[i];
            out[i] = width > 0 ? (close[i] - bands.lower()[i]) / width : Double.NaN;
        }
        return out;
    }

    /**
     * ATR de Wilder : vrai intervalle TR_i = max(plus haut - plus bas, |plus haut - cloture de la veille|,
     * |plus bas - cloture de la veille|) pour i >= 1 ; ATR_n = moyenne de TR_1..TR_n, puis
     * ATR_i = (ATR_{i-1} x (n - 1) + TR_i) / n. NaN avant l'indice n.
     */
    static double[] atr(double[] high, double[] low, double[] close, int n) {
        double[] out = new double[close.length];
        Arrays.fill(out, Double.NaN);
        if (close.length <= n) {
            return out;
        }
        double sum = 0;
        for (int i = 1; i <= n; i++) {
            sum += trueRange(high, low, close, i);
        }
        out[n] = sum / n;
        for (int i = n + 1; i < close.length; i++) {
            out[i] = (out[i - 1] * (n - 1) + trueRange(high, low, close, i)) / n;
        }
        return out;
    }

    static double trueRange(double[] high, double[] low, double[] close, int i) {
        return Math.max(high[i] - low[i], Math.max(Math.abs(high[i] - close[i - 1]), Math.abs(low[i] - close[i - 1])));
    }

    /** Toute valeur non finie (infinie, NaN) devient NaN : jamais une valeur inventee. */
    private static double[] finite(double[] values) {
        double[] out = values.clone();
        for (int i = 0; i < out.length; i++) {
            if (!Double.isFinite(out[i])) {
                out[i] = Double.NaN;
            }
        }
        return out;
    }
}
