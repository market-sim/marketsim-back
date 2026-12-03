package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.List;

/**
 * Module 3, donnees de recherche : catalogue initial, les 14 instruments du pilote (voir CLAUDE.md,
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
