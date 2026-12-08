package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.List;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** Lecture seule : les lignes sont inserees en lots par {@link ResearchRegimeService}. */
public interface ResearchRegimeRepository extends JpaRepository<ResearchRegime, Long> {

    /** Regimes d'un instrument entre deux dates (incluses), par date. */
    List<ResearchRegime> findByRegimeSetAndInstrumentAndRegimeDateBetweenOrderByRegimeDate(
            ResearchRegimeSet regimeSet, ResearchInstrument instrument, LocalDate from, LocalDate to);

    long countByRegimeSet(ResearchRegimeSet regimeSet);

    /** Regime le plus probable de chaque instrument et de chaque date du jeu. */
    @Query("select new tn.esprit.marketsim.analysis.research.RegimePoint(r.instrument.symbol, r.regimeDate, r.regime)"
            + " from ResearchRegime r where r.regimeSet = :regimeSet")
    List<RegimePoint> points(@Param("regimeSet") ResearchRegimeSet regimeSet);
}
