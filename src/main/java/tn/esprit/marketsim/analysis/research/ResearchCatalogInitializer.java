package tn.esprit.marketsim.analysis.research;

import java.util.List;

import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Module 3, donnees de recherche : cree au demarrage les instruments du catalogue ({@link ResearchCatalog})
 * absents de la base. Idempotent : un redemarrage ne cree aucun doublon (controle par symbole, plus la
 * contrainte d'unicite en base), et une ligne existante n'est jamais modifiee (un instrument mis de cote
 * ou des dates deja remplies restent tels quels), sauf pour remplir sa date de debut minimale si elle est vide
 * ({@link #fillMinStartDates}).
 *
 * <p>Separe du DataInitializer commun (package config) pour ne pas toucher au code des autres modules ;
 * ne lit ni n'ecrit la table des actifs.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ResearchCatalogInitializer implements CommandLineRunner {

    private final ResearchInstrumentRepository instruments;

    @Override
    public void run(String... args) {
        int created = createMissing();
        if (created > 0) {
            log.info("Module 3 : {} instrument(s) de recherche cree(s)", created);
        }
        int filled = fillMinStartDates();
        if (filled > 0) {
            log.info("Module 3 : date de debut minimale remplie pour {} instrument(s) de recherche", filled);
        }
    }

    /**
     * Seule modification permise d'une ligne existante : remplir la date de debut minimale du catalogue si elle
     * est vide en base. Une date deja remplie (meme differente) et tous les autres champs restent tels quels.
     */
    int fillMinStartDates() {
        int filled = 0;
        for (ResearchInstrument expected : ResearchCatalog.pilot()) {
            if (expected.getMinStartDate() == null) {
                continue;
            }
            ResearchInstrument stored = instruments.findBySymbol(expected.getSymbol()).orElse(null);
            if (stored != null && stored.getMinStartDate() == null) {
                stored.setMinStartDate(expected.getMinStartDate());
                instruments.save(stored);
                filled++;
            }
        }
        return filled;
    }

    /** Cree les instruments du catalogue absents de la base ; renvoie leur nombre. */
    int createMissing() {
        List<ResearchInstrument> missing = ResearchCatalog.pilot().stream()
                .filter(i -> !instruments.existsBySymbol(i.getSymbol()))
                .toList();
        instruments.saveAll(missing);
        return missing.size();
    }
}
