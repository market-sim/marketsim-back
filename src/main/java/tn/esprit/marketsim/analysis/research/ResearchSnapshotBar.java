package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.time.LocalDateTime;

import org.hibernate.annotations.Immutable;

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

/**
 * Module 3, donnees de recherche : copie complete d'une barre de {@link ResearchBar} dans un instantane. Une seule
 * barre par instantane, instrument et date ({@code uk_research_snapshot_bar}).
 *
 * <p>{@code @Immutable} : Hibernate n'ecrit jamais une modification de ces lignes, et il n'y a pas de setter.
 * Elles sont creees par une seule requete {@code INSERT ... SELECT} (voir {@link ResearchSnapshotBarRepository})
 * et supprimees seulement avec leur instantane. Memes noms de colonnes que {@code research_bar}.
 */
@Entity
@Immutable
@Table(name = "research_snapshot_bar",
        uniqueConstraints = @UniqueConstraint(name = "uk_research_snapshot_bar",
                columnNames = { "snapshot_id", "instrument_id", "bar_date" }))
@Getter
@NoArgsConstructor
public class ResearchSnapshotBar {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "snapshot_id", nullable = false,
            foreignKey = @ForeignKey(name = "fk_research_snapshot_bar_snapshot"))
    private ResearchSnapshot snapshot;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "instrument_id", nullable = false,
            foreignKey = @ForeignKey(name = "fk_research_snapshot_bar_instrument"))
    private ResearchInstrument instrument;

    @Column(name = "bar_date", nullable = false)
    private LocalDate date;

    @Column(name = "open_price", nullable = false)
    private Double open;

    @Column(name = "high_price", nullable = false)
    private Double high;

    @Column(name = "low_price", nullable = false)
    private Double low;

    @Column(name = "close_price", nullable = false)
    private Double close;

    @Column(name = "volume")
    private Double volume;

    @Column(name = "adj_open", nullable = false)
    private Double adjOpen;

    @Column(name = "adj_high", nullable = false)
    private Double adjHigh;

    @Column(name = "adj_low", nullable = false)
    private Double adjLow;

    @Column(name = "adj_close", nullable = false)
    private Double adjClose;

    @Column(name = "adj_volume")
    private Double adjVolume;

    @Column(name = "dividend_cash", nullable = false)
    private Double dividendCash;

    @Column(name = "split_factor", nullable = false)
    private Double splitFactor;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(32)")
    private ResearchProvider source;

    /** Date de l'import d'origine dans research_bar (hors empreinte : ce n'est pas une donnee de marche). */
    @Column(name = "imported_at", nullable = false)
    private LocalDateTime importedAt;
}
