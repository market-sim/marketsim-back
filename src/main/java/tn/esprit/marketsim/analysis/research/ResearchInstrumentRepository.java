package tn.esprit.marketsim.analysis.research;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ResearchInstrumentRepository extends JpaRepository<ResearchInstrument, Long> {

    Optional<ResearchInstrument> findBySymbol(String symbol);

    boolean existsBySymbol(String symbol);

    /** Instruments utilises, par ordre alphabetique du symbole. */
    List<ResearchInstrument> findByActiveTrueOrderBySymbolAsc();
}
