package tn.esprit.marketsim.analysis.research;

/**
 * Module 3, donnees de recherche : route a utiliser chez le fournisseur. Tiingo sert les actions et les ETF
 * d'un cote (cours bruts et ajustes, dividendes, divisions), la crypto de l'autre (cours seulement).
 */
public enum ProviderRoute {
    /** Actions et ETF. */
    EQUITY,
    /** Cryptomonnaies : pas de dividende ni de division, prix ajustes = prix bruts. */
    CRYPTO
}
