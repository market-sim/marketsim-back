package tn.esprit.marketsim.analysis.research;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;
import tn.esprit.marketsim.analysis.research.ResearchImportViews.Detail;
import tn.esprit.marketsim.analysis.research.ResearchImportViews.Line;
import tn.esprit.marketsim.analysis.research.ResearchImportViews.Page;
import tn.esprit.marketsim.analysis.research.ResearchImportViews.Summary;
import tn.esprit.marketsim.analysis.research.ResearchImportViews.Totals;
import tn.esprit.marketsim.analysis.research.ResearchImportWriter.RejectedBar;
import tn.esprit.marketsim.common.NotFoundException;
import tn.esprit.marketsim.user.User;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, donnees de recherche : import en base (un instrument, ou tous les instruments actifs un par un) et
 * journal des imports.
 *
 * <ul>
 *   <li>Chaque import retelecharge TOUT l'historique de l'instrument (de sa date de debut a la veille) : les prix
 *       ajustes passes changent apres chaque dividende ou division. L'ecriture est faite par
 *       {@link ResearchImportWriter}, une transaction par instrument.</li>
 *   <li>Erreur sur un instrument (ticker inconnu, reseau...) : sa ligne de journal la note, et l'import passe au
 *       suivant.</li>
 *   <li>Limite de requetes atteinte ({@link QuotaExceededException}) : arret propre. Ce qui est fait reste en
 *       base, le journal note les instruments restants et l'heure a partir de laquelle reprendre.</li>
 *   <li>Un seul import a la fois sur le serveur : un second recoit 409.</li>
 * </ul>
 *
 * <p>Cette classe n'est pas transactionnelle : chaque instrument est valide des que son ecriture est finie.
 */
@Slf4j
@Service
public class ResearchImportService {

