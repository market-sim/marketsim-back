package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Module 3, donnees de recherche : apercu d'un telechargement, sans rien enregistrer (route d'administration).
 *
 * @param requestedFrom    date de debut demandee (null : aucune)
 * @param requestedTo      date de fin demandee (null : aucune)
 * @param from             debut effectif (au plus tot 2000-01-03)
 * @param to               fin effective (au plus tard la veille du jour en cours)
 * @param firstBars        les {@value ResearchPreviewService#EDGE_BARS} premieres barres
 * @param lastBars         les {@value ResearchPreviewService#EDGE_BARS} dernieres barres
 * @param problemCount     nombre total de problemes trouves par {@link ResearchBarRules}
 * @param barsWithProblems nombre de barres qui ont au moins un probleme
 * @param problemsByCode   nombre de problemes par code, dans l'ordre de {@link BarProblemCode}
 * @param problems         les problemes, dans l'ordre des dates, au plus {@value ResearchPreviewService#MAX_PROBLEMS}
 * @param duplicateDates   dates recues plusieurs fois (aucune attendue)
 * @param requests         requetes faites au fournisseur pour cet apercu
 */
public record ResearchPreview(String symbol, String name, ResearchProvider provider, String providerTicker,
                              ProviderRoute route, LocalDate requestedFrom, LocalDate requestedTo, LocalDate from,
                              LocalDate to, int barCount, LocalDate firstDate, LocalDate lastDate,
                              List<Bar> firstBars, List<Bar> lastBars, int problemCount, int barsWithProblems,
                              Map<BarProblemCode, Integer> problemsByCode, List<Problem> problems,
                              boolean problemsTruncated, List<LocalDate> duplicateDates, int requests,
                              LocalDateTime fetchedAt) {

    /** Barre telle que recue, au format commun (pleine precision). */
    public record Bar(LocalDate date, Double open, Double high, Double low, Double close, Double volume,
                      Double adjOpen, Double adjHigh, Double adjLow, Double adjClose, Double adjVolume,
                      Double dividendCash, Double splitFactor) {

        static Bar of(ResearchBar b) {
            return new Bar(b.getDate(), b.getOpen(), b.getHigh(), b.getLow(), b.getClose(), b.getVolume(),
                    b.getAdjOpen(), b.getAdjHigh(), b.getAdjLow(), b.getAdjClose(), b.getAdjVolume(),
                    b.getDividendCash(), b.getSplitFactor());
        }

        /** Barre figee d'un instantane, au meme format. */
        static Bar of(ResearchSnapshotBar b) {
            return new Bar(b.getDate(), b.getOpen(), b.getHigh(), b.getLow(), b.getClose(), b.getVolume(),
                    b.getAdjOpen(), b.getAdjHigh(), b.getAdjLow(), b.getAdjClose(), b.getAdjVolume(),
                    b.getDividendCash(), b.getSplitFactor());
        }
    }

    /** Probleme d'une barre. */
    public record Problem(LocalDate date, BarProblemCode code, String message) {
    }
}
