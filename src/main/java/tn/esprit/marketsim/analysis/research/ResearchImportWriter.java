package tn.esprit.marketsim.analysis.research;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import tn.esprit.marketsim.common.NotFoundException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Module 3, donnees de recherche : ecrit en base le telechargement complet d'un instrument et sa ligne de journal,
 * dans UNE transaction par instrument (un instrument est importe en entier ou pas du tout).
 *
 * <p>Pour chaque barre recue, dans l'ordre :
 * <ol>
 *   <li>date deja recue dans la meme reponse : rejetee ({@link BarProblemCode#DUPLICATE_DATE}), la premiere est
 *       gardee ;</li>
 *   <li>invalide pour {@link ResearchBarRules} : rejetee, non enregistree, gardee dans le journal avec ses codes ;
 *       si la date etait deja en base, l'ancienne barre reste telle quelle ;</li>
 *   <li>date nouvelle : ajoutee ;</li>
 *   <li>date connue : mise a jour si une valeur differe (comparaison exacte : les prix ajustes passes changent
 *       apres chaque dividende ou division), sinon inchangee.</li>
 * </ol>
 * Les barres en base anterieures au debut autorise de l'instrument ({@link ResearchPeriod#allowedStart} : 2000-01-03
 * ou sa date de debut minimale) sont d'abord supprimees et comptees. Les barres en base DANS la periode que le
 * fournisseur n'a plus envoyees sont comptees, jamais supprimees. La premiere et la derniere date de l'instrument
 * sont ensuite recalculees sur les barres en base.
 *
 * <p>N'ecrit que dans les tables de recherche du module 3 (jamais dans la table des actifs ni dans market_series).
 */
@Component
@RequiredArgsConstructor
public class ResearchImportWriter {

    static final int MAX_REJECTED_LISTED = 500;
    static final String DUPLICATE_MESSAGE = "date reçue deux fois dans la même réponse : seule la première barre "
            + "est gardée";

    private final ResearchBarRepository bars;
    private final ResearchInstrumentRepository instruments;
    private final ResearchImportLineRepository lines;
    private final JsonMapper json;

    /** Probleme d'une barre rejetee, garde dans le journal. */
    public record RejectedBar(LocalDate date, BarProblemCode code, String message) {
    }

    /**
     * @param instrumentId instrument importe (relu dans la transaction)
     * @param period       periode demandee au fournisseur
     * @param download     barres recues, non enregistrees
     * @param durationMs   duree du telechargement, ajoutee a celle de l'ecriture
     * @return la ligne de journal enregistree
     */
    @Transactional
    public ResearchImportLine apply(ResearchImport run, Long instrumentId, ResearchPeriod period,
                                    ResearchDataProvider.Download download, LocalDateTime now, long durationMs) {
        long start = System.nanoTime();
        ResearchInstrument instrument = instruments.findById(instrumentId)
                .orElseThrow(() -> new NotFoundException("Instrument de recherche introuvable : " + instrumentId));

        // barres d'avant le debut autorise (ex. apres le report de la date de debut minimale) : supprimees
        int deletedOutOfPeriod = bars.deleteBefore(instrument, ResearchPeriod.allowedStart(instrument));

        Map<LocalDate, ResearchBar> stored = new HashMap<>();
        for (ResearchBar b : bars.findByInstrumentOrderByDateAsc(instrument)) {
            stored.put(b.getDate(), b);
        }

        Set<LocalDate> seen = new HashSet<>();
        Map<BarProblemCode, Integer> rejectedByCode = new EnumMap<>(BarProblemCode.class);
        List<RejectedBar> rejectedBars = new ArrayList<>();
        boolean truncated = false;
        List<ResearchBar> toInsert = new ArrayList<>();
        int received = 0;
        int added = 0;
        int updated = 0;
        int unchanged = 0;
        int rejected = 0;

        for (ResearchBar incoming : download.bars()) {
            received++;
            List<BarProblem> problems = seen.add(incoming.getDate())
                    ? ResearchBarRules.problems(incoming)
                    : List.of(new BarProblem(BarProblemCode.DUPLICATE_DATE, DUPLICATE_MESSAGE));
            if (!problems.isEmpty()) {
                rejected++;
                problems.stream().map(BarProblem::code).distinct()
                        .forEach(code -> rejectedByCode.merge(code, 1, Integer::sum));
                for (BarProblem p : problems) {
                    if (rejectedBars.size() < MAX_REJECTED_LISTED) {
                        rejectedBars.add(new RejectedBar(incoming.getDate(), p.code(), p.message()));
                    } else {
                        truncated = true;
                    }
                }
                continue;                                                // jamais enregistree
            }
            ResearchBar existing = stored.get(incoming.getDate());
            if (existing == null) {
                incoming.setId(null);
                incoming.setInstrument(instrument);
                incoming.setImportedAt(now);
                toInsert.add(incoming);
                added++;
            } else if (sameValues(existing, incoming)) {
                unchanged++;
            } else {
                copyValues(incoming, existing);
                existing.setImportedAt(now);
                updated++;
            }
        }
        int notReceived = (int) stored.keySet().stream().filter(d -> !seen.contains(d)).count();

        bars.saveAll(toInsert);
        bars.flush();
        instrument.setFirstDate(bars.findFirstDate(instrument).orElse(null));
        instrument.setLastDate(bars.findLastDate(instrument).orElse(null));

        ResearchImportLine line = new ResearchImportLine();
        line.setImportRun(run);
        line.setInstrument(instrument);
        line.setSymbol(instrument.getSymbol());
        line.setSuccess(true);
        line.setRequestedFrom(period.start());
        line.setRequestedTo(period.end());
        line.setReceived(received);
        line.setAdded(added);
        line.setUpdated(updated);
        line.setUnchanged(unchanged);
        line.setRejected(rejected);
        line.setNotReceived(notReceived);
        line.setDeletedOutOfPeriod(deletedOutOfPeriod);
        line.setRequests(download.requests());
        line.setRejectedByCodeJson(json.writeValueAsString(rejectedByCode));
        line.setRejectedBarsJson(json.writeValueAsString(rejectedBars));
        line.setRejectedBarsTruncated(truncated);
        line.setFirstDate(instrument.getFirstDate());
        line.setLastDate(instrument.getLastDate());
        line.setDurationMs(durationMs + (System.nanoTime() - start) / 1_000_000);
        line.setFinishedAt(now);
        return lines.save(line);
    }

    /** Toutes les valeurs de la barre sont-elles identiques (comparaison exacte) ? */
    static boolean sameValues(ResearchBar a, ResearchBar b) {
        return Objects.equals(a.getOpen(), b.getOpen())
                && Objects.equals(a.getHigh(), b.getHigh())
                && Objects.equals(a.getLow(), b.getLow())
                && Objects.equals(a.getClose(), b.getClose())
                && Objects.equals(a.getVolume(), b.getVolume())
                && Objects.equals(a.getAdjOpen(), b.getAdjOpen())
                && Objects.equals(a.getAdjHigh(), b.getAdjHigh())
                && Objects.equals(a.getAdjLow(), b.getAdjLow())
                && Objects.equals(a.getAdjClose(), b.getAdjClose())
                && Objects.equals(a.getAdjVolume(), b.getAdjVolume())
                && Objects.equals(a.getDividendCash(), b.getDividendCash())
                && Objects.equals(a.getSplitFactor(), b.getSplitFactor())
                && a.getSource() == b.getSource();
    }

    /** Recopie les valeurs recues dans la barre enregistree (l'identifiant, l'instrument et la date restent). */
    static void copyValues(ResearchBar from, ResearchBar to) {
        to.setOpen(from.getOpen());
        to.setHigh(from.getHigh());
        to.setLow(from.getLow());
        to.setClose(from.getClose());
        to.setVolume(from.getVolume());
        to.setAdjOpen(from.getAdjOpen());
        to.setAdjHigh(from.getAdjHigh());
        to.setAdjLow(from.getAdjLow());
        to.setAdjClose(from.getAdjClose());
        to.setAdjVolume(from.getAdjVolume());
        to.setDividendCash(from.getDividendCash());
        to.setSplitFactor(from.getSplitFactor());
        to.setSource(from.getSource());
    }
}
