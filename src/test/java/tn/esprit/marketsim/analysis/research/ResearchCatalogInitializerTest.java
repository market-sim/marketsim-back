package tn.esprit.marketsim.analysis.research;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.time.LocalDate;
import java.util.Map;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;

import tn.esprit.marketsim.market.AssetRepository;

/**
 * Creation du catalogue au demarrage, sur la vraie base MySQL : deux lancements donnent les 42 symboles
 * sans doublon, une ligne existante n'est pas modifiee, la table des actifs n'est pas touchee.
 *
 * <p>Le test ne suppose rien du contenu de la base (le catalogue peut y etre deja, en tout ou en partie) :
 * il verifie la presence de chaque symbole, une seule fois, et non le nombre total de lignes. Transaction
 * annulee a la fin ; {@code ddl-auto=update} force, comme dans {@link ResearchRepositoryTest}.
 * MySQL doit etre demarre.
 */
@DataJpaTest(showSql = false, properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ResearchCatalogInitializerTest {

    @Autowired
    private ResearchInstrumentRepository instruments;

    @Autowired
    private AssetRepository assets;

    @Autowired
    private TestEntityManager em;

    /** Nombre de lignes par symbole dans la table des instruments. */
    private Map<String, Long> rowsBySymbol() {
        return instruments.findAll().stream()
                .collect(Collectors.groupingBy(ResearchInstrument::getSymbol, Collectors.counting()));
    }

    @Test
    void twoStartupsGiveTheFortyTwoSymbolsWithoutDuplicate() {
        long assetsBefore = assets.count();
        ResearchCatalogInitializer initializer = new ResearchCatalogInitializer(instruments);

        initializer.run();
        instruments.flush();
        long afterFirst = instruments.count();
        initializer.run();                                               // second demarrage
        instruments.flush();

        Map<String, Long> rows = rowsBySymbol();
        for (ResearchInstrument expected : ResearchCatalog.all()) {
            assertEquals(1L, rows.get(expected.getSymbol()), expected.getSymbol());
        }
        assertEquals(14, ResearchCatalog.pilot().size());
        assertEquals(42, ResearchCatalog.all().size());
        assertEquals(afterFirst, instruments.count(), "le second demarrage ne cree rien");
        assertEquals(0, initializer.createMissing());
        assertEquals(assetsBefore, assets.count(), "la table des actifs n'est pas touchee");
    }

    @Test
    void existingInstrumentIsNeverModified() {
        ResearchCatalogInitializer initializer = new ResearchCatalogInitializer(instruments);
        initializer.run();
        ResearchInstrument spy = instruments.findBySymbol("SPY").orElseThrow();
        spy.setActive(false);
        spy.setName("Nom modifié");
        instruments.saveAndFlush(spy);
        em.clear();

        initializer.run();
        em.clear();

        ResearchInstrument read = instruments.findBySymbol("SPY").orElseThrow();
        assertFalse(read.isActive());
        assertEquals("Nom modifié", read.getName());
    }

    @Test
    void anEmptyMinimumStartDateIsFilledAndNothingElseChanges() {
        ResearchCatalogInitializer initializer = new ResearchCatalogInitializer(instruments);
        initializer.run();
        // ligne creee avant l'ajout de la date minimale : vide, et un champ modifie a la main
        ResearchInstrument btc = instruments.findBySymbol("BTC/USD").orElseThrow();
        btc.setMinStartDate(null);
        btc.setName("Nom modifié");
        btc.setActive(false);
        instruments.saveAndFlush(btc);
        em.clear();

        initializer.run();
        em.flush();
        em.clear();

        ResearchInstrument read = instruments.findBySymbol("BTC/USD").orElseThrow();
        assertEquals(LocalDate.of(2019, 1, 1), read.getMinStartDate());
        assertEquals("Nom modifié", read.getName());
        assertFalse(read.isActive());
        assertEquals(0, initializer.fillMinStartDates(), "deja remplie : plus rien a faire");
    }

    @Test
    void aMinimumStartDateAlreadyFilledIsNeverReplaced() {
        ResearchCatalogInitializer initializer = new ResearchCatalogInitializer(instruments);
        initializer.run();
        ResearchInstrument btc = instruments.findBySymbol("BTC/USD").orElseThrow();
        btc.setMinStartDate(LocalDate.of(2017, 1, 1));
        instruments.saveAndFlush(btc);
        em.clear();

        initializer.run();
        em.clear();

        assertEquals(LocalDate.of(2017, 1, 1), instruments.findBySymbol("BTC/USD").orElseThrow().getMinStartDate());
        // les instruments sans date minimale au catalogue restent sans
        assertEquals(null, instruments.findBySymbol("SPY").orElseThrow().getMinStartDate());
    }
}
