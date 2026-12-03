package tn.esprit.marketsim.analysis.research;

/**
 * Module 3, donnees de recherche : type d'un probleme trouve sur une barre par {@link ResearchBarRules}.
 * Ces codes sont stables (ne pas les renommer) : le rapport de qualite des donnees les compte par type.
 * Une meme barre peut avoir plusieurs problemes, y compris plusieurs fois le meme code (prix bruts et ajustes).
 */
public enum BarProblemCode {
    /** Valeur obligatoire absente : un prix, le dividende ou le facteur de division. */
    MISSING_VALUE,
    /** Valeur NaN ou infinie (prix, volume, dividende ou facteur de division). */
    NON_FINITE_VALUE,
    /** Prix nul ou negatif. */
    NON_POSITIVE_PRICE,
    /** Plus haut sous le plus bas. */
    HIGH_BELOW_LOW,
    /** Ouverture sous le plus bas. */
    OPEN_BELOW_LOW,
    /** Ouverture au-dessus du plus haut. */
    OPEN_ABOVE_HIGH,
    /** Cloture sous le plus bas. */
    CLOSE_BELOW_LOW,
    /** Cloture au-dessus du plus haut. */
    CLOSE_ABOVE_HIGH,
    /** Volume (brut ou ajuste) negatif. */
    NEGATIVE_VOLUME,
    /** Facteur de division nul ou negatif. */
    NON_POSITIVE_SPLIT_FACTOR,
    /** Dividende negatif. */
    NEGATIVE_DIVIDEND,
    /**
     * Date deja recue dans la meme reponse du fournisseur (seule la premiere barre est gardee). Pose par l'import,
     * pas par {@link ResearchBarRules}, qui ne voit qu'une barre a la fois.
     */
    DUPLICATE_DATE
}
