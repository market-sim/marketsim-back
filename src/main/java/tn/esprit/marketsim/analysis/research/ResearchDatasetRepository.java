package tn.esprit.marketsim.analysis.research;

import java.util.List;
import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;

public interface ResearchDatasetRepository extends JpaRepository<ResearchDataset, Long> {

    Optional<ResearchDataset> findBySha256(String sha256);

    boolean existsByNameIgnoreCase(String name);

    List<ResearchDataset> findBySnapshot(ResearchSnapshot snapshot);

    List<ResearchDataset> findAllByOrderByRegisteredAtDescIdDesc();
}
