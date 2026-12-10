package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.util.List;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import lombok.RequiredArgsConstructor;
import tn.esprit.marketsim.analysis.research.ResearchImportViews.Detail;
import tn.esprit.marketsim.analysis.research.ResearchImportViews.Page;
import tn.esprit.marketsim.analysis.research.ResearchQualityService.Report;
import tn.esprit.marketsim.analysis.research.ResearchQualityService.Summary;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotService.BarPage;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotService.CreateRequest;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotService.Integrity;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotService.SnapshotDetail;
import tn.esprit.marketsim.analysis.research.ResearchSnapshotService.SnapshotSummary;
import tn.esprit.marketsim.user.User;

/**
 * Module 3, donnees de recherche : routes d'administration, reservees a l'ADMIN ({@code @PreAuthorize}, comme
 * le reste de l'administration du module) ; un utilisateur ordinaire recoit 403.
 *
 * <pre>
 *   GET  /api/analysis/admin/research/preview/{symbol}?from=&to=   apercu d'un telechargement, sans rien enregistrer
 *   POST /api/analysis/admin/research/import/{symbol}              importe un instrument (tout son historique)
 *   POST /api/analysis/admin/research/import-all                   importe tous les instruments actifs, un par un
 *   GET  /api/analysis/admin/research/imports?page=&size=          journal des imports, du plus recent au plus ancien
 *   GET  /api/analysis/admin/research/imports/{id}                 detail d'un import, une ligne par instrument
 *   GET  /api/analysis/admin/research/quality                      rapport de qualite, une ligne par instrument
 *   GET  /api/analysis/admin/research/quality/{symbol}             rapport de qualite complet d'un instrument
 *   POST   /api/analysis/admin/research/snapshots                  cree un instantane fige ({ name, cutoffDate?, symbols?, notes? })
 *   GET    /api/analysis/admin/research/snapshots                  liste des instantanes, sans les barres
 *   GET    /api/analysis/admin/research/snapshots/{id}             detail : instruments, comptes, dates, qualite au gel
 *   GET    /api/analysis/admin/research/snapshots/{id}/bars/{symbol}?page=&size=   barres d'un instrument, par date
 *   GET    /api/analysis/admin/research/snapshots/{id}/integrity   recalcule l'empreinte et la compare
 *   DELETE /api/analysis/admin/research/snapshots/{id}             supprime (refuse si l'instantane est utilise)
 *   POST   /api/analysis/admin/research/snapshots/{id}/backtest    backtest de recherche ({ symbol, type, params?, from?, to? }), rien d'enregistre
 *   GET    /api/analysis/admin/research/snapshots/{id}/trade-count comptage des trades des 6 strategies sur tous les instruments
 *   POST   /api/analysis/admin/research/snapshots/{id}/trade-count/export   meme comptage en CSV, dans un dossier hors du depot
 *   GET    /api/analysis/admin/research/snapshots/{id}/dataset     description du jeu de meta-labeling (rien n'est ecrit)
 *   POST   /api/analysis/admin/research/snapshots/{id}/dataset/export      jeu de meta-labeling : CSV + JSON hors du depot
 *   POST   /api/analysis/admin/research/snapshots/{id}/dataset/export-all  jeu complet (tous les trades fermes par leur strategie, pour la validation glissante)
 *   POST   /api/analysis/admin/research/snapshots/{id}/yahoo-comparison    memes backtests sur Tiingo et sur Yahoo ({ symbol, type? })
 *   POST   /api/analysis/admin/research/datasets                   enregistre un jeu exporte ({ descriptionFile })
 *   GET    /api/analysis/admin/research/datasets                   jeux de donnees enregistres
 *   POST   /api/analysis/admin/research/models                     enregistre un modele depuis sa fiche ({ modelCardFile, status?, statusNote? })
 *   GET    /api/analysis/admin/research/models                     modeles enregistres
 *   GET    /api/analysis/admin/research/models/{id}                modele avec ses metriques et sa fiche
 *   POST   /api/analysis/admin/research/snapshots/{id}/prices/export       prix ajustes de l'instantane (CSV + JSON hors du depot)
 *   POST   /api/analysis/admin/research/regimes                    enregistre des regimes calcules hors ligne ({ descriptionFile })
 *   GET    /api/analysis/admin/research/regimes                    jeux de regimes enregistres
 *   GET    /api/analysis/admin/research/regimes/{id}/series/{symbol}?from=&to=   regimes d'un instrument sur une periode
 *   GET    /api/analysis/admin/research/regimes/{id}/performance   performance des strategies par regime au jour du signal
 *   POST   /api/analysis/admin/research/regimes/{id}/performance/export   meme performance en JSON hors du depot
 * </pre>
 *
 * <p>Aucune route ne modifie un instantane.
 *
 * <p>Le symbole peut contenir une barre oblique ({@code BTC/USD}) : le motif {@code {*symbol}} prend toute la
 * fin de l'adresse, donc {@code .../preview/BTC/USD} s'ecrit tel quel (une barre encodee {@code %2F} serait
 * rejetee par le pare-feu de Spring Security).
 */