    static final int MAX_PAGE_SIZE = 100;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.FRENCH);

    private final ResearchInstrumentRepository instruments;
    private final ResearchImportRepository imports;
    private final ResearchImportLineRepository lines;
    private final ResearchImportWriter writer;
    private final Map<ResearchProvider, ResearchDataProvider> providers = new EnumMap<>(ResearchProvider.class);
    private final JsonMapper json;
    private final Clock clock;
    private final AtomicBoolean running = new AtomicBoolean(false);

    @Autowired
    public ResearchImportService(ResearchInstrumentRepository instruments, ResearchImportRepository imports,
                                 ResearchImportLineRepository lines, ResearchImportWriter writer,
                                 List<ResearchDataProvider> providers, JsonMapper json) {
        this(instruments, imports, lines, writer, providers, json, Clock.systemDefaultZone());
    }

    ResearchImportService(ResearchInstrumentRepository instruments, ResearchImportRepository imports,
                          ResearchImportLineRepository lines, ResearchImportWriter writer,
                          List<ResearchDataProvider> providers, JsonMapper json, Clock clock) {
        this.instruments = instruments;
        this.imports = imports;
        this.lines = lines;
        this.writer = writer;
        providers.forEach(p -> this.providers.put(p.provider(), p));
        this.json = json;
        this.clock = clock;
    }

    /** Un import est-il en cours sur ce serveur ? (un instantane n'est pas cree pendant un import) */
    public boolean isRunning() {
        return running.get();
    }

    // ----- imports -----

    /**
     * Importe un instrument du catalogue (actif ou non).
     *
     * @throws NotFoundException       symbole absent du catalogue (404)
     * @throws ResearchSourceException 409 si un import est deja en cours
     */
    public Detail importOne(String symbol, User admin) {
        String wanted = symbol == null ? "" : symbol.trim().toUpperCase(Locale.ROOT);
        if (wanted.isEmpty()) {
            throw new IllegalArgumentException("Symbole manquant (ex. SPY ou BTC/USD).");
        }
        ResearchInstrument instrument = instruments.findBySymbol(wanted)
                .orElseThrow(() -> new NotFoundException("« " + wanted + " » n'est pas dans le catalogue de "
                        + "recherche du module 3."));
        return run(ImportScope.ONE_INSTRUMENT, List.of(instrument), admin);
    }

    /** Importe tous les instruments actifs, un par un, dans l'ordre des symboles. */
    public Detail importAllActive(User admin) {
        return run(ImportScope.ALL_ACTIVE, instruments.findByActiveTrueOrderBySymbolAsc(), admin);
    }

    private Detail run(ImportScope scope, List<ResearchInstrument> targets, User admin) {
        if (!running.compareAndSet(false, true)) {
            throw new ResearchSourceException(HttpStatus.CONFLICT,
                    "Un import de données de recherche est déjà en cours : attendez qu'il se termine.");
        }
        try {
            ResearchImport run = new ResearchImport();
            run.setScope(scope);
            run.setStatus(ImportStatus.RUNNING);
            run.setLaunchedById(admin == null ? null : admin.getId());
            run.setLaunchedByEmail(admin == null || admin.getEmail() == null ? "inconnu" : admin.getEmail());
            run.setStartedAt(now());
            run.setInstrumentCount(targets.size());
            run = imports.save(run);

            int imported = 0;
            int failed = 0;
            for (int i = 0; i < targets.size(); i++) {
                ResearchInstrument instrument = targets.get(i);
                long start = System.nanoTime();
                ResearchPeriod period = null;
                try {
                    ResearchDataProvider provider = providerFor(instrument);
                    period = ResearchPeriod.resolve(instrument, null, null, clock.instant());
                    ResearchDataProvider.Download download = provider.dailyBars(instrument, period);
                    writer.apply(run, instrument.getId(), period, download, now(), elapsedMs(start));
                    imported++;
                } catch (QuotaExceededException e) {
                    lines.save(failedLine(run, instrument, period, e, start));
                    List<String> remaining = targets.subList(i, targets.size()).stream()
                            .map(ResearchInstrument::getSymbol).toList();
                    LocalDateTime resume = LocalDateTime.ofInstant(e.retryAt(), clock.getZone())
                            .truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
                    run.setStatus(ImportStatus.STOPPED_QUOTA);
                    run.setRemainingSymbols(String.join(", ", remaining));
                    run.setResumeAfter(resume);
                    run.setMessage("Arrêt sur limite de requêtes après " + imported + " instrument(s) importé(s) sur "
                            + targets.size() + ". " + e.getMessage() + " Reprendre après le " + TIME.format(resume)
                            + " pour : " + String.join(", ", remaining) + ".");
                    log.warn("Module 3 : import {} arrêté sur limite de requêtes, reste {}", run.getId(), remaining);
                    return finish(run);
                } catch (RuntimeException e) {
                    failed++;
                    log.warn("Module 3 : import de {} en erreur : {}", instrument.getSymbol(), e.getMessage());
                    lines.save(failedLine(run, instrument, period, e, start));
                }
            }
            if (failed == 0) {
                run.setStatus(ImportStatus.COMPLETED);
                run.setMessage(imported + " instrument(s) importé(s).");
            } else if (imported == 0) {
                run.setStatus(ImportStatus.FAILED);
                run.setMessage("Aucun instrument importé : " + failed + " en erreur (voir le détail).");
            } else {
                run.setStatus(ImportStatus.COMPLETED_WITH_ERRORS);
                run.setMessage(imported + " instrument(s) importé(s), " + failed + " en erreur (voir le détail).");
            }
            return finish(run);
        } finally {
            running.set(false);
        }
    }

    private Detail finish(ResearchImport run) {
        run.setFinishedAt(now());
        return detail(imports.save(run));
    }

    private ResearchDataProvider providerFor(ResearchInstrument instrument) {
        ResearchDataProvider provider = providers.get(instrument.getProvider());
        if (provider == null) {
            throw ResearchSourceException.unavailable("Aucun fournisseur disponible pour " + instrument.getProvider()
                    + ".");
        }
        String problem = provider.configurationProblem();
        if (problem != null) {
            throw ResearchSourceException.unavailable(problem);
        }
        return provider;
    }

    /** Ligne de journal d'un instrument en erreur : rien n'a ete ecrit pour lui. */
    private ResearchImportLine failedLine(ResearchImport run, ResearchInstrument instrument, ResearchPeriod period,
                                          RuntimeException error, long start) {
        ResearchImportLine line = new ResearchImportLine();
        line.setImportRun(run);
        line.setInstrument(instrument);
        line.setSymbol(instrument.getSymbol());
        line.setSuccess(false);
        if (period != null) {
            line.setRequestedFrom(period.start());
            line.setRequestedTo(period.end());
        }
        line.setRequests(error instanceof ResearchSourceException source ? source.requests() : 0);
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        line.setError(message.length() <= 1000 ? message : message.substring(0, 999) + "…");
        line.setFirstDate(instrument.getFirstDate());
        line.setLastDate(instrument.getLastDate());
        line.setDurationMs(elapsedMs(start));
        line.setFinishedAt(now());
        return line;
    }

    // ----- journal -----

    /** Imports du plus recent au plus ancien. */
    public Page list(int page, int size) {
        int p = Math.max(0, page);
        int s = Math.min(MAX_PAGE_SIZE, Math.max(1, size));
        org.springframework.data.domain.Page<ResearchImport> found =
                imports.findAllByOrderByStartedAtDescIdDesc(PageRequest.of(p, s));
        return new Page(found.getContent().stream().map(ResearchImportService::summary).toList(),
                found.getTotalElements(), p, s);
    }

    /** Detail d'un import, avec une ligne par instrument. */
    public Detail detail(Long id) {
        return detail(imports.findById(id)
                .orElseThrow(() -> new NotFoundException("Import de données de recherche introuvable : " + id)));
    }

    private Detail detail(ResearchImport run) {
        List<Line> rows = lines.findByImportRunOrderByIdAsc(run).stream().map(this::line).toList();
        int imported = 0;
        int failed = 0;
        int received = 0;
        int added = 0;
        int updated = 0;
        int unchanged = 0;
        int rejected = 0;
        int notReceived = 0;
        int deleted = 0;
        int requests = 0;
        for (Line l : rows) {
            if (l.success()) {
                imported++;
            } else {
                failed++;
            }
            received += l.received();
            added += l.added();
            updated += l.updated();
            unchanged += l.unchanged();
            rejected += l.rejected();
            notReceived += l.notReceived();
            deleted += l.deletedOutOfPeriod();
            requests += l.requests();
        }
        return new Detail(summary(run), new Totals(imported, failed, received, added, updated, unchanged, rejected,
                notReceived, deleted, requests), rows);
    }

    static Summary summary(ResearchImport run) {
        List<String> remaining = run.getRemainingSymbols() == null || run.getRemainingSymbols().isBlank()
                ? List.of() : Arrays.stream(run.getRemainingSymbols().split(",")).map(String::trim).toList();
        return new Summary(run.getId(), run.getScope(), run.getStatus(), run.getLaunchedByEmail(), run.getStartedAt(),
                run.getFinishedAt(), run.getInstrumentCount(), run.getMessage(), remaining, run.getResumeAfter());
    }

    private Line line(ResearchImportLine l) {
        Map<String, Integer> byCode = new LinkedHashMap<>();
        if (l.getRejectedByCodeJson() != null) {
            for (Map.Entry<String, JsonNode> e : json.readTree(l.getRejectedByCodeJson()).properties()) {
                byCode.put(e.getKey(), e.getValue().asInt());
            }
        }
        List<RejectedBar> rejectedBars = l.getRejectedBarsJson() == null ? List.of()
                : new ArrayList<>(Arrays.asList(json.readValue(l.getRejectedBarsJson(), RejectedBar[].class)));
        return new Line(l.getSymbol(), l.isSuccess(), l.getRequestedFrom(), l.getRequestedTo(), l.getReceived(),
                l.getAdded(), l.getUpdated(), l.getUnchanged(), l.getRejected(), l.getNotReceived(),
                l.getDeletedOutOfPeriod(), l.getRequests(),
                byCode, rejectedBars, l.isRejectedBarsTruncated(), l.getError(), l.getFirstDate(), l.getLastDate(),
                l.getDurationMs());
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS);
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }
}
