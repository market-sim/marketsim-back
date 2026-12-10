package tn.esprit.marketsim.analysis.research;

/**
 * Module 3, donnees de recherche : statut d'un modele enregistre (colonne {@code status} de {@code research_model},
 * vide par defaut = non renseigne). Une seule valeur pour l'instant.
 */
public enum ResearchModelStatus {

    /**
     * Exploratoire, non valide par un test propre : le modele a fait mieux qu'une reference sur un test, mais ce
     * n'etait pas la configuration choisie d'avance (cas du modele v1 de la phase 5, servi en phase 6).
     */
    EXPLORATORY("exploratoire, non validé par un test propre");

    private final String label;

    ResearchModelStatus(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }
}
