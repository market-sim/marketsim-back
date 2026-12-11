package tn.esprit.marketsim.analysis.research.ai;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.annotation.JsonInclude;

import tn.esprit.marketsim.analysis.research.ResearchExportFiles;
import tn.esprit.marketsim.common.NotFoundException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, ecrans de l'IA (phase 8) : resultats de recherche des phases 4 (validation glissante) et 5 (test unique
 * sur des instruments jamais vus), pour les expliquer dans l'onglet d'administration « Recherche IA ».
 *
 * <p>LECTURE SEULE : le service ne fait que relire les fichiers ecrits par les scripts hors ligne
 * ({@code walk_forward.py}, {@code holdout.py}) dans le dossier d'export ({@code app.analysis.research.export-dir}) ;
 * il ne recalcule rien et n'ecrit rien. Les empreintes des CSV cites par chaque {@code description.json} sont
 * recalculees (octets bruts, comme les scripts) et comparees.
 *
 * <p>Ces fichiers ne sont PAS dans le depot : sur une autre machine, ils manquent. Chaque phase est alors renvoyee
 * avec {@code available = false} et un message clair, sans erreur, pour que le reste de l'onglet fonctionne.
 */
@Service
public class ResearchResultsService {

    /** Dossiers relatifs au dossier d'export (noms fixes des sorties des phases 4 et 5). */
    public static final String PHASE4_DIR = "walkforward-pilote-v1";
    public static final String PHASE5_DIR = "test-etendu-v1/test";

    private final ResearchExportFiles files;
    private final JsonMapper json;

    public ResearchResultsService(JsonMapper json,
                                  @Value("${app.analysis.research.export-dir:${user.home}/marketsim-research}")
                                  String exportDir) {
        this.json = json;
        this.files = new ResearchExportFiles(exportDir);
    }

    /** Empreinte d'un fichier de sortie : celle annoncee par la description et celle recalculee. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record FileCheck(String file, String expectedSha256, String actualSha256, boolean present,
                            boolean identical) {
    }

    /**
     * Phase 4 : validation glissante du meta-labeling (6 plis, 12 configurations), avec et sans regimes.
     *
     * @param summaries     une ligne par configuration et par reference (champs de {@code results.summaries})
     * @param configurations libelles et reglages des 12 configurations
     * @param folds          dates des plis (validation, fenetre de choix, nombre de lignes)
     * @param retainedMinusStrategyOnly diagnostic ajoute APRES les resultats (affichage seulement)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Phase4(boolean available, String message, String directory, String generatedAt,
                         String selectionRule, String regimesRule, String bootstrapRule, String deltaDefinition,
                         String retained, JsonNode decision, String regimes, JsonNode summaries,
                         JsonNode configurations, JsonNode folds, JsonNode retainedMinusStrategyOnly,
                         List<FileCheck> files) {

        static Phase4 missing(String message) {
            return new Phase4(false, message, PHASE4_DIR, null, null, null, null, null, null, null, null, null, null,
                    null, null, null);
        }
    }

    /**
     * Phase 5 : test unique sur les instruments jamais vus. {@code decision} est la conclusion selon la regle ecrite
     * avant le test ({@code conclusionRule}), sur le bloc principal seulement.
     *
     * @param results     une ligne par bloc et par approche ({@code results.csv})
     * @param comparisons comparaisons appariees (retenue − strategie seule, retenue − v1), par bloc
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Phase5(boolean available, String message, String directory, String generatedAt, String run,
                         String frozenAt, String manifestSha256, String commit, String commitDate,
                         String conclusionRule, JsonNode decision, JsonNode blocks, JsonNode approaches,
                         JsonNode counts, JsonNode thresholds, JsonNode results, JsonNode comparisons,
                         String strategyOnlyCarryOver, JsonNode limits, List<FileCheck> files) {

        static Phase5 missing(String message) {
            return new Phase5(false, message, PHASE5_DIR, null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null);
        }
    }

    public record Results(Phase4 phase4, Phase5 phase5) {
    }

    /** Resultats des deux phases ; une phase dont les fichiers manquent est marquee indisponible. */
    public Results results() {
        return new Results(phase4(), phase5());
    }

