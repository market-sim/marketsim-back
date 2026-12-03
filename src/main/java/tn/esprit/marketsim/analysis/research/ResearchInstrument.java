package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Module 3, donnees de recherche : un instrument dont on telecharge l'historique pour la recherche (IA du
 * module 3). Table propre au module 3 : elle ne remplace ni ne modifie la table des actifs (module 5), ni
 * market_series (module 6). Le lien eventuel avec un actif de l'application passe par {@link #appSymbol},
 * un simple texte, sans cle etrangere.
 *
 * <p>Les enumerations sont stockees en VARCHAR (et non en ENUM MySQL), comme Strategy.type : ajouter une
 * valeur plus tard ne demande pas de modifier la colonne.
 */
@Entity
@Table(name = "research_instrument",
        uniqueConstraints = @UniqueConstraint(name = "uk_research_instrument_symbol", columnNames = "symbol"))
@Getter
@Setter
@NoArgsConstructor
public class ResearchInstrument {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Symbole interne, unique (ex. SPY, BTC/USD). */
    @Column(nullable = false, length = 32)
    private String symbol;

    /** Nom de l'instrument (ex. SPDR S&P 500 ETF Trust). */
    @Column(nullable = false, length = 100)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(32)")
    private ResearchCategory category;

    /** Fournisseur des cours. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(32)")
    private ResearchProvider provider;

    /** Ticker chez le fournisseur (ex. SPY, btcusd). */
    @Column(nullable = false, length = 32)
    private String providerTicker;

    /** Route chez le fournisseur : actions et ETF, ou crypto. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(32)")
    private ProviderRoute route;

    /** Jours de bourse ou 7 jours sur 7. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(32)")
    private TradingCalendar calendar;

    /** Le volume a-t-il un sens pour cet instrument ? (non pour BTC/USD : volume des seules places suivies). */
    @Column(nullable = false)
    private boolean volumeRelevant;

    /** Ce que l'instrument represente (ex. « S&P 500 », « euro face au dollar »). */
    @Column(nullable = false, length = 120)
    private String represents;

    /** Symbole de l'actif lie dans l'application (ex. AAPL), ou null s'il n'y en a pas. */
    @Column(length = 32)
    private String appSymbol;

    /** Instrument utilise ou mis de cote. */
    @Column(nullable = false)
    private boolean active;

    /**
     * Date de debut minimale propre a l'instrument, ou null. Le telechargement commence a la plus tardive des
     * dates : 2000-01-03, celle-ci, et la premiere cotation (ex. BTC/USD : 2019-01-01, voir
     * {@link ResearchCatalog#BITCOIN_MIN_START}).
     */
    @Column(name = "min_start_date")
    private LocalDate minStartDate;

    /** Premiere date de cours en base. Recalculee a chaque import (etape 3). */
    private LocalDate firstDate;

    /** Derniere date de cours en base. Recalculee a chaque import (etape 3). */
    private LocalDate lastDate;

    /** Fabrique : instrument actif, sans date (pas de constructeur : Jackson l'utiliserait pour le JSON). */
    public static ResearchInstrument of(String symbol, String name, ResearchCategory category, ResearchProvider provider,
            String providerTicker, ProviderRoute route, TradingCalendar calendar, boolean volumeRelevant,
            String represents, String appSymbol) {
        ResearchInstrument i = new ResearchInstrument();
        i.symbol = symbol;
        i.name = name;
        i.category = category;
        i.provider = provider;
        i.providerTicker = providerTicker;
        i.route = route;
        i.calendar = calendar;
        i.volumeRelevant = volumeRelevant;
        i.represents = represents;
        i.appSymbol = appSymbol;
        i.active = true;
        return i;
    }
}
