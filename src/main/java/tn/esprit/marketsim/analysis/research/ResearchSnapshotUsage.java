package tn.esprit.marketsim.analysis.research;

import java.util.List;

/**
 * Module 3, donnees de recherche : quelque chose qui peut utiliser un instantane (plus tard : un jeu de donnees,
 * un modele). Chaque utilisateur fournit un composant Spring qui implemente cette interface ; tant qu'il y a une
 * utilisation, l'instantane ne peut pas etre supprime (409). Aucune implementation pour l'instant.
 */
public interface ResearchSnapshotUsage {

    /**
     * Ce qui utilise cet instantane, decrit en francais (ex. « jeu de données « pilote-jours » »), ou une liste vide.
     */
    List<String> usagesOf(ResearchSnapshot snapshot);
}
