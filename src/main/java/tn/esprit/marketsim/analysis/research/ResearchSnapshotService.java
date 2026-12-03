package tn.esprit.marketsim.analysis.research;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tn.esprit.marketsim.analysis.research.ResearchQualityService.InstrumentBars;
import tn.esprit.marketsim.analysis.research.ResearchQualityService.Summary;
import tn.esprit.marketsim.common.NotFoundException;
import tn.esprit.marketsim.user.User;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, donnees de recherche : instantanes figes des barres de recherche.
 *
 * <p>Creation, dans UNE transaction :
 * <ol>
 *   <li>lecture des barres de research_bar des instruments choisis, jusqu'a la coupure incluse ;</li>
 *   <li>empreinte ({@link SnapshotHash}), comptes par instrument et resume du rapport de qualite de ces barres ;</li>
 *   <li>enregistrement de l'instantane, puis copie des barres par une seule requete {@code INSERT ... SELECT} ;</li>
 *   <li>nouveau calcul de l'empreinte sur les barres copiees : si elle differe (un import a ecrit entre-temps),
 *       tout est annule.</li>
 * </ol>
 *
 * <p>Un instantane ne se modifie jamais (aucune methode ne le fait). Il ne se supprime que s'il n'est utilise par
 * rien ({@link ResearchSnapshotUsage}).
 */
@Service
public class ResearchSnapshotService {

    static final int MAX_NAME = 100;
    static final int MAX_NOTES = 2000;
    static final int DEFAULT_PAGE_SIZE = 1000;
    static final int MAX_PAGE_SIZE = 10_000;
    static final String REFERENCE_SYMBOL = ResearchQualityService.REFERENCE_SYMBOL;

    private final ResearchInstrumentRepository instruments;
    private final ResearchBarRepository bars;
    private final ResearchSnapshotRepository snapshots;
    private final ResearchSnapshotBarRepository snapshotBars;
    private final ResearchQualityService quality;
    private final ResearchImportService imports;
    private final List<ResearchSnapshotUsage> usages;
    private final JsonMapper json;
    private final Clock clock;

    /** Demande de creation. Tout est facultatif sauf le nom. */
    public record CreateRequest(String name, LocalDate cutoffDate, List<String> symbols, String notes) {
    }

    /** Un instrument dans un instantane. */
    public record InstrumentSummary(String symbol, int bars, LocalDate firstDate, LocalDate lastDate) {
    }

    /** Un instantane, sans ses barres. */
    public record SnapshotSummary(Long id, String name, LocalDateTime createdAt, String createdByEmail,
                                  LocalDate cutoffDate, int instrumentCount, long totalBars, String sha256,
                                  long durationMs) {
    }

    /** Un instantane, ses instruments et le resume de qualite au moment du gel. */
    public record SnapshotDetail(SnapshotSummary snapshot, String notes, List<InstrumentSummary> instruments,
                                 List<Summary> quality) {
    }

    /** Une page de barres d'un instrument dans un instantane (meme format que l'apercu). */
    public record BarPage(Long snapshotId, String symbol, int page, int size, long total,
                          List<ResearchPreview.Bar> items) {
    }

    /**
     * Resultat de la verification d'integrite.
     *
     * @param intact      meme empreinte et memes comptes par instrument que lors de la creation
     * @param differences ce qui differe, en francais (vide si intact)
     */
    public record Integrity(Long snapshotId, String name, boolean intact, String storedSha256, String computedSha256,
                            long storedTotal, long actualTotal, List<String> differences, LocalDateTime checkedAt) {
    }

    @Autowired
    public ResearchSnapshotService(ResearchInstrumentRepository instruments, ResearchBarRepository bars,
                                   ResearchSnapshotRepository snapshots, ResearchSnapshotBarRepository snapshotBars,
                                   ResearchQualityService quality, ResearchImportService imports,
                                   List<ResearchSnapshotUsage> usages, JsonMapper json) {
        this(instruments, bars, snapshots, snapshotBars, quality, imports, usages, json, Clock.systemDefaultZone());
    }

