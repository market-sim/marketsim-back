package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ResearchBarRepository extends JpaRepository<ResearchBar, Long> {

    /** Barres d'un instrument du {@code from} au {@code to} inclus, de la plus ancienne a la plus recente. */
    List<ResearchBar> findByInstrumentAndDateBetweenOrderByDateAsc(ResearchInstrument instrument, LocalDate from,
            LocalDate to);

    /** Toutes les barres d'un instrument, de la plus ancienne a la plus recente. */
    List<ResearchBar> findByInstrumentOrderByDateAsc(ResearchInstrument instrument);

    /** Barres d'un instrument jusqu'a une date incluse (coupure d'un instantane), triees par date. */
    List<ResearchBar> findByInstrumentAndDateLessThanEqualOrderByDateAsc(ResearchInstrument instrument,
            LocalDate cutoff);

    /** Premiere date connue pour un instrument ; vide s'il n'a encore aucune barre. */
    @Query("select min(b.date) from ResearchBar b where b.instrument = :instrument")
    Optional<LocalDate> findFirstDate(@Param("instrument") ResearchInstrument instrument);

    /** Derniere date connue pour un instrument ; vide s'il n'a encore aucune barre. */
    @Query("select max(b.date) from ResearchBar b where b.instrument = :instrument")
    Optional<LocalDate> findLastDate(@Param("instrument") ResearchInstrument instrument);

    /** Nombre de barres d'un instrument. */
    long countByInstrument(ResearchInstrument instrument);

    /**
     * Supprime les barres d'un instrument anterieures a une date (exclue) ; renvoie leur nombre. Requete groupee :
     * a appeler avant de charger les barres de l'instrument dans la transaction.
     */
    @Modifying
    @Query("delete from ResearchBar b where b.instrument = :instrument and b.date < :start")
    int deleteBefore(@Param("instrument") ResearchInstrument instrument, @Param("start") LocalDate start);

    /** Dates d'un instrument, triees (calendrier de reference : celui de SPY). */
    @Query("select b.date from ResearchBar b where b.instrument = :instrument order by b.date")
    List<LocalDate> findDates(@Param("instrument") ResearchInstrument instrument);

    /** Dates des barres des autres instruments d'une route (controle du calendrier de reference lui-meme). */
    @Query("select distinct b.date from ResearchBar b where b.instrument.route = :route and b.instrument <> :excluded")
    List<LocalDate> findDatesOfOtherInstruments(@Param("route") ProviderRoute route,
            @Param("excluded") ResearchInstrument excluded);
}
