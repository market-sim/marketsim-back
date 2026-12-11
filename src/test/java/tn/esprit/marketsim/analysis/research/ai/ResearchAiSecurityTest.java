package tn.esprit.marketsim.analysis.research.ai;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.stream.Stream;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.BacktestService;
import tn.esprit.marketsim.analysis.research.ResearchBacktestService;
import tn.esprit.marketsim.user.Role;
import tn.esprit.marketsim.user.User;

/**
 * Routes du service IA (phase 6) a travers la vraie chaine de securite du projet : 403 pour un utilisateur ordinaire,
 * 401 sans jeton, l'ADMIN passe. Le service est simule : aucun appel au service Python. Service arrete : 503 avec le
 * message en francais, sans trace ; signaux refuses : 422.
 *
 * <p>Phase 7 : routes du backtest filtre sur un instantane et de la preuve de parite, memes regles ; sur la route
 * habituelle des backtests (tout utilisateur), service arrete avec {@code aiFilter} = 503 clair, sans trace.
 *
 * <p>Comme {@code MarketsimBackendApplicationTests}, ce test charge tout le contexte : MySQL doit etre demarre.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ResearchAiSecurityTest {

    private static final String BASE = "/api/analysis/admin/research/ai";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private IaService ia;

    @MockitoBean
    private AiBacktestFilterService filter;

    @MockitoBean
    private AiBacktestParityService parity;

    @MockitoBean
    private BacktestService backtests;

    @MockitoBean
    private ResearchResultsService results;

    static Stream<MockHttpServletRequestBuilder> routes() {
        return Stream.of(get(BASE + "/status"), get(BASE + "/model"),
                post(BASE + "/parity-check").contentType(MediaType.APPLICATION_JSON).content("{\"rows\":5}"),
                post(BASE + "/snapshots/245/backtest").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbol\":\"XLK\",\"type\":\"MACD\"}"),
                post(BASE + "/backtest-parity").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"symbols\":[\"XLK\"],\"oneAtATime\":false}"),
                get(BASE + "/results"));
    }

    @ParameterizedTest
    @MethodSource("routes")
    void anOrdinaryUserGets403(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request.with(as(Role.USER))).andExpect(status().isForbidden());
        verifyNoInteractions(ia, filter, parity, results);
    }

    @ParameterizedTest
    @MethodSource("routes")
    void withoutTokenTheAnswerIs401(MockHttpServletRequestBuilder request) throws Exception {
        mvc.perform(request).andExpect(status().isUnauthorized());
        verifyNoInteractions(ia, filter, parity, results);
    }

    @Test
    void anAdminReachesTheThreeRoutes() throws Exception {
        when(ia.status()).thenReturn(new IaService.StatusView(false, false, "http://127.0.0.1:8093/",
                IaServiceClient.STOPPED, null, null, null));
        mvc.perform(get(BASE + "/status").with(as(Role.ADMIN))).andExpect(status().isOk())
                .andExpect(jsonPath("$.reachable").value(false))
                .andExpect(jsonPath("$.message").value(IaServiceClient.STOPPED));

        mvc.perform(get(BASE + "/model").with(as(Role.ADMIN))).andExpect(status().isOk());
        verify(ia).model();

        mvc.perform(post(BASE + "/parity-check").contentType(MediaType.APPLICATION_JSON).content("{\"rows\":5}")
                .with(as(Role.ADMIN))).andExpect(status().isOk());
        verify(ia).parityCheck(new IaService.ParityRequest(5, null, null));

        mvc.perform(post(BASE + "/parity-check").with(as(Role.ADMIN))).andExpect(status().isOk());
        verify(ia).parityCheck(null);
    }

    @Test
    void anAdminReachesThePhase7Routes() throws Exception {
        mvc.perform(post(BASE + "/snapshots/245/backtest").contentType(MediaType.APPLICATION_JSON)
                .content("{\"symbol\":\"XLK\",\"type\":\"MACD\"}").with(as(Role.ADMIN))).andExpect(status().isOk());
        verify(filter).snapshotBacktest(245L, new ResearchBacktestService.Request("XLK", StrategyType.MACD, null, null,
                null));

        mvc.perform(post(BASE + "/backtest-parity").contentType(MediaType.APPLICATION_JSON)
                .content("{\"symbols\":[\"XLK\"],\"oneAtATime\":false}").with(as(Role.ADMIN)))
                .andExpect(status().isOk());
        verify(parity).check(new AiBacktestParityService.ParityRequest(List.of("XLK"), false, null));

        mvc.perform(post(BASE + "/backtest-parity").with(as(Role.ADMIN))).andExpect(status().isOk());
        verify(parity).check(null);
    }

    @Test
    void anAdminReadsTheResearchResults() throws Exception {
        when(results.results()).thenReturn(new ResearchResultsService.Results(
                ResearchResultsService.Phase4.missing("absent"), ResearchResultsService.Phase5.missing("absent")));
        mvc.perform(get(BASE + "/results").with(as(Role.ADMIN))).andExpect(status().isOk())
                .andExpect(jsonPath("$.phase4.available").value(false))
                .andExpect(jsonPath("$.phase5.message").value("absent"));
    }

    @Test
    void aFilteredBacktestWithAStoppedServiceGives503ForAnyUserAndNoTrace() throws Exception {
        when(backtests.run(any(), any())).thenThrow(new IaServiceUnavailableException(IaServiceClient.STOPPED
                + " (aucune réponse à http://127.0.0.1:8093/)."));
        mvc.perform(post("/api/analysis/backtests").contentType(MediaType.APPLICATION_JSON)
                .content("{\"strategyId\":5,\"symbol\":\"AAPL\",\"aiFilter\":true}").with(as(Role.USER)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.message").value(Matchers.startsWith(
                        "Service IA arrêté : lancez ai-services/module3/start-ia.bat")))
                .andExpect(jsonPath("$.trace").doesNotExist());
    }

    @Test
    void otherBacktestErrorsAreHandledAsBefore() throws Exception {
        when(backtests.run(any(), any())).thenThrow(new IllegalArgumentException("symbol : l'actif est obligatoire"));
        mvc.perform(post("/api/analysis/backtests").contentType(MediaType.APPLICATION_JSON)
                .content("{\"strategyId\":5}").with(as(Role.USER)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("symbol : l'actif est obligatoire"));

        doThrow(new IaServiceRejectedException("Le service IA a refusé les signaux : rsi_14 : valeur absente"))
                .when(backtests).run(any(), any());
        mvc.perform(post("/api/analysis/backtests").contentType(MediaType.APPLICATION_JSON)
                .content("{\"strategyId\":5,\"symbol\":\"AAPL\",\"aiFilter\":true}").with(as(Role.USER)))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void aStoppedServiceGives503WithTheFrenchMessageAndNoTrace() throws Exception {
        when(ia.model()).thenThrow(new IaServiceUnavailableException(IaServiceClient.STOPPED
                + " (aucune réponse à http://127.0.0.1:8093/)."));
        mvc.perform(get(BASE + "/model").with(as(Role.ADMIN)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.message").value(Matchers.startsWith(
                        "Service IA arrêté : lancez ai-services/module3/start-ia.bat")))
                .andExpect(jsonPath("$.trace").doesNotExist());
    }

    @Test
    void signalsRefusedByTheServiceGive422() throws Exception {
        when(ia.parityCheck(new IaService.ParityRequest(null, true, null))).thenThrow(new IaServiceRejectedException(
                "Le service IA a refusé les signaux : cat_crypto : hors du domaine du modèle"));
        mvc.perform(post(BASE + "/parity-check").contentType(MediaType.APPLICATION_JSON).content("{\"all\":true}")
                .with(as(Role.ADMIN)))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.message").value(Matchers.containsString("hors du domaine du modèle")));
    }

    private static RequestPostProcessor as(Role role) {
        User user = new User();
        user.setId(role == Role.ADMIN ? 1L : 2L);
        user.setEmail(role == Role.ADMIN ? "admin@test.local" : "user@test.local");
        user.setRole(role);
        return authentication(new UsernamePasswordAuthenticationToken(user, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role.name()))));
    }
}
