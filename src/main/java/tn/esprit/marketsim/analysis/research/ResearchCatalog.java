package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.List;

/**
 * Module 3, donnees de recherche : catalogue, les 14 instruments du pilote, les 26 choisis pour le test sur
 * instruments jamais vus (phase 5) et les remplacants examines apres les controles (voir CLAUDE.md,
 * « IA du module 3 — decisions »). Cree en base au demarrage par {@link ResearchCatalogInitializer}.
 *
 * <p>Symbole lie dans l'application : AAPL et BTC/USD seulement (actifs crees par le DataInitializer
 * dans toute base neuve). Les autres n'en ont pas.
 */
public final class ResearchCatalog {

    /**
     * Date de debut DEMANDEE au telechargement (etape 2). Ce n'est pas un debut commun : chaque instrument
     * commence a la plus tardive des deux dates, celle-ci ou sa premiere cotation.
     */
    public static final LocalDate REQUESTED_START = LocalDate.of(2000, 1, 3);

    /**
     * Debut minimal de BTC/USD (decision du 2026-12-03). Constate dans les donnees Tiingo :
     * <ul>
     *   <li>2011-2014 : 30 jours manquants et une reponse coupee ;</li>
     *   <li>2015-2018 : 3 jours manquants en janvier 2015, cloture d'un jour souvent a plus de 5 % de l'ouverture
     *       du lendemain (marche ouvert sans interruption), clotures souvent a plus de 1 % de celles de Yahoo en
     *       2017-2018 ;</li>
     *   <li>a partir de 2019 : series coherentes.</li>
     * </ul>
     */
    public static final LocalDate BITCOIN_MIN_START = LocalDate.of(2019, 1, 1);

    private ResearchCatalog() {
    }

    /** Les instruments du pilote, neufs a chaque appel (des entites, donc modifiables). */
    public static List<ResearchInstrument> pilot() {
        return List.of(
                etf("SPY", "SPDR S&P 500 ETF Trust", "S&P 500 (grandes capitalisations américaines)"),
                etf("QQQ", "Invesco QQQ Trust", "Nasdaq-100 (grandes valeurs non financières du Nasdaq)"),
                etf("IWM", "iShares Russell 2000 ETF", "Russell 2000 (petites capitalisations américaines)"),
                etf("EEM", "iShares MSCI Emerging Markets ETF", "MSCI Emerging Markets (actions des pays émergents)"),
                etf("TLT", "iShares 20+ Year Treasury Bond ETF", "Obligations d'État américaines à plus de 20 ans"),
                etf("GLD", "SPDR Gold Shares", "Or"),
                etf("DBC", "Invesco DB Commodity Index Tracking Fund",
                        "Panier de matières premières (énergie, métaux, agriculture)"),
                etf("FXE", "Invesco CurrencyShares Euro Trust", "Euro face au dollar"),
                stock("AAPL", "Apple Inc.", "Apple (technologie)", "AAPL"),
                stock("MSFT", "Microsoft Corporation", "Microsoft (technologie)", null),
                stock("JPM", "JPMorgan Chase & Co.", "JPMorgan Chase (banque)", null),
                stock("XOM", "Exxon Mobil Corporation", "Exxon Mobil (énergie)", null),
                stock("JNJ", "Johnson & Johnson", "Johnson & Johnson (santé)", null),
                bitcoin());
    }

