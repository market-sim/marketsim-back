package tn.esprit.marketsim.analysis.research.ai;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tn.esprit.marketsim.analysis.research.ResearchExportFiles;
import tn.esprit.marketsim.analysis.research.ai.ResearchResultsService.FileCheck;
import tools.jackson.databind.json.JsonMapper;

/**
 * Resultats des phases 4 et 5 relus dans le dossier d'export (phase 8) : fichiers presents, absents (autre machine),
 * illisibles, CSV modifie. Fichiers SYNTHETIQUES au format des scripts, dans un dossier temporaire.
 */
class ResearchResultsServiceTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @TempDir
    Path dir;

    private ResearchResultsService service() {
        return new ResearchResultsService(JSON, dir.toString());
    }

    private void write(String file, String text) throws IOException {
        Path path = dir.resolve(file);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text, StandardCharsets.UTF_8);
    }

    private String sha(String file) {
        return ResearchExportFiles.fileSha256(dir.resolve(file));
    }

    /** Phase 4 synthetique : la description cite les empreintes de ses deux CSV. */
    private void phase4() throws IOException {
        write("walkforward-pilote-v1/folds.csv", "fold,config\n1,lr_C1.0_v2\n");
        write("walkforward-pilote-v1/configurations.csv", "config,meanDelta\nlr_C1.0_v2,0.0042\n");
        write("walkforward-pilote-v1/description.json", """
                {"generatedAt": "2026-12-09T20:59:07",
                 "rules": {"selection": "regle de choix", "regimes": "regle des regimes", "bootstrap": "2000 tirages",
                           "delta": "ecart"},
                 "results": {"retained": "lr_C1.0_v2", "decision": ["phrase 1", "phrase 2"], "regimes": "texte",
                             "summaries": [{"config": "lr_C1.0_v2", "meanDelta": 0.0042, "retained": true}]},
                 "configurations": [{"id": "lr_C1.0_v2", "label": "Regression logistique (C=1), v2"}],
                 "folds": [{"fold": 1}],
                 "diagnosticsAddedAfterResults": {"retainedMinusStrategyOnly": {"meanDiff": -0.0014}},
                 "outputs": {"folds.csv": "%s", "configurations.csv": "%s"}}
                """.formatted(sha("walkforward-pilote-v1/folds.csv"),
                sha("walkforward-pilote-v1/configurations.csv")));
    }

    private void phase5() throws IOException {
        write("test-etendu-v1/test/results.csv", "block,approach\nprincipal,lr_C1.0_v2\n");
        write("test-etendu-v1/test/comparisons.csv", "block,comparison\nprincipal,retenue_moins_v1\n");
        write("test-etendu-v1/test/description.json", """
                {"generatedAt": "2026-12-10T17:19:02+01:00", "run": "premier lancement",
                 "frozen": {"manifestSha256": "7630", "frozenAt": "2026-12-10T14:25:42+01:00"},
                 "commit": {"commit": "b0b6c0f9", "date": "2026-12-10T14:49:13+01:00"},
                 "rules": {"conclusion": "regle ecrite avant", "blocks": [{"id": "principal", "decisive": true}],
                           "approaches": {"lr_C1.0_v2": "retenue"}},
                 "decision": {"retenue_moins_v1": "Pas d'apport demontre des regimes."},
                 "counts": {"principal": {"trades": 3522}}, "thresholds": {"lr_C1.0_v2": 0.31},
                 "results": [{"block": "principal", "approach": "lr_C1.0_v2", "delta": 0.0002}],
                 "comparisons": [{"block": "principal", "comparison": "retenue_moins_v1"}],
                 "strategyOnlyCarryOver": {"rule": "ensemble reporte"}, "limits": ["limite 1"],
                 "outputs": {"results.csv": "%s", "comparisons.csv": "%s"}}
                """.formatted(sha("test-etendu-v1/test/results.csv"), sha("test-etendu-v1/test/comparisons.csv")));
    }

    @Test
    void bothPhasesAreReadWithTheirRulesAndVerifiedFiles() throws IOException {
        phase4();
        phase5();
        ResearchResultsService.Results r = service().results();

        ResearchResultsService.Phase4 p4 = r.phase4();
        assertTrue(p4.available());
        assertNull(p4.message());
        assertEquals("regle de choix", p4.selectionRule());
        assertEquals("lr_C1.0_v2", p4.retained());
        assertEquals(2, p4.decision().size());
        assertEquals(0.0042, p4.summaries().get(0).path("meanDelta").asDouble());
        assertEquals(-0.0014, p4.retainedMinusStrategyOnly().path("meanDiff").asDouble());
        assertTrue(p4.files().stream().allMatch(FileCheck::identical), p4.files().toString());

        ResearchResultsService.Phase5 p5 = r.phase5();
        assertTrue(p5.available());
        assertEquals("2026-12-10T14:25:42+01:00", p5.frozenAt());
        assertEquals("b0b6c0f9", p5.commit());
        assertEquals("regle ecrite avant", p5.conclusionRule());
        assertEquals("Pas d'apport demontre des regimes.", p5.decision().path("retenue_moins_v1").asString());
        assertEquals("ensemble reporte", p5.strategyOnlyCarryOver());
        assertEquals(1, p5.results().size());
        assertEquals(List.of("results.csv", "comparisons.csv"), p5.files().stream().map(FileCheck::file).toList());
        assertTrue(p5.files().stream().allMatch(FileCheck::identical));
    }

    @Test
    void missingFilesGiveAClearMessageInsteadOfAnError() {
        ResearchResultsService.Results r = service().results();
        assertFalse(r.phase4().available());
        assertFalse(r.phase5().available());
        assertTrue(r.phase4().message().contains("walkforward-pilote-v1/description.json"), r.phase4().message());
        assertTrue(r.phase4().message().contains("ne sont pas dans le dépôt"), r.phase4().message());
        assertTrue(r.phase5().message().contains("test-etendu-v1/test/description.json"), r.phase5().message());
        assertNull(r.phase5().results());
    }

    @Test
    void onePhaseCanBeMissingWhileTheOtherIsShown() throws IOException {
        phase5();
        ResearchResultsService.Results r = service().results();
        assertFalse(r.phase4().available());
        assertTrue(r.phase5().available());
    }

    @Test
    void anUnreadableDescriptionIsReportedNotThrown() throws IOException {
        write("walkforward-pilote-v1/description.json", "{ pas du json");
        ResearchResultsService.Phase4 p4 = service().results().phase4();
        assertFalse(p4.available());
        assertTrue(p4.message().startsWith("Fichier JSON illisible"), p4.message());
    }

    @Test
    void aModifiedOrMissingCsvIsFlaggedButTheResultsStayReadable() throws IOException {
        phase4();
        phase5();
        write("walkforward-pilote-v1/folds.csv", "fold,config\n1,modifie\n");
        Files.delete(dir.resolve("test-etendu-v1/test/comparisons.csv"));
        ResearchResultsService.Results r = service().results();

        FileCheck folds = r.phase4().files().get(0);
        assertTrue(folds.present());
        assertFalse(folds.identical());
        assertTrue(r.phase4().files().get(1).identical());

        FileCheck comparisons = r.phase5().files().get(1);
        assertFalse(comparisons.present());
        assertFalse(comparisons.identical());
        assertNull(comparisons.actualSha256());
        assertTrue(r.phase5().available(), "la description reste lisible");
    }
}
