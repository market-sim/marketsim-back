package tn.esprit.marketsim.analysis.research;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import tn.esprit.marketsim.user.Role;
import tn.esprit.marketsim.user.User;

/**
 * Route d'apercu des donnees de recherche, a travers la vraie chaine de securite du projet (SecurityConfig, filtre
 * JWT, {@code @PreAuthorize}) : 403 pour un utilisateur ordinaire, 401 sans jeton, l'ADMIN passe. Le service est
 * simule : aucun appel a Tiingo, rien n'est lu ni ecrit.
 *
 * <p>Comme {@code MarketsimBackendApplicationTests}, ce test charge tout le contexte : MySQL doit etre demarre.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ResearchAdminSecurityTest {

    private static final String URL = "/api/analysis/admin/research/preview/";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private ResearchPreviewService previews;

    @MockitoBean
    private ResearchImportService imports;

    @MockitoBean
    private ResearchQualityService quality;

    @MockitoBean
    private ResearchSnapshotService snapshots;

    @MockitoBean
    private ResearchBacktestService researchBacktests;

    @MockitoBean
    private ResearchTradeCountService tradeCounts;

    @MockitoBean
    private ResearchDatasetService datasetExports;

    @MockitoBean
    private ResearchYahooComparisonService yahooComparisons;

    @MockitoBean
    private ResearchRegistryService registry;

    @MockitoBean
    private ResearchPriceExportService priceExports;

    @MockitoBean
    private ResearchRegimeService regimes;

    /** Routes d'import, de qualite, d'instantanes, de comptage, de jeu de donnees et d'enregistrement. */
    static Stream<MockHttpServletRequestBuilder> importAndQualityRoutes() {
        String base = "/api/analysis/admin/research";
        return Stream.of(
                post(base + "/import/SPY"),
                post(base + "/import/BTC/USD"),
                post(base + "/import-all"),
                get(base + "/imports"),
                get(base + "/imports/1"),
                get(base + "/quality"),
                get(base + "/quality/BTC/USD"),
                post(base + "/snapshots").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"essai\"}"),
                get(base + "/snapshots"),
                get(base + "/snapshots/1"),
                get(base + "/snapshots/1/bars/BTC/USD").param("page", "0").param("size", "100"),
                get(base + "/snapshots/1/integrity"),
                delete(base + "/snapshots/1"),
                post(base + "/snapshots/1/backtest").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\":\"SPY\",\"type\":\"RSI\"}"),
                get(base + "/snapshots/1/trade-count"),
                post(base + "/snapshots/1/trade-count/export"),
                get(base + "/snapshots/1/dataset"),
                post(base + "/snapshots/1/dataset/export"),
                post(base + "/snapshots/1/dataset/export-all"),
                post(base + "/snapshots/1/yahoo-comparison").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\":\"AAPL\"}"),
                post(base + "/datasets").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"descriptionFile\":\"research-dataset-pilote-v1.json\"}"),
                get(base + "/datasets"),
                post(base + "/models").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"modelCardFile\":\"model-pilote-v1/model_card.json\"}"),
                get(base + "/models"),
                get(base + "/models/1"),
                post(base + "/snapshots/1/prices/export"),
                post(base + "/regimes").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"descriptionFile\":\"research-regimes-pilote-v1.json\"}"),
                get(base + "/regimes"),
                get(base + "/regimes/1/series/BTC/USD").param("from", "2020-03-01").param("to", "2020-03-31"),
                get(base + "/regimes/1/performance"),
                post(base + "/regimes/1/performance/export"));
    }

    @ParameterizedTest
    @MethodSource("importAndQualityRoutes")
    void importAndQualityRoutesGive403ToAnOrdinaryUser(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request.with(as(Role.USER))).andExpect(status().isForbidden());
        verifyNoInteractions(imports, quality, snapshots, researchBacktests, tradeCounts, datasetExports,
                yahooComparisons, registry, priceExports, regimes);
    }

    @ParameterizedTest
    @MethodSource("importAndQualityRoutes")
    void importAndQualityRoutesGive401WithoutToken(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request).andExpect(status().isUnauthorized());
        verifyNoInteractions(imports, quality, snapshots, researchBacktests, tradeCounts, datasetExports,
                yahooComparisons, registry, priceExports, regimes);
    }

    @Test
    void snapshotRoutesPassTheSymbolWithItsSlashAndMapConflictsTo409() throws Exception {
        mvc.perform(get("/api/analysis/admin/research/snapshots/3/bars/BTC/USD").param("page", "2")
                .param("size", "500").with(as(Role.ADMIN))).andExpect(status().isOk());
        verify(snapshots).bars(3L, "BTC/USD", 2, 500);

        org.mockito.Mockito.doThrow(new ResearchConflictException("L'instantané « pilote-v1 » est utilisé par : x."))
                .when(snapshots).delete(4L);
        mvc.perform(delete("/api/analysis/admin/research/snapshots/4").with(as(Role.ADMIN)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("L'instantané « pilote-v1 » est utilisé par : x."));
    }

    @ParameterizedTest
    @MethodSource("importAndQualityRoutes")
    void importAndQualityRoutesAreOpenToTheAdmin(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request.with(as(Role.ADMIN))).andExpect(status().isOk());
    }

    @Test
    void importAndQualityKeepTheSlashOfTheSymbolAndTheAdmin() throws Exception {
        mvc.perform(post("/api/analysis/admin/research/import/BTC/USD").with(as(Role.ADMIN)))
                .andExpect(status().isOk());
        verify(imports).importOne(eq("BTC/USD"), argThat(u -> u != null && u.getId() == 1L));
        mvc.perform(get("/api/analysis/admin/research/quality/BTC/USD").with(as(Role.ADMIN)))
                .andExpect(status().isOk());
        verify(quality).report("BTC/USD");
    }

    @Test
    void regimeSeriesKeepTheSlashOfTheSymbolAndTheDates() throws Exception {
        mvc.perform(get("/api/analysis/admin/research/regimes/2/series/BTC/USD").param("from", "2020-03-01")
                .param("to", "2020-03-31").with(as(Role.ADMIN))).andExpect(status().isOk());
        verify(regimes).series(2L, "BTC/USD", LocalDate.of(2020, 3, 1), LocalDate.of(2020, 3, 31));
        mvc.perform(get("/api/analysis/admin/research/regimes/2/series/SPY").with(as(Role.ADMIN)))
                .andExpect(status().isOk());
        verify(regimes).series(2L, "SPY", null, null);
    }

    @Test
    void aSecondImportDuringTheFirstGives409() throws Exception {
        when(imports.importAllActive(any())).thenThrow(new ResearchSourceException(HttpStatus.CONFLICT,
                "Un import de données de recherche est déjà en cours : attendez qu'il se termine."));
        mvc.perform(post("/api/analysis/admin/research/import-all").with(as(Role.ADMIN)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(
                        "Un import de données de recherche est déjà en cours : attendez qu'il se termine."));
    }

    /** Authentification comme la pose le filtre JWT : notre User, avec l'autorite ROLE_{role}. */
    private static RequestPostProcessor as(Role role) {
        User user = new User();
        user.setId(role == Role.ADMIN ? 1L : 2L);
        user.setEmail(role == Role.ADMIN ? "admin@test.local" : "user@test.local");
        user.setRole(role);
        return authentication(new UsernamePasswordAuthenticationToken(user, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role.name()))));
    }

    @Test
    void anOrdinaryUserGets403() throws Exception {
        mvc.perform(get(URL + "SPY").with(as(Role.USER))).andExpect(status().isForbidden());
        verifyNoInteractions(previews);
    }

    @Test
    void withoutTokenTheAnswerIs401() throws Exception {
        mvc.perform(get(URL + "SPY")).andExpect(status().isUnauthorized());
        verifyNoInteractions(previews);
    }

    @Test
    void anAdminIsAllowedAndTheSymbolMayContainASlash() throws Exception {
        mvc.perform(get(URL + "BTC/USD").param("from", "2000-01-03").with(as(Role.ADMIN)))
                .andExpect(status().isOk());
        verify(previews).preview("BTC/USD", LocalDate.of(2000, 1, 3), null);
    }

    @Test
    void aBadDateGives400WithAMessage() throws Exception {
        mvc.perform(get(URL + "SPY").param("to", "2020-13-01").with(as(Role.ADMIN)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        "Valeur invalide pour « to » : une date au format AAAA-MM-JJ est attendue."));
        verifyNoInteractions(previews);
    }

    @Test
    void aSourceErrorKeepsItsStatusAndMessage() throws Exception {
        when(previews.preview(any(), any(), any())).thenThrow(new ResearchSourceException(HttpStatus.BAD_REQUEST,
                "Tiingo a refusé la demande (HTTP 400) : End date must be >= 2020-01-01"));
        mvc.perform(get(URL + "FXE").with(as(Role.ADMIN)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value(
                        "Tiingo a refusé la demande (HTTP 400) : End date must be >= 2020-01-01"));
    }

    @Test
    void anUnavailableSourceGives503() throws Exception {
        when(previews.preview(any(), any(), any())).thenThrow(ResearchSourceException.unavailable("Clé absente"));
        mvc.perform(get(URL + "SPY").with(as(Role.ADMIN)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("Clé absente"));
    }
}
