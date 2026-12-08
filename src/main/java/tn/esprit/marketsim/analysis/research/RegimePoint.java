package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;

/** Regime le plus probable d'un instrument a une date (projection legere de {@link ResearchRegime}). */
public record RegimePoint(String symbol, LocalDate date, RegimeCode regime) {
}