    /**
     * Les 26 instruments du test sur instruments jamais vus (phase 5, decision du 2026-12-09), neufs a chaque appel.
     * Criteres, raisons, remplacants et tirage des actions : {@code ai-services/module3/holdout.py}. Aucun n'est lie
     * a un actif de l'application.
     */
    public static List<ResearchInstrument> extended() {
        return List.of(
                // les 9 SPDR sectoriels d'origine (1998)
                etf("XLB", "Materials Select Sector SPDR Fund", "Matériaux (secteur du S&P 500)"),
                etf("XLE", "Energy Select Sector SPDR Fund", "Énergie (secteur du S&P 500)"),
                etf("XLF", "Financial Select Sector SPDR Fund", "Finance (secteur du S&P 500)"),
                etf("XLI", "Industrial Select Sector SPDR Fund", "Industrie (secteur du S&P 500)"),
                etf("XLK", "Technology Select Sector SPDR Fund", "Technologie (secteur du S&P 500)"),
                etf("XLP", "Consumer Staples Select Sector SPDR Fund", "Consommation de base (secteur du S&P 500)"),
                etf("XLU", "Utilities Select Sector SPDR Fund", "Services publics (secteur du S&P 500)"),
                etf("XLV", "Health Care Select Sector SPDR Fund", "Santé (secteur du S&P 500)"),
                etf("XLY", "Consumer Discretionary Select Sector SPDR Fund",
                        "Consommation discrétionnaire (secteur du S&P 500)"),
                // international : G7 hors Etats-Unis (un pays par zone monetaire), deux grands emergents
                etf("EWJ", "iShares MSCI Japan ETF", "Actions japonaises"),
                etf("EWG", "iShares MSCI Germany ETF", "Actions allemandes"),
                etf("EWU", "iShares MSCI United Kingdom ETF", "Actions britanniques"),
                etf("EWC", "iShares MSCI Canada ETF", "Actions canadiennes"),
                etf("FXI", "iShares China Large-Cap ETF", "Grandes capitalisations chinoises"),
                etf("EWZ", "iShares MSCI Brazil ETF", "Actions brésiliennes"),
                // obligations
                etf("IEF", "iShares 7-10 Year Treasury Bond ETF", "Obligations du Trésor américain à 7-10 ans"),
                etf("LQD", "iShares iBoxx $ Investment Grade Corporate Bond ETF",
                        "Obligations d'entreprises de qualité (investment grade)"),
                etf("HYG", "iShares iBoxx $ High Yield Corporate Bond ETF",
                        "Obligations d'entreprises à haut rendement"),
                etf("TIP", "iShares TIPS Bond ETF", "Obligations du Trésor américain indexées sur l'inflation"),
                // matieres premieres
                etf("SLV", "iShares Silver Trust", "Argent"),
                etf("USO", "United States Oil Fund", "Pétrole WTI (contrats à terme)"),
                etf("DBA", "Invesco DB Agriculture Fund", "Matières premières agricoles (contrats à terme)"),
                // actions tirees au sort parmi le Dow Jones au 2008-01-01 (graine fixee avant le tirage)
                stock("INTC", "Intel Corporation", "Intel (semi-conducteurs)", null),
                stock("MCD", "McDonald's Corporation", "McDonald's (restauration)", null),
                stock("MO", "Altria Group, Inc.", "Altria (tabac)", null),
                stock("C", "Citigroup Inc.", "Citigroup (banque)", null));
    }

    /**
     * Remplacants examines apres les controles de la phase 5 (2026-12-10), dans l'ordre fixe par
     * {@code holdout.py} : DBA est ecarte (liquidite 2019-2020 sous 10 M$ par seance), DBB puis UNG sont importes
     * pour le controler. Celui retenu, et la raison des exclusions, sont dans {@code controles.json} ; les instruments
     * ecartes restent en base, hors de l'instantane du test.
     */
    public static List<ResearchInstrument> substitutes() {
        return List.of(
                etf("DBB", "Invesco DB Base Metals Fund", "Métaux industriels (contrats à terme)"),
                etf("UNG", "United States Natural Gas Fund", "Gaz naturel (contrats à terme)"));
    }

    /** Tout le catalogue : le pilote, le test sur instruments jamais vus, puis les remplacants. */
    public static List<ResearchInstrument> all() {
        List<ResearchInstrument> all = new java.util.ArrayList<>(pilot());
        all.addAll(extended());
        all.addAll(substitutes());
        return List.copyOf(all);
    }

    /**
     * Crypto : route a part chez Tiingo, ticker en minuscules, cours 7 jours sur 7 ; volume non pertinent (il ne
     * couvre que les places suivies par le fournisseur) ; debut minimal {@link #BITCOIN_MIN_START}.
     */
    private static ResearchInstrument bitcoin() {
        ResearchInstrument btc = ResearchInstrument.of("BTC/USD", "Bitcoin", ResearchCategory.CRYPTO,
                ResearchProvider.TIINGO, "btcusd", ProviderRoute.CRYPTO, TradingCalendar.ALL_DAYS, false,
                "Bitcoin face au dollar", "BTC/USD");
        btc.setMinStartDate(BITCOIN_MIN_START);
        return btc;
    }

    /** ETF : route actions / ETF, jours de bourse, volume pertinent, aucun actif lie. */
    private static ResearchInstrument etf(String symbol, String name, String represents) {
        return ResearchInstrument.of(symbol, name, ResearchCategory.ETF, ResearchProvider.TIINGO, symbol,
                ProviderRoute.EQUITY, TradingCalendar.TRADING_DAYS, true, represents, null);
    }

    /** Action : route actions / ETF, jours de bourse, volume pertinent. */
    private static ResearchInstrument stock(String symbol, String name, String represents, String appSymbol) {
        return ResearchInstrument.of(symbol, name, ResearchCategory.STOCK, ResearchProvider.TIINGO, symbol,
                ProviderRoute.EQUITY, TradingCalendar.TRADING_DAYS, true, represents, appSymbol);
    }
}
