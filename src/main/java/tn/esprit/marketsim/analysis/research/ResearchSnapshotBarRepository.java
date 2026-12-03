package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.List;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ResearchSnapshotBarRepository extends JpaRepository<ResearchSnapshotBar, Long> {

    /**
     * Copie dans un instantane les barres de research_bar des instruments donnes, jusqu'a la coupure incluse, en
     * une seule requete SQL (quelques secondes au lieu de dizaines de milliers d'insertions une a une). Renvoie le
     * nombre de barres copiees.
     */
    @Modifying
    @Query(nativeQuery = true, value = """
            insert into research_snapshot_bar (snapshot_id, instrument_id, bar_date, open_price, high_price,
                low_price, close_price, volume, adj_open, adj_high, adj_low, adj_close, adj_volume, dividend_cash,
                split_factor, source, imported_at)
            select :snapshotId, b.instrument_id, b.bar_date, b.open_price, b.high_price, b.low_price, b.close_price,
                b.volume, b.adj_open, b.adj_high, b.adj_low, b.adj_close, b.adj_volume, b.dividend_cash,
                b.split_factor, b.source, b.imported_at
            from research_bar b
            where b.instrument_id in (:instrumentIds) and b.bar_date <= :cutoff
            """)
    int copyFromResearchBars(@Param("snapshotId") Long snapshotId, @Param("instrumentIds") List<Long> instrumentIds,
                             @Param("cutoff") LocalDate cutoff);

    /** Toutes les barres d'un instantane, reduites aux champs de l'empreinte (dans un ordre quelconque). */
    @Query("""
            select new tn.esprit.marketsim.analysis.research.SnapshotRow(i.symbol, b.date, b.open, b.high, b.low,
                b.close, b.volume, b.adjOpen, b.adjHigh, b.adjLow, b.adjClose, b.adjVolume, b.dividendCash,
                b.splitFactor, b.source)
            from ResearchSnapshotBar b join b.instrument i
            where b.snapshot = :snapshot
            """)
    List<SnapshotRow> findRows(@Param("snapshot") ResearchSnapshot snapshot);

    /** Toutes les barres d'un instrument dans un instantane, par date. */
    List<ResearchSnapshotBar> findBySnapshotAndInstrumentOrderByDateAsc(ResearchSnapshot snapshot,
            ResearchInstrument instrument);

    /** Barres d'un instrument dans un instantane, par date, une page a la fois. */
    Page<ResearchSnapshotBar> findBySnapshotAndInstrumentOrderByDateAsc(ResearchSnapshot snapshot,
            ResearchInstrument instrument, Pageable pageable);

    /** Supprime les barres d'un instantane (avec lui seulement). */
    @Modifying
    @Query("delete from ResearchSnapshotBar b where b.snapshot = :snapshot")
    int deleteBySnapshot(@Param("snapshot") ResearchSnapshot snapshot);

    long countBySnapshot(ResearchSnapshot snapshot);
}
