package tn.esprit.marketsim.analysis.research;

import java.util.ArrayList;
import java.util.List;

/**
 * Module 3, donnees de recherche : regles de validite d'une barre. Fonctions pures : elles ne lisent que la
 * barre et renvoient la liste des problemes trouves (vide si la barre est valide). Rien n'est corrige ni
 * rejete ici : l'import (etape 2) et le rapport de qualite (etape 3) decident quoi en faire.
 *
 * <p>Regles, sur les prix bruts ET sur les prix ajustes :
 * <ul>
 *   <li>chaque prix (ouverture, plus haut, plus bas, cloture) est present, fini et strictement positif ;</li>
 *   <li>plus bas &lt;= plus haut, et ouverture et cloture comprises entre le plus bas et le plus haut.</li>
 * </ul>
 * Puis : volume brut et volume ajuste absents ou &gt;= 0 ; facteur de division &gt; 0 ; dividende &gt;= 0.
 *
 * <p>Les comparaisons de prix bruts sont strictes. Celles des prix ajustes acceptent un ecart relatif de
 * {@value #ADJUSTED_TOLERANCE} : le fournisseur calcule chaque prix ajuste separement (prix brut x facteur),
 * et l'arrondi de ce calcul peut faire depasser le plus haut d'un cheveu a une cloture egale au plus haut.
 */
public final class ResearchBarRules {

    /** Ecart relatif tolere sur les comparaisons de prix ajustes (et seulement sur elles). */
    public static final double ADJUSTED_TOLERANCE = 1e-9;

    private ResearchBarRules() {
    }

    /** Problemes trouves sur la barre, dans l'ordre : prix bruts, prix ajustes, volumes, dividende, division. */
    public static List<BarProblem> problems(ResearchBar bar) {
        List<BarProblem> found = new ArrayList<>();
        checkPrices(found, "prix bruts", bar.getOpen(), bar.getHigh(), bar.getLow(), bar.getClose(), 0);
        checkPrices(found, "prix ajustés", bar.getAdjOpen(), bar.getAdjHigh(), bar.getAdjLow(), bar.getAdjClose(),
                ADJUSTED_TOLERANCE);
        checkVolume(found, "volume brut", bar.getVolume());
        checkVolume(found, "volume ajusté", bar.getAdjVolume());
        checkDividend(found, bar.getDividendCash());
        checkSplitFactor(found, bar.getSplitFactor());
        return found;
    }

    /**
     * a &lt;= b, avec une tolerance relative : a peut depasser b d'au plus tolerance x max(|a|, |b|).
     * Une tolerance de 0 donne le controle strict a &lt;= b.
     */
    static boolean atMost(double a, double b, double tolerance) {
        return a <= b || a - b <= tolerance * Math.max(Math.abs(a), Math.abs(b));
    }

    /** Un jeu de prix (bruts ou ajustes) : chaque prix, puis leur ordre. */
    private static void checkPrices(List<BarProblem> found, String set, Double open, Double high, Double low,
            Double close, double tolerance) {
        // "&" et non "&&" : les quatre prix sont controles meme si l'un est deja en defaut
        boolean usable = checkPrice(found, set, "l'ouverture", open)
                & checkPrice(found, set, "le plus haut", high)
                & checkPrice(found, set, "le plus bas", low)
                & checkPrice(found, set, "la clôture", close);
        // l'ordre n'a de sens que si les quatre prix sont des nombres
        if (!usable) {
            return;
        }
        if (!atMost(low, high, tolerance)) {
            found.add(new BarProblem(BarProblemCode.HIGH_BELOW_LOW,
                    set + " : plus haut (" + high + ") sous le plus bas (" + low + ")"));
        }
        if (!atMost(low, open, tolerance)) {
            found.add(new BarProblem(BarProblemCode.OPEN_BELOW_LOW,
                    set + " : ouverture (" + open + ") sous le plus bas (" + low + ")"));
        }
        if (!atMost(open, high, tolerance)) {
            found.add(new BarProblem(BarProblemCode.OPEN_ABOVE_HIGH,
                    set + " : ouverture (" + open + ") au-dessus du plus haut (" + high + ")"));
        }
        if (!atMost(low, close, tolerance)) {
            found.add(new BarProblem(BarProblemCode.CLOSE_BELOW_LOW,
                    set + " : clôture (" + close + ") sous le plus bas (" + low + ")"));
        }
        if (!atMost(close, high, tolerance)) {
            found.add(new BarProblem(BarProblemCode.CLOSE_ABOVE_HIGH,
                    set + " : clôture (" + close + ") au-dessus du plus haut (" + high + ")"));
        }
    }

    /** Un prix : present, fini, strictement positif. Renvoie vrai s'il est un nombre fini (comparable). */
    private static boolean checkPrice(List<BarProblem> found, String set, String name, Double price) {
        if (price == null) {
            found.add(new BarProblem(BarProblemCode.MISSING_VALUE, set + " : pas de valeur pour " + name));
            return false;
        }
        if (!Double.isFinite(price)) {
            found.add(new BarProblem(BarProblemCode.NON_FINITE_VALUE,
                    set + " : valeur non finie pour " + name + " (" + price + ")"));
            return false;
        }
        if (price <= 0) {
            found.add(new BarProblem(BarProblemCode.NON_POSITIVE_PRICE,
                    set + " : " + name + " vaut " + price + ", un prix doit être strictement positif"));
        }
        return true;
    }

    /** Un volume : absent, ou fini et positif ou nul. */
    private static void checkVolume(List<BarProblem> found, String name, Double volume) {
        if (volume == null) {
            return;
        }
        if (!Double.isFinite(volume)) {
            found.add(new BarProblem(BarProblemCode.NON_FINITE_VALUE, name + " = " + volume));
        } else if (volume < 0) {
            found.add(new BarProblem(BarProblemCode.NEGATIVE_VOLUME,
                    name + " = " + volume + ", un volume doit être positif ou nul"));
        }
    }

    /** Dividende en especes : present, fini, positif ou nul. */
    private static void checkDividend(List<BarProblem> found, Double dividend) {
        if (dividend == null) {
            found.add(new BarProblem(BarProblemCode.MISSING_VALUE, "dividende absent"));
        } else if (!Double.isFinite(dividend)) {
            found.add(new BarProblem(BarProblemCode.NON_FINITE_VALUE, "dividende = " + dividend));
        } else if (dividend < 0) {
            found.add(new BarProblem(BarProblemCode.NEGATIVE_DIVIDEND,
                    "dividende = " + dividend + ", il doit être positif ou nul"));
        }
    }

    /** Facteur de division : present, fini, strictement positif. */
    private static void checkSplitFactor(List<BarProblem> found, Double factor) {
        if (factor == null) {
            found.add(new BarProblem(BarProblemCode.MISSING_VALUE, "facteur de division absent"));
        } else if (!Double.isFinite(factor)) {
            found.add(new BarProblem(BarProblemCode.NON_FINITE_VALUE, "facteur de division = " + factor));
        } else if (factor <= 0) {
            found.add(new BarProblem(BarProblemCode.NON_POSITIVE_SPLIT_FACTOR,
                    "facteur de division = " + factor + ", il doit être strictement positif"));
        }
    }
}