    ResearchSnapshotService(ResearchInstrumentRepository instruments, ResearchBarRepository bars,
                            ResearchSnapshotRepository snapshots, ResearchSnapshotBarRepository snapshotBars,
                            ResearchQualityService quality, ResearchImportService imports,
                            List<ResearchSnapshotUsage> usages, JsonMapper json, Clock clock) {
        this.instruments = instruments;
        this.bars = bars;
        this.snapshots = snapshots;
        this.snapshotBars = snapshotBars;
        this.quality = quality;
        this.imports = imports;
        this.usages = usages;
        this.json = json;
        this.clock = clock;
    }

    // ----- creation -----

    /**
     * @throws IllegalArgumentException    nom vide ou trop long, notes trop longues, coupure introuvable, instrument
     *                                     sans barre avant la coupure (400)
     * @throws NotFoundException           symbole absent du catalogue (404)
     * @throws ResearchConflictException   nom deja pris, import en cours, donnees modifiees pendant la creation (409)
     */
    @Transactional
    public SnapshotDetail create(CreateRequest request, User admin) {
        long start = System.nanoTime();
        if (request == null) {
            throw new IllegalArgumentException("Demande vide : le nom de l'instantané est obligatoire.");
        }
        String name = request.name() == null ? "" : request.name().trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("Le nom de l'instantané est obligatoire.");
        }
        if (name.length() > MAX_NAME) {
            throw new IllegalArgumentException("Le nom de l'instantané dépasse " + MAX_NAME + " caractères.");
        }
        String notes = request.notes() == null || request.notes().isBlank() ? null : request.notes().trim();
        if (notes != null && notes.length() > MAX_NOTES) {
            throw new IllegalArgumentException("Les notes dépassent " + MAX_NOTES + " caractères.");
        }
        if (snapshots.existsByNameIgnoreCase(name)) {
            throw new ResearchConflictException("Un instantané porte déjà le nom « " + name + " ».");
        }
        if (imports.isRunning()) {
            throw new ResearchConflictException("Un import de données de recherche est en cours : attendez sa fin "
                    + "avant de figer les données.");
        }

        List<ResearchInstrument> chosen = chosenInstruments(request.symbols());
        LocalDate cutoff = request.cutoffDate() != null ? request.cutoffDate() : defaultCutoff();

        // 1. lecture des barres jusqu'a la coupure
        List<InstrumentBars> frozen = new ArrayList<>();
        List<String> empty = new ArrayList<>();
        for (ResearchInstrument instrument : chosen) {
            List<ResearchBar> list = bars.findByInstrumentAndDateLessThanEqualOrderByDateAsc(instrument, cutoff);
            if (list.isEmpty()) {
                empty.add(instrument.getSymbol());
            }
            frozen.add(new InstrumentBars(instrument, list));
        }
        if (!empty.isEmpty()) {
            throw new IllegalArgumentException("Aucune barre jusqu'au " + cutoff + " pour : " + String.join(", ", empty)
                    + ". Importez ces instruments ou retirez-les de l'instantané.");
        }

        // 2. empreinte, comptes, qualite
        List<SnapshotRow> rows = new ArrayList<>();
        List<InstrumentSummary> perInstrument = new ArrayList<>();
        for (InstrumentBars f : frozen) {
            f.bars().forEach(b -> rows.add(SnapshotRow.of(f.instrument().getSymbol(), b)));
            perInstrument.add(new InstrumentSummary(f.instrument().getSymbol(), f.bars().size(),
                    f.bars().get(0).getDate(), f.bars().get(f.bars().size() - 1).getDate()));
        }
        perInstrument.sort(java.util.Comparator.comparing(InstrumentSummary::symbol));
        String sha256 = SnapshotHash.of(rows);
        List<Summary> qualitySummary = quality.summaries(frozen, cutoff);

