package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Module 3, donnees de recherche : une seance (barre journaliere) d'un instrument. Une seule barre par
 * instrument et par date (contrainte {@code uk_research_bar_instrument_date}).
 *
 * <p>Convention des prix (voir CLAUDE.md) : tous les calculs (indicateurs, signaux, execution, frais,
 * stop-loss / take-profit, valeur du portefeuille) utilisent les prix AJUSTES des divisions et des dividendes ;
 * les prix bruts ne servent qu'a l'affichage. Le volume ajuste l'est des divisions.
 *
 * <p>Pleine precision : les prix sont des {@code Double} (colonne DOUBLE, sans nombre de decimales impose),
 * donc enregistres tels que recus, sans arrondi. Les valeurs sont des objets (et non des types primitifs)
 * pour que {@link ResearchBarRules} signale une valeur absente au lieu de lire 0. Les volumes sont facultatifs.
 *
 * <p>Les noms de colonnes des prix finissent par {@code _price} pour eviter les mots reserves SQL
 * ({@code open}, {@code close}) ; la date est en {@code bar_date} pour la meme raison.
 */
@Entity
@Table(name = "research_bar",
        uniqueConstraints = @UniqueConstraint(name = "uk_research_bar_instrument_date",
                columnNames = { "instrument_id", "bar_date" }))
@Getter
@Setter
@NoArgsConstructor
public class ResearchBar {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "instrument_id", nullable = false,
            foreignKey = @ForeignKey(name = "fk_research_bar_instrument"))
    private ResearchInstrument instrument;

    /** Date de la seance. */
    @Column(name = "bar_date", nullable = false)
    private LocalDate date;

    // ----- Prix bruts (affichage seulement) -----

    @Column(name = "open_price", nullable = false)
    private Double open;

    @Column(name = "high_price", nullable = false)
    private Double high;

    @Column(name = "low_price", nullable = false)
    private Double low;

    @Column(name = "close_price", nullable = false)
    private Double close;

    /** Volume brut, facultatif. */
    @Column(name = "volume")
    private Double volume;

    // ----- Prix ajustes des divisions et des dividendes (tous les calculs) -----

    @Column(name = "adj_open", nullable = false)
    private Double adjOpen;

    @Column(name = "adj_high", nullable = false)
    private Double adjHigh;

    @Column(name = "adj_low", nullable = false)
    private Double adjLow;

    @Column(name = "adj_close", nullable = false)
    private Double adjClose;

    /** Volume ajuste des divisions, facultatif (decimal : une division peut le rendre non entier). */
    @Column(name = "adj_volume")
    private Double adjVolume;

    // ----- Evenements de la seance -----

    /** Dividende en especes verse ce jour-la (0 s'il n'y en a pas). */
    @Column(nullable = false)
    private Double dividendCash;

    /** Facteur de division ce jour-la (1 s'il n'y en a pas, 2 pour une division par deux du titre). */
    @Column(nullable = false)
    private Double splitFactor;

    // ----- Origine -----

    /** Fournisseur dont vient la barre. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(32)")
    private ResearchProvider source;

    /** Date de l'import. */
    @Column(nullable = false)
    private LocalDateTime importedAt;

    /**
     * Fabrique pour une cryptomonnaie : ni dividende ni division, donc prix ajustes = prix bruts,
     * volume ajuste = volume brut, dividende 0 et facteur de division 1.
     */
    public static ResearchBar crypto(ResearchInstrument instrument, LocalDate date, Double open, Double high,
            Double low, Double close, Double volume, ResearchProvider source, LocalDateTime importedAt) {
        ResearchBar b = new ResearchBar();
        b.instrument = instrument;
        b.date = date;
        b.open = open;
        b.high = high;
        b.low = low;
        b.close = close;
        b.volume = volume;
        b.adjOpen = open;
        b.adjHigh = high;
        b.adjLow = low;
        b.adjClose = close;
        b.adjVolume = volume;
        b.dividendCash = 0.0;
        b.splitFactor = 1.0;
        b.source = source;
        b.importedAt = importedAt;
        return b;
    }
}
