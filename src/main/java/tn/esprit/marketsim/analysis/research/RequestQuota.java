package tn.esprit.marketsim.analysis.research;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Module 3, donnees de recherche : limiteur des appels a un fournisseur de cours. Avant chaque requete,
 * {@link #acquire} :
 * <ol>
 *   <li>refuse tout de suite (sans appel) si un plafond est atteint : requetes de l'heure glissante, requetes du
 *       jour, symboles differents du mois. Attendre jusqu'a une heure bloquerait la requete de l'utilisateur ;
 *       le message dit quand reessayer ;</li>
 *   <li>sinon attend l'espacement minimal depuis l'appel precedent, puis compte l'appel.</li>
 * </ol>
 *
 * <p>Le jour et le mois sont comptes dans le fuseau du fournisseur (Tiingo remet ses compteurs a zero a minuit,
 * heure de New York). Les compteurs sont en memoire : ils repartent de zero au redemarrage du serveur, et ne
 * voient pas les appels faits avec la meme cle par un autre programme. Ce n'est qu'une protection : le
 * fournisseur reste juge, et sa reponse 429 est traitee par l'appelant.
 */
public class RequestQuota {

    static final Duration HOUR = Duration.ofHours(1);

    /**
     * Plafonds d'un compte.
     *
     * @param label           nom du compte dans les messages (ex. « Tiingo (compte gratuit) »)
     * @param minSpacing      ecart minimal entre deux appels
     * @param resetZone       fuseau du jour et du mois
     */
    public record Limits(String label, Duration minSpacing, int perHour, int perDay, int symbolsPerMonth,
                         ZoneId resetZone) {
    }

    /** Attente, remplacable dans les tests. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    public static final Sleeper THREAD_SLEEP = duration -> Thread.sleep(duration.toMillis());

    private final Limits limits;
    private final Clock clock;
    private final Sleeper sleeper;

    /** Instants des appels de l'heure glissante, du plus ancien au plus recent. */
    private final Deque<Instant> lastHour = new ArrayDeque<>();
    private LocalDate day;
    private int dayCount;
    private YearMonth month;
    private final Set<String> monthSymbols = new HashSet<>();
    /** Instant a partir duquel le prochain appel peut partir (espacement). */
    private Instant nextAllowed;

    public RequestQuota(Limits limits, Clock clock, Sleeper sleeper) {
        this.limits = limits;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    /**
     * Reserve un appel pour ce symbole. {@code synchronized} : les appels passent un par un.
     *
     * @throws QuotaExceededException (503) un plafond est atteint ; aucun appel n'est compte. Elle donne
     *                                l'instant ou reessayer : fin de l'heure glissante, minuit ou 1er du mois.
     */
    public synchronized void acquire(String symbol) throws InterruptedException {
        Instant now = clock.instant();
        rollPeriods(now);
        dropOlderThanAnHour(now);

        if (lastHour.size() >= limits.perHour()) {
            Instant retryAt = lastHour.peekFirst().plus(HOUR);
            throw new QuotaExceededException("Limite de " + limits.label() + " atteinte : " + limits.perHour()
                    + " requêtes par heure. Réessayez dans " + minutes(Duration.between(now, retryAt)) + ".", retryAt);
        }
        ZonedDateTime local = now.atZone(limits.resetZone());
        if (dayCount >= limits.perDay()) {
            Instant retryAt = local.toLocalDate().plusDays(1).atStartOfDay(limits.resetZone()).toInstant();
            throw new QuotaExceededException("Limite de " + limits.label() + " atteinte : " + limits.perDay()
                    + " requêtes par jour. Le compteur repart à minuit (fuseau " + limits.resetZone().getId() + ").",
                    retryAt);
        }
        String key = symbol.toUpperCase(Locale.ROOT);
        if (!monthSymbols.contains(key) && monthSymbols.size() >= limits.symbolsPerMonth()) {
            Instant retryAt = YearMonth.from(local).plusMonths(1).atDay(1).atStartOfDay(limits.resetZone()).toInstant();
            throw new QuotaExceededException("Limite de " + limits.label() + " atteinte : "
                    + limits.symbolsPerMonth() + " symboles différents par mois. Le compteur repart le 1er du "
                    + "mois (fuseau " + limits.resetZone().getId() + ").", retryAt);
        }

        if (nextAllowed != null && now.isBefore(nextAllowed)) {
            sleeper.sleep(Duration.between(now, nextAllowed));
            now = nextAllowed;
        }
        lastHour.addLast(now);
        dayCount++;
        monthSymbols.add(key);
        nextAllowed = now.plus(limits.minSpacing());
    }

    /** Appels comptes dans l'heure glissante. */
    public synchronized int usedLastHour() {
        dropOlderThanAnHour(clock.instant());
        return lastHour.size();
    }

    /** Appels comptes depuis minuit (fuseau du fournisseur). */
    public synchronized int usedToday() {
        rollPeriods(clock.instant());
        return dayCount;
    }

    /** Symboles differents demandes ce mois-ci. */
    public synchronized int symbolsThisMonth() {
        rollPeriods(clock.instant());
        return monthSymbols.size();
    }

    public Limits limits() {
        return limits;
    }

    /** Remet a zero le compteur du jour et celui du mois quand on en change. */
    private void rollPeriods(Instant now) {
        ZonedDateTime local = now.atZone(limits.resetZone());
        if (!local.toLocalDate().equals(day)) {
            day = local.toLocalDate();
            dayCount = 0;
        }
        if (!YearMonth.from(local).equals(month)) {
            month = YearMonth.from(local);
            monthSymbols.clear();
        }
    }

    /** Un appel fait il y a une heure ou plus ne compte plus. */
    private void dropOlderThanAnHour(Instant now) {
        Instant limit = now.minus(HOUR);
        while (!lastHour.isEmpty() && !lastHour.peekFirst().isAfter(limit)) {
            lastHour.removeFirst();
        }
    }

    /** Duree arrondie a la minute superieure, au moins 1 min. */
    static String minutes(Duration wait) {
        long seconds = Math.max(0, wait.getSeconds() + (wait.getNano() > 0 ? 1 : 0));
        long minutes = Math.max(1, (seconds + 59) / 60);
        return minutes + " min";
    }
}
