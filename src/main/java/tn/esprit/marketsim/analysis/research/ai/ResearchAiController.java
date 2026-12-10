package tn.esprit.marketsim.analysis.research.ai;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import lombok.RequiredArgsConstructor;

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
}