@RestController
@RequestMapping("/api/analysis/admin/research")
@PreAuthorize("hasRole('ADMIN')")
@RequiredArgsConstructor
public class ResearchAdminController {

    private final ResearchPreviewService previews;
    private final ResearchImportService imports;
    private final ResearchQualityService quality;
    private final ResearchSnapshotService snapshots;
    private final ResearchBacktestService backtests;
    private final ResearchTradeCountService tradeCounts;
    private final ResearchDatasetService datasets;
    private final ResearchYahooComparisonService yahoo;
    private final ResearchRegistryService registry;
    private final ResearchPriceExportService priceExports;
    private final ResearchRegimeService regimes;

    @GetMapping("/preview/{*symbol}")
    public ResearchPreview preview(@PathVariable String symbol,
                                   @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                                   LocalDate from,
                                   @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
                                   LocalDate to) {
        return previews.preview(withoutLeadingSlash(symbol), from, to);
    }

    @PostMapping("/import/{*symbol}")
    public Detail importOne(@PathVariable String symbol, @AuthenticationPrincipal User admin) {
        return imports.importOne(withoutLeadingSlash(symbol), admin);
    }

    @PostMapping("/import-all")
    public Detail importAll(@AuthenticationPrincipal User admin) {
        return imports.importAllActive(admin);
    }

    @GetMapping("/imports")
    public Page importList(@RequestParam(defaultValue = "0") int page,
                           @RequestParam(defaultValue = "20") int size) {
        return imports.list(page, size);
    }

    @GetMapping("/imports/{id}")
    public Detail importDetail(@PathVariable Long id) {
        return imports.detail(id);
    }

    @GetMapping("/quality")
    public List<Summary> qualityOverview() {
        return quality.overview();
    }

    @GetMapping("/quality/{*symbol}")
    public Report qualityReport(@PathVariable String symbol) {
        return quality.report(withoutLeadingSlash(symbol));
    }

    // ----- instantanes figes -----

    @PostMapping("/snapshots")
    public SnapshotDetail createSnapshot(@RequestBody CreateRequest request, @AuthenticationPrincipal User admin) {
        return snapshots.create(request, admin);
    }

    @GetMapping("/snapshots")
    public List<SnapshotSummary> snapshotList() {
        return snapshots.list();
    }

    @GetMapping("/snapshots/{id}")
    public SnapshotDetail snapshotDetail(@PathVariable Long id) {
        return snapshots.detail(id);
    }

    @GetMapping("/snapshots/{id}/bars/{*symbol}")
    public BarPage snapshotBars(@PathVariable Long id, @PathVariable String symbol,
                                @RequestParam(defaultValue = "0") int page,
                                @RequestParam(defaultValue = "1000") int size) {
        return snapshots.bars(id, withoutLeadingSlash(symbol), page, size);
    }

    @GetMapping("/snapshots/{id}/integrity")
    public Integrity snapshotIntegrity(@PathVariable Long id) {
        return snapshots.integrity(id);
    }

    @DeleteMapping("/snapshots/{id}")
    public void deleteSnapshot(@PathVariable Long id) {
        snapshots.delete(id);
    }

    // ----- backtests de recherche et comptage des trades (lecture seule) -----

