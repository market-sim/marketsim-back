package tn.esprit.marketsim.analysis.research;

/**
 * Module 3, donnees de recherche : un probleme trouve sur une barre. Le code est stable (pour compter les
 * problemes par type), le message explique en francais ce qui ne va pas, avec les valeurs en cause.
 */
public record BarProblem(BarProblemCode code, String message) {
}