    Phase4 phase4() {
        JsonNode d;
        try {
            d = description(PHASE4_DIR);
        } catch (NotFoundException e) {
            return Phase4.missing(absent("phase 4 (validation glissante)", PHASE4_DIR));
        } catch (IllegalArgumentException e) {
            return Phase4.missing(e.getMessage());
        }
        JsonNode rules = d.path("rules");
        JsonNode results = d.path("results");
        return new Phase4(true, null, PHASE4_DIR, text(d, "generatedAt"), text(rules, "selection"),
                text(rules, "regimes"), text(rules, "bootstrap"), text(rules, "delta"), text(results, "retained"),
                node(results, "decision"), text(results, "regimes"), node(results, "summaries"),
                node(d, "configurations"), node(d, "folds"),
                node(d.path("diagnosticsAddedAfterResults"), "retainedMinusStrategyOnly"),
                checks(PHASE4_DIR, d.path("outputs"), List.of("folds.csv", "configurations.csv")));
    }

    Phase5 phase5() {
        JsonNode d;
        try {
            d = description(PHASE5_DIR);
        } catch (NotFoundException e) {
            return Phase5.missing(absent("phase 5 (test sur des instruments jamais vus)", PHASE5_DIR));
        } catch (IllegalArgumentException e) {
            return Phase5.missing(e.getMessage());
        }
        JsonNode rules = d.path("rules");
        return new Phase5(true, null, PHASE5_DIR, text(d, "generatedAt"), text(d, "run"),
                text(d.path("frozen"), "frozenAt"), text(d.path("frozen"), "manifestSha256"),
                text(d.path("commit"), "commit"), text(d.path("commit"), "date"), text(rules, "conclusion"),
                node(d, "decision"), node(rules, "blocks"), node(rules, "approaches"), node(d, "counts"),
                node(d, "thresholds"), node(d, "results"), node(d, "comparisons"),
                text(d.path("strategyOnlyCarryOver"), "rule"), node(d, "limits"),
                checks(PHASE5_DIR, d.path("outputs"), List.of("results.csv", "comparisons.csv")));
    }

    private String absent(String phase, String dir) {
        return "Fichiers de la " + phase + " absents : " + dir + "/description.json est introuvable dans le dossier "
                + "d'export des données de recherche. Ces fichiers ne sont pas dans le dépôt : ils n'existent que sur la "
                + "machine où les scripts hors ligne ont été lancés.";
    }

    private JsonNode description(String dir) {
        Path file = files.inExportDir(dir + "/description.json");
        try {
            JsonNode node = json.readTree(ResearchExportFiles.readText(file));
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("Fichier JSON illisible : " + files.relative(file));
            }
            return node;
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Fichier JSON illisible : " + files.relative(file));
        }
    }

    /** Empreintes recalculees des CSV annonces par {@code outputs} (octets bruts, comme les scripts Python). */
    private List<FileCheck> checks(String dir, JsonNode outputs, List<String> names) {
        List<FileCheck> list = new ArrayList<>();
        for (String name : names) {
            String expected = text(outputs, name);
            String actual = null;
            try {
                actual = ResearchExportFiles.fileSha256(files.inExportDir(dir + "/" + name));
            } catch (NotFoundException | IllegalArgumentException e) {
                // fichier absent : signale par present = false
            }
            list.add(new FileCheck(name, expected, actual, actual != null, actual != null && actual.equals(expected)));
        }
        return list;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v.asString();
    }

    private static JsonNode node(JsonNode node, String field) {
        JsonNode v = node.path(field);
        return v.isMissingNode() || v.isNull() ? null : v;
    }
}
