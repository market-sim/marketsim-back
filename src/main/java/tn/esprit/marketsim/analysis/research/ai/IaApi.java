package tn.esprit.marketsim.analysis.research.ai;

import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import tools.jackson.databind.JsonNode;

/**
 * Module 3, service IA (phase 6) : objets echanges avec le service Python ({@code ai-services/module3/ia_service.py}),
 * memes noms de champs que ses reponses JSON. Un champ ajoute plus tard par le service est ignore.
 */
public final class IaApi {

    private IaApi() {
    }

    /** Statut du modele servi (EXPLORATORY) et reference au test qui le justifie. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Status(String code, String label, String explanation, JsonNode reference) {
    }

    /** Version du modele : nom, approche, variables et empreintes de la fiche et du joblib. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Version(String name, String approach, String featureVersion, String modelCardSha256,
                          String joblibSha256) {
    }

    /** GET /health. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Health(String state, String service, String startedAt, Status status, Version model,
                         Map<String, String> hashes, String registry, boolean singleCore) {
    }

    /** Une variable du modele, dans l'ordre attendu. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Variable(int position, String name, String kind, boolean nullable, boolean outOfDomainWhenOne) {
    }

    /** GET /model. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ModelInfo(Status status, Version version, Map<String, String> hashes, double threshold,
                            String decisionRule, String computation, int maxSignals, String featureVersion,
                            List<Variable> variables, List<String> nullableVariables, JsonNode outOfDomain,
                            JsonNode card) {
    }

    /** Un signal : variables nommees (null = valeur absente). */
    public record Signal(String id, Map<String, Double> features) {
    }

    /** Corps de POST /predict et POST /explain. */
    public record Batch(List<Signal> signals) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Prediction(String id, double probability, String decision, boolean accepted) {
    }

    /** POST /predict. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PredictResponse(String status, String statusLabel, Version model, double threshold, int count,
                                  List<Prediction> results) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record MissingIndicator(double scaledValue, double coefficient, double contribution) {
    }

    /** Contribution exacte d'une variable au log-odds (coefficient x valeur mise a l'echelle). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Contribution(String variable, Double value, boolean imputed, double valueUsed, double scaledValue,
                               double coefficient, double contribution, MissingIndicator missingIndicator,
                               double totalContribution) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Explanation(String id, double probability, double logOdds, double intercept, String decision,
                              boolean accepted, List<Contribution> contributions) {
    }

    /** POST /explain. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ExplainResponse(String status, String statusLabel, Version model, double threshold,
                                  String explanation, int count, List<Explanation> results) {
    }
}