        // 3. enregistrement et copie
        ResearchSnapshot snapshot = new ResearchSnapshot();
        snapshot.setName(name);
        snapshot.setCreatedAt(LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS));
        snapshot.setCreatedById(admin == null ? null : admin.getId());
        snapshot.setCreatedByEmail(admin == null || admin.getEmail() == null ? "inconnu" : admin.getEmail());
        snapshot.setCutoffDate(cutoff);
        snapshot.setInstrumentCount(chosen.size());
        snapshot.setTotalBars(rows.size());
        snapshot.setSha256(sha256);
        snapshot.setInstrumentsJson(json.writeValueAsString(perInstrument));
        snapshot.setQualityJson(json.writeValueAsString(qualitySummary));
        snapshot.setNotes(notes);
        snapshot = snapshots.saveAndFlush(snapshot);

        int copied = snapshotBars.copyFromResearchBars(snapshot.getId(),
                chosen.stream().map(ResearchInstrument::getId).toList(), cutoff);

        // 4. verification sur les barres copiees
        String copiedHash = SnapshotHash.of(snapshotBars.findRows(snapshot));
        if (copied != rows.size() || !copiedHash.equals(sha256)) {
            throw new ResearchConflictException("Les barres de recherche ont changé pendant la création de "
                    + "l'instantané (" + rows.size() + " lues, " + copied + " copiées) : rien n'a été enregistré. "
                    + "Réessayez quand aucun import n'est en cours.");
        }
        snapshot.setDurationMs((System.nanoTime() - start) / 1_000_000);
        return detail(snapshot);
    }

    /** Instruments choisis (sans doublon), ou tous les actifs. */
    private List<ResearchInstrument> chosenInstruments(List<String> symbols) {
        if (symbols == null || symbols.stream().allMatch(s -> s == null || s.isBlank())) {
            List<ResearchInstrument> active = instruments.findByActiveTrueOrderBySymbolAsc();
            if (active.isEmpty()) {
                throw new IllegalArgumentException("Aucun instrument de recherche actif.");
            }
            return active;
        }
        Map<String, ResearchInstrument> chosen = new LinkedHashMap<>();
        for (String symbol : symbols) {
            if (symbol == null || symbol.isBlank()) {
                continue;
            }
            String wanted = symbol.trim().toUpperCase(Locale.ROOT);
            chosen.computeIfAbsent(wanted, s -> instruments.findBySymbol(s)
                    .orElseThrow(() -> new NotFoundException("« " + s + " » n'est pas dans le catalogue de "
                            + "recherche du module 3.")));
        }
        return new ArrayList<>(chosen.values());
    }

    /** Coupure par defaut : la derniere date de SPY en base (calendrier de reference). */
    private LocalDate defaultCutoff() {
        return instruments.findBySymbol(REFERENCE_SYMBOL).flatMap(bars::findLastDate)
                .orElseThrow(() -> new IllegalArgumentException("Aucune barre " + REFERENCE_SYMBOL + " en base : "
                        + "précisez la date de coupure."));
    }

    // ----- lecture -----

    /** Instantanes du plus recent au plus ancien. */
    @Transactional(readOnly = true)
    public List<SnapshotSummary> list() {
        return snapshots.findAllByOrderByCreatedAtDescIdDesc().stream().map(ResearchSnapshotService::summary).toList();
    }

    @Transactional(readOnly = true)
    public SnapshotDetail detail(Long id) {
        return detail(find(id));
    }

    private SnapshotDetail detail(ResearchSnapshot s) {
        List<InstrumentSummary> perInstrument = Arrays.asList(json.readValue(s.getInstrumentsJson(),
                InstrumentSummary[].class));
        List<Summary> qualitySummary = s.getQualityJson() == null ? List.of()
                : Arrays.asList(json.readValue(s.getQualityJson(), Summary[].class));
        return new SnapshotDetail(summary(s), s.getNotes(), perInstrument, qualitySummary);
    }

    /** Barres d'un instrument dans un instantane, par date. */
    @Transactional(readOnly = true)
    public BarPage bars(Long id, String symbol, int page, int size) {
        ResearchSnapshot snapshot = find(id);
        String wanted = symbol == null ? "" : symbol.trim();
        // symbole cherche parmi ceux de l'instantane, sans tenir compte des majuscules
        String found = Arrays.stream(json.readValue(snapshot.getInstrumentsJson(), InstrumentSummary[].class))
                .map(InstrumentSummary::symbol).filter(s -> s.equalsIgnoreCase(wanted)).findFirst().orElse(null);
        ResearchInstrument instrument = found == null ? null : instruments.findBySymbol(found).orElse(null);
        if (instrument == null) {
            throw new NotFoundException("« " + wanted + " » n'est pas dans l'instantané « " + snapshot.getName()
                    + " ».");
        }
        int p = Math.max(0, page);
        int s = size <= 0 ? DEFAULT_PAGE_SIZE : Math.min(MAX_PAGE_SIZE, size);
        Page<ResearchSnapshotBar> pageOfBars = snapshotBars.findBySnapshotAndInstrumentOrderByDateAsc(snapshot,
                instrument, PageRequest.of(p, s));
        return new BarPage(snapshot.getId(), found, p, s, pageOfBars.getTotalElements(),
                pageOfBars.getContent().stream().map(ResearchPreview.Bar::of).toList());
    }

    /** Recalcule l'empreinte et les comptes par instrument, et les compare a ceux de la creation. */
    @Transactional(readOnly = true)
    public Integrity integrity(Long id) {
        ResearchSnapshot snapshot = find(id);
        List<SnapshotRow> rows = snapshotBars.findRows(snapshot);
        String computed = SnapshotHash.of(rows);
        List<String> differences = new ArrayList<>();
        if (!computed.equals(snapshot.getSha256())) {
            differences.add("Empreinte différente : au moins une barre a été modifiée, ajoutée ou supprimée.");
        }
        if (rows.size() != snapshot.getTotalBars()) {
            differences.add("Nombre total de barres : " + snapshot.getTotalBars() + " attendues, " + rows.size()
                    + " trouvées.");
        }
        Map<String, List<SnapshotRow>> bySymbol = new TreeMap<>();
        rows.forEach(r -> bySymbol.computeIfAbsent(r.symbol(), k -> new ArrayList<>()).add(r));
        for (InstrumentSummary expected : json.readValue(snapshot.getInstrumentsJson(), InstrumentSummary[].class)) {
            List<SnapshotRow> found = bySymbol.getOrDefault(expected.symbol(), List.of());
            LocalDate first = found.stream().map(SnapshotRow::date).min(LocalDate::compareTo).orElse(null);
            LocalDate last = found.stream().map(SnapshotRow::date).max(LocalDate::compareTo).orElse(null);
            if (found.size() != expected.bars() || !java.util.Objects.equals(first, expected.firstDate())
                    || !java.util.Objects.equals(last, expected.lastDate())) {
                differences.add(expected.symbol() + " : " + expected.bars() + " barres du " + expected.firstDate()
                        + " au " + expected.lastDate() + " attendues, " + found.size() + " trouvées"
                        + (found.isEmpty() ? "" : " du " + first + " au " + last) + ".");
            }
        }
        return new Integrity(snapshot.getId(), snapshot.getName(), differences.isEmpty(), snapshot.getSha256(),
                computed, snapshot.getTotalBars(), rows.size(), differences,
                LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS));
    }

    // ----- suppression -----

    /** @throws ResearchConflictException l'instantane est utilise (409) */
    @Transactional
    public void delete(Long id) {
        ResearchSnapshot snapshot = find(id);
        List<String> usedBy = usages.stream().flatMap(u -> u.usagesOf(snapshot).stream()).toList();
        if (!usedBy.isEmpty()) {
            throw new ResearchConflictException("L'instantané « " + snapshot.getName() + " » est utilisé par : "
                    + String.join(", ", usedBy) + ". Supprimez d'abord ces éléments.");
        }
        snapshotBars.deleteBySnapshot(snapshot);
        snapshots.delete(snapshot);
    }

    private ResearchSnapshot find(Long id) {
        return snapshots.findById(id)
                .orElseThrow(() -> new NotFoundException("Instantané de recherche introuvable : " + id));
    }

    static SnapshotSummary summary(ResearchSnapshot s) {
        return new SnapshotSummary(s.getId(), s.getName(), s.getCreatedAt(), s.getCreatedByEmail(), s.getCutoffDate(),
                s.getInstrumentCount(), s.getTotalBars(), s.getSha256(), s.getDurationMs());
    }
}
