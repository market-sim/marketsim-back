package tn.esprit.marketsim.analysis.research;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ResearchRegimeSetRepository extends JpaRepository<ResearchRegimeSet, Long> {

    Optional<ResearchRegimeSet> findBySha256(String sha256);

    boolean existsByNameIgnoreCase(String name);

    List<ResearchRegimeSet> findBySnapshot(ResearchSnapshot snapshot);

    List<ResearchRegimeSet> findAllByOrderByRegisteredAtDescIdDesc();
}
