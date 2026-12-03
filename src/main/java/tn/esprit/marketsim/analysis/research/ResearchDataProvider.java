package tn.esprit.marketsim.analysis.research;

import java.util.List;

/**
 * Module 3, donnees de recherche : fournisseur de barres journalieres. Le reste du module (apercu, puis import
 * et rapport de qualite) ne depend que de cette interface : changer de fournisseur revient a ecrire une autre
 * implementation, sans toucher au service, au controleur ni aux regles. L'implementation utilisee pour un
 * instrument est celle de son {@link ResearchInstrument#getProvider() fournisseur}.
 */
public interface ResearchDataProvider {

    /** Fournisseur gere par cette implementation. */
    ResearchProvider provider();

    /**
     * Probleme de configuration qui empeche tout telechargement (ex. cle absente), ou null si le fournisseur est
     * pret. Aucun appel n'est fait tant qu'il y en a un.
     */
    String configurationProblem();

    /**
     * Telecharge les barres journalieres d'un instrument, au format commun : prix bruts, prix ajustes, volume,
     * volume ajuste, dividende, facteur de division. Les barres ne sont PAS enregistrees.
     *
     * @param period periode effective (au plus la veille du jour en cours, jamais avant 2000-01-03)
     * @return les barres de la periode, triees par date, et le nombre de requetes faites
     * @throws ResearchSourceException fournisseur injoignable, en erreur, non configure ou limite atteinte
     */
    Download dailyBars(ResearchInstrument instrument, ResearchPeriod period);

    /**
     * Resultat d'un telechargement.
     *
     * @param requests requetes HTTP faites (nouvelles tentatives et reprises comprises)
     */
    record Download(List<ResearchBar> bars, int requests) {
    }
}