    @PostMapping("/snapshots/{id}/backtest")
    public ResearchBacktestService.Result snapshotBacktest(@PathVariable Long id,
                                                           @RequestBody ResearchBacktestService.Request request) {
        return backtests.run(id, request);
    }

    @GetMapping("/snapshots/{id}/trade-count")
    public ResearchTradeCountService.Report tradeCount(@PathVariable Long id) {
        return tradeCounts.count(id);
    }

    @PostMapping("/snapshots/{id}/trade-count/export")
    public ResearchTradeCountService.Export tradeCountExport(@PathVariable Long id) {
        return tradeCounts.export(id);
    }

    // ----- jeu de donnees de meta-labeling -----

    @GetMapping("/snapshots/{id}/dataset")
    public ResearchDatasetService.Description dataset(@PathVariable Long id) {
        return datasets.describe(id);
    }

    @PostMapping("/snapshots/{id}/dataset/export")
    public ResearchDatasetService.ExportResult datasetExport(@PathVariable Long id) {
        return datasets.export(id);
    }

    @PostMapping("/snapshots/{id}/dataset/export-all")
    public ResearchDatasetService.ExportResult datasetExportAll(@PathVariable Long id) {
        return datasets.exportAllClosed(id);
    }

    // ----- comparaison avec Yahoo, jeux de donnees et modeles enregistres -----

    @PostMapping("/snapshots/{id}/yahoo-comparison")
    public ResearchYahooComparisonService.Result yahooComparison(@PathVariable Long id,
                                                                 @RequestBody ResearchYahooComparisonService.Request request) {
        return yahoo.compare(id, request);
    }

    @PostMapping("/datasets")
    public ResearchRegistryService.DatasetView registerDataset(
            @RequestBody ResearchRegistryService.RegisterDatasetRequest request, @AuthenticationPrincipal User admin) {
        return registry.registerDataset(request, admin);
    }

    @GetMapping("/datasets")
    public List<ResearchRegistryService.DatasetView> registeredDatasets() {
        return registry.datasets();
    }

    @PostMapping("/models")
    public ResearchRegistryService.ModelDetail registerModel(
            @RequestBody ResearchRegistryService.RegisterModelRequest request, @AuthenticationPrincipal User admin) {
        return registry.registerModel(request, admin);
    }

    @GetMapping("/models")
    public List<ResearchRegistryService.ModelView> registeredModels() {
        return registry.models();
    }

    @GetMapping("/models/{id}")
    public ResearchRegistryService.ModelDetail registeredModel(@PathVariable Long id) {
        return registry.model(id);
    }

    // ----- regimes de marche (HMM hors ligne) -----

    @PostMapping("/snapshots/{id}/prices/export")
    public ResearchPriceExportService.ExportResult pricesExport(@PathVariable Long id) {
        return priceExports.export(id);
    }

    @PostMapping("/regimes")
    public ResearchRegimeService.RegimeSetView registerRegimes(
            @RequestBody ResearchRegimeService.RegisterRequest request, @AuthenticationPrincipal User admin) {
        return regimes.register(request, admin);
    }

    @GetMapping("/regimes")
    public List<ResearchRegimeService.RegimeSetView> regimeSets() {
        return regimes.list();
    }

    @GetMapping("/regimes/{id}/series/{*symbol}")
    public ResearchRegimeService.Series regimeSeries(@PathVariable Long id, @PathVariable String symbol,
                                                     @RequestParam(required = false)
                                                     @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                                     @RequestParam(required = false)
                                                     @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        return regimes.series(id, withoutLeadingSlash(symbol), from, to);
    }

    @GetMapping("/regimes/{id}/performance")
    public ResearchRegimeService.Performance regimePerformance(@PathVariable Long id) {
        return regimes.performance(id);
    }

    @PostMapping("/regimes/{id}/performance/export")
    public ResearchRegimeService.PerformanceExport regimePerformanceExport(@PathVariable Long id) {
        return regimes.exportPerformance(id);
    }

    /** {@code {*symbol}} commence par la barre qui le separe du segment precedent. */
    private static String withoutLeadingSlash(String symbol) {
        return symbol.startsWith("/") ? symbol.substring(1) : symbol;
    }
}
