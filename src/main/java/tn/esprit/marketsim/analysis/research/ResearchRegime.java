package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;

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
 * Module 3, donnees de recherche : probabilites des regimes d'un instrument a une date, calculees par le FILTRE
 * AVANT (seuls cette date et les jours precedents). Lignes inserees en lots par {@link ResearchRegimeService} et
 * jamais modifiees ({@code @Immutable}, sans setter).
 */
@Entity
@Immutable
@Table(name = "research_regime", uniqueConstraints = @UniqueConstraint(name = "uk_research_regime",
        columnNames = { "regime_set_id", "instrument_id", "regime_date" }))
@Getter
@NoArgsConstructor
public class ResearchRegime {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "regime_set_id", nullable = false, foreignKey = @ForeignKey(name = "fk_research_regime_set"))
    private ResearchRegimeSet regimeSet;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "instrument_id", nullable = false,
            foreignKey = @ForeignKey(name = "fk_research_regime_instrument"))
    private ResearchInstrument instrument;

    @Column(name = "regime_date", nullable = false)
    private LocalDate regimeDate;

    @Column(name = "p_haussier_calme", nullable = false)
    private double haussierCalme;

    @Column(name = "p_baissier_neutre", nullable = false)
    private double baissierNeutre;

    @Column(name = "p_agite", nullable = false)
    private double agite;

    /** Regime le plus probable. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(32)")
    private RegimeCode regime;
}
