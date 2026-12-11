package tn.esprit.marketsim.analysis.research.ai;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import lombok.RequiredArgsConstructor;
import tn.esprit.marketsim.analysis.research.ResearchBacktestService;

/**
 * Module 3, service IA (phase 6) : routes d'administration, reservees a l'ADMIN ({@code @PreAuthorize}, comme le reste
 * de l'administration de la recherche) ; un utilisateur ordinaire recoit 403, sans jeton 401.
 *
 * <pre>
 *   GET  /api/analysis/admin/research/ai/status         etat du service (toujours 200 : reachable = joignable ou non),
 *                                                       comparaison avec le registre (par l'empreinte de la fiche)
 *   GET  /api/analysis/admin/research/ai/model          fiche du modele servi (relaie GET /model du service)
 *   POST /api/analysis/admin/research/ai/parity-check   { rows?, all?, testDirectory? } : variables Java contre le CSV
 *                                                       exporte, probabilites du service contre le test de la phase 5
 *   POST /api/analysis/admin/research/ai/snapshots/{id}/backtest   (phase 7) { symbol, type, params?, from?, to? } :
 *                                                       backtest FILTRE sur un instantane fige, reglages d'etiquetage
 *   POST /api/analysis/admin/research/ai/backtest-parity           (phase 7) { symbols?, oneAtATime?, testDirectory? } :
 *                                                       moteur filtre contre le jeu de donnees et predictions.csv
 *   GET  /api/analysis/admin/research/ai/results        (phase 8) resultats des phases 4 et 5, relus en LECTURE SEULE
 *                                                       dans le dossier d'export (available = false si absents)
 * </pre>
 *
 * <p>Le modele servi est EXPLORATOIRE (non valide par un test propre) : son statut est dans chaque reponse.
 * Service arrete ou trop lent : 503 avec un message en francais.
 */
@RestController
@RequestMapping("/api/analysis/admin/research/ai")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class ResearchAiController {

    private final IaService ia;
    private final AiBacktestFilterService filter;
    private final AiBacktestParityService parity;
    private final ResearchResultsService results;

    @GetMapping("/status")
    public IaService.StatusView status() {
        return ia.status();
    }

    @GetMapping("/model")
    public IaApi.ModelInfo model() {
        return ia.model();
    }

    @PostMapping("/parity-check")
    public IaService.ParityReport parityCheck(@RequestBody(required = false) IaService.ParityRequest request) {
        return ia.parityCheck(request);
    }

    @PostMapping("/snapshots/{id}/backtest")
    public AiBacktestFilterService.SnapshotBacktest snapshotBacktest(
            @PathVariable Long id, @RequestBody ResearchBacktestService.Request request) {
        return filter.snapshotBacktest(id, request);
    }

    @GetMapping("/results")
    public ResearchResultsService.Results results() {
        return results.results();
    }

    @PostMapping("/backtest-parity")
    public AiBacktestParityService.ParityReport backtestParity(
            @RequestBody(required = false) AiBacktestParityService.ParityRequest request) {
        return parity.check(request);
    }
}
