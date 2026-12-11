package tn.esprit.marketsim.analysis.backtest;

import java.time.LocalDate;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import tn.esprit.marketsim.analysis.backtest.BacktestDtos.ComparisonCurve;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.Segment;
import tn.esprit.marketsim.analysis.backtest.BacktestEngine.ExitReason;
import tn.esprit.marketsim.analysis.backtest.PerformanceMetrics.Metrics;

/**
 * Module 3, filtre IA (phase 7) : bloc « filtre IA » d'un backtest filtre, enregistre avec le resultat. Le resultat
 * principal du backtest (metriques, courbes, trades) est celui AVEC le filtre ; ce bloc donne a cote le meme backtest
 * sans filtre, sur les memes donnees, et le detail de chaque entree examinee. Absent d'un backtest sans filtre.
 *
 * <p>Le modele est EXPLORATOIRE : {@link #warning} le dit toujours (« Filtre exploratoire, non validé par un test
 * propre »). Taux en fractions (0.05 = 5 %).
 *
 * @param warning    avertissement permanent sur le statut du modele
 * @param rule       regle du filtre, en francais
 * @param model      modele servi (empreintes, seuil, statut et note du registre)
 * @param data       source des donnees du backtest filtre et du backtest sans filtre
 * @param training   reglages du backtest compares a ceux de l'entrainement du modele
 * @param unfiltered metriques du meme backtest sans filtre (memes donnees, memes reglages)
 * @param unfilteredTrain metriques sans filtre de la periode d'entrainement (seulement avec une date de coupure)
 * @param unfilteredTest  metriques sans filtre de la periode de test (seulement avec une date de coupure)
 * @param unfilteredCurve courbes de capital et de drawdown du backtest sans filtre, aux memes dates que les courbes du
 *                        resultat (ajoutees en phase 8 pour l'ecran ; absentes des backtests filtres plus anciens)
 * @param counts     nombre d'entrees examinees (periode entiere), acceptees, ignorees, hors du domaine
 * @param signals    entrees examinees de la periode entiere, dans l'ordre chronologique
 * @param warnings   avertissements (hors du domaine, reglages, periode d'apprentissage, donnees)
 * @param serviceMs  temps passe a appeler le service IA (/predict et /explain), en millisecondes
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AiFilterReport(String warning, String rule, Model model, DataSource data, TrainingConditions training,
                             Metrics unfiltered, Segment unfilteredTrain, Segment unfilteredTest,
                             ComparisonCurve unfilteredCurve, Counts counts,
                             List<ExaminedSignal> signals, List<String> warnings, Long serviceMs) {

    /** Avertissement affiche avec tout resultat filtre. */
    public static final String EXPLORATORY_WARNING = "Filtre exploratoire, non validé par un test propre";

    /** Decision d'une entree examinee. */
    public enum Decision {
        /** probabilite superieure ou egale au seuil : position ouverte */
        ACCEPTER,
        /** probabilite sous le seuil : aucune position, trade suivi sans argent */
        IGNORER,
        /** hors du domaine du modele : l'entree passe sans filtre (avertissement) */
        HORS_DOMAINE
    }

    /** Ce qu'a evite ou manque une entree ignoree (resultat net du trade qu'elle aurait donne). */
    public enum Outcome { PERTE_EVITEE, GAIN_MANQUE, RESULTAT_NUL }

    /**
     * Modele utilise.
     *
     * @param registryModelId id du modele dans le registre de CETTE base, retrouve par l'empreinte de sa fiche
     *                        (null s'il n'y est pas enregistre)
     * @param statusNote      note du registre (pourquoi le modele est exploratoire)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Model(String name, String approach, String featureVersion, String modelCardSha256,
                        String joblibSha256, double threshold, String decisionRule, String status, String statusLabel,
                        String statusNote, boolean registered, Long registryModelId) {
    }

    /** Origine des donnees. */
    public enum DataKind {
        /** barres de recherche Tiingo (table research_bar), lues au moment du backtest */
        RESEARCH_LIVE,
        /** barres d'un instantane fige de recherche */
        RESEARCH_SNAPSHOT,
        /** donnees habituelles de l'application (module 6, Yahoo), clotures seulement : filtre sans effet */
        APP_DATA
    }

    /**
     * Source des donnees.
     *
     * @param label  texte a afficher, ex. « barres de recherche Tiingo, en direct »
     * @param note   phrase sur la difference avec le backtest habituel (Yahoo)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DataSource(DataKind kind, String label, String instrument, String snapshotName,
                             String snapshotSha256, LocalDate firstBarDate, LocalDate lastBarDate, Integer bars,
                             String note) {
    }

    /**
     * Reglages du backtest face a ceux de l'entrainement (lus dans le code qui a construit le jeu de donnees :
     * reglages d'etiquetage et parametres par defaut des strategies).
     *
     * @param sameAsTraining vrai si rien ne differe
     * @param differences    ce qui differe, en francais (vide si rien)
     */
    public record TrainingConditions(boolean sameAsTraining, List<String> differences, BacktestSettings trainingSettings,
                                     String message) {
    }

    /** Comptes des entrees examinees de la periode entiere. */
    public record Counts(int examined, int accepted, int ignored, int outOfDomain, int inModelTraining) {
    }

    /**
     * Contribution d'une variable au log-odds (une des 3 plus fortes en valeur absolue). Les indicatrices sont
     * regroupees par famille : « stratégie MACD », « catégorie STOCK » (somme de leurs contributions, sans valeur).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Contribution(String variable, Double value, boolean imputed, double contribution) {
    }

    /**
     * Une entree examinee.
     *
     * @param probability   probabilite de gain donnee par le modele (absente hors du domaine)
     * @param reason        pourquoi l'entree est hors du domaine
     * @param contributions 3 plus fortes contributions au log-odds (/explain), absentes hors du domaine
     * @param exitDate      sortie du trade, reel (accepte, hors du domaine) ou suivi sans argent (ignore)
     * @param returnRate    resultat net du trade, frais deduits
     * @param outcome       pour une entree ignoree : perte evitee ou gain manque
     * @param inModelTraining vrai si ce trade fait partie de la periode d'apprentissage du modele (instrument pilote,
     *                        trade ferme avant sa frontiere) : resultat optimiste pour ce signal
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ExaminedSignal(LocalDate signalDate, LocalDate entryDate, Decision decision, Double probability,
                                 String reason, List<Contribution> contributions, LocalDate exitDate,
                                 ExitReason exitReason, double returnRate, Outcome outcome, Boolean inModelTraining) {
    }
}
