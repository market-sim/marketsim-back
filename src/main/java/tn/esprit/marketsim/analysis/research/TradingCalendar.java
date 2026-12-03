package tn.esprit.marketsim.analysis.research;

/** Module 3, donnees de recherche : jours ou l'instrument a un cours. */
public enum TradingCalendar {
    /** Jours de bourse seulement (pas de week-end ni de jour ferie). */
    TRADING_DAYS,
    /** Tous les jours, 7 jours sur 7 (crypto). */
    ALL_DAYS
}
