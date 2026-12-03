package tn.esprit.marketsim.analysis.research;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * Module 3, donnees de recherche : periode effective d'un telechargement (bornes incluses).
 *
 * <ul>
 *   <li>Debut = la plus tardive entre la date demandee, {@link ResearchCatalog#REQUESTED_START} (2000-01-03) et
 *       la date de debut minimale de l'instrument (ex. 2019-01-01 pour BTC/USD). Le fournisseur commence de
 *       lui-meme a la premiere cotation si elle est plus tardive.</li>
 *   <li>Fin = au plus la veille du jour en cours : la barre du jour est incomplete (seance en cours, ou cloture
 *       pas encore publiee) et n'est jamais prise. Le « jour en cours » se compte a l'heure de New York pour les
 *       actions et les ETF (marche americain), en UTC pour la crypto (les barres journalieres de Tiingo vont de
 *       minuit a minuit UTC).</li>
 * </ul>
 *
 * <p>Le constructeur est prive : une periode ne peut venir que de {@link #resolve}, donc un fournisseur ne peut
 * jamais recevoir une periode qui contient le jour en cours.
 */
public final class ResearchPeriod {

    /** Fuseau du marche americain des actions. */
    public static final ZoneId EQUITY_ZONE = ZoneId.of("America/New_York");

    private final LocalDate start;
    private final LocalDate end;

    private ResearchPeriod(LocalDate start, LocalDate end) {
        this.start = start;
        this.end = end;
    }

    /** Fuseau qui fixe le « jour en cours » d'une route. */
    public static ZoneId zone(ProviderRoute route) {
        return route == ProviderRoute.CRYPTO ? ZoneOffset.UTC : EQUITY_ZONE;
    }

    /** Derniere journee complete : la veille du jour en cours dans le fuseau de la route. */
    public static LocalDate lastCompleteDay(ProviderRoute route, Instant now) {
        return now.atZone(zone(route)).toLocalDate().minusDays(1);
    }

    /**
     * Periode d'un instrument : tient compte de sa route (fuseau du jour en cours) et de sa date de debut
     * minimale ({@link ResearchInstrument#getMinStartDate()}).
     *
     * @param from date de debut demandee, ou null
     * @param to   date de fin demandee, ou null (= derniere journee complete)
     * @throws IllegalArgumentException debut apres la fin, ou aucune journee complete dans la periode (400)
     */
    public static ResearchPeriod resolve(ResearchInstrument instrument, LocalDate from, LocalDate to, Instant now) {
        return resolve(instrument.getRoute(), instrument.getMinStartDate(), from, to, now);
    }

    /**
     * Debut autorise d'un instrument : la plus tardive entre 2000-01-03 et sa date de debut minimale. Aucune barre
     * anterieure n'est demandee au fournisseur, et l'import supprime celles qui seraient encore en base.
     */
    public static LocalDate allowedStart(ResearchInstrument instrument) {
        return allowedStart(instrument.getMinStartDate());
    }

    static LocalDate allowedStart(LocalDate minStart) {
        return minStart != null && minStart.isAfter(ResearchCatalog.REQUESTED_START)
                ? minStart : ResearchCatalog.REQUESTED_START;
    }

    /** Periode sans date de debut minimale propre (seulement 2000-01-03). */
    public static ResearchPeriod resolve(ProviderRoute route, LocalDate from, LocalDate to, Instant now) {
        return resolve(route, null, from, to, now);
    }

    /**
     * @param minStart date de debut minimale de l'instrument, ou null
     */
    static ResearchPeriod resolve(ProviderRoute route, LocalDate minStart, LocalDate from, LocalDate to,
                                  Instant now) {
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException("La date de début (" + from + ") est après la date de fin (" + to + ").");
        }
        LocalDate floor = allowedStart(minStart);
        LocalDate start = from == null || from.isBefore(floor) ? floor : from;
        LocalDate last = lastCompleteDay(route, now);
        LocalDate end = to == null || to.isAfter(last) ? last : to;
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("Aucune journée complète dans la période demandée (du " + start
                    + " au " + end + "). La dernière journée complète est le " + last
                    + " : la séance du jour n'est jamais prise, elle est incomplète. Aucune donnée avant le "
                    + floor + " pour cet instrument.");
        }
        return new ResearchPeriod(start, end);
    }

    public LocalDate start() {
        return start;
    }

    public LocalDate end() {
        return end;
    }

    /** La date est-elle dans la periode (bornes incluses) ? */
    public boolean contains(LocalDate date) {
        return date != null && !date.isBefore(start) && !date.isAfter(end);
    }

    @Override
    public String toString() {
        return start + " -> " + end;
    }
}
