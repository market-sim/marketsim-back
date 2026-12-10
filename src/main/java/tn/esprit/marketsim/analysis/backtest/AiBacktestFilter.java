package tn.esprit.marketsim.analysis.backtest;

import java.time.LocalDate;
import java.util.function.Supplier;

import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.StrategyParams;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestResult;

/**
 * Module 3, filtre IA (phase 7) : ce dont le backtest a besoin pour filtrer ses entrees. L'implementation est dans
 * {@code analysis.research.ai} (service IA, barres de recherche) : le paquet du backtest n'en depend pas, et sans
 * implementation (tests du service de backtest) le backtest habituel ne change pas.
 */
public interface AiBacktestFilter {

    /** Source enregistree d'un backtest filtre calcule sur les barres de recherche (colonne de 16 caracteres). */
    String RESEARCH_SOURCE = "TIINGO";

    /**
     * Backtest filtre et, dans son bloc {@code aiFilter}, le meme backtest sans filtre sur les memes donnees.
     *
     * @param appPrices donnees habituelles de l'application (module 6), chargees seulement si l'actif n'a pas de
     *                  barres de recherche
     * @throws RuntimeException service IA arrete ou trop lent (503) : jamais de repli sur un backtest non filtre
     */
    Filtered backtest(String symbol, StrategyType type, StrategyParams params, BacktestSettings settings,
                      LocalDate from, LocalDate to, LocalDate split, Supplier<PriceSeries> appPrices);

    /**
     * Cours actuels des barres de recherche de l'actif, au format du moteur (verification des cours d'un backtest
     * filtre enregistre) ; null si l'actif n'en a pas.
     */
    PriceSeries researchPrices(String symbol);

    /**
     * @param series serie du moteur reellement utilisee (source, empreinte, periode)
     * @param result resultat filtre, avec son bloc {@code aiFilter}
     */
    record Filtered(PriceSeries series, BacktestResult result) {
    }
}
