package tn.esprit.marketsim.analysis.research.ai;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import tn.esprit.marketsim.agent.realdata.MarketDataService;
import tn.esprit.marketsim.agent.realdata.PriceSeries;
import tn.esprit.marketsim.analysis.Strategy;
import tn.esprit.marketsim.analysis.StrategyService;
import tn.esprit.marketsim.analysis.StrategyType;
import tn.esprit.marketsim.analysis.backtest.AiFilterReport;
import tn.esprit.marketsim.analysis.backtest.Backtest;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestDetail;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestRequest;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.BacktestResult;
import tn.esprit.marketsim.analysis.backtest.BacktestDtos.DataCheckResult;
import tn.esprit.marketsim.analysis.backtest.BacktestRepository;
import tn.esprit.marketsim.analysis.backtest.BacktestService;
import tn.esprit.marketsim.analysis.backtest.BacktestSettings;
import tn.esprit.marketsim.analysis.backtest.DataCheck;
import tn.esprit.marketsim.analysis.backtest.SimulationDefaultsService;
import tn.esprit.marketsim.analysis.research.ResearchCategory;
import tn.esprit.marketsim.analysis.research.ResearchInstrument;
import tn.esprit.marketsim.analysis.research.ResearchLiveSeriesLoader;
import tn.esprit.marketsim.analysis.research.SnapshotSeries;
import tn.esprit.marketsim.user.User;
import tools.jackson.databind.json.JsonMapper;

/**
 * Le service de backtest avec l'option {@code aiFilter} (phase 7) : vrai service de filtre, faux client IA, base et
 * cours simules. Sans l'option (absente ou fausse), rien ne change ; avec, le resultat filtre est enregistre avec
 * l'empreinte du modele et son seuil ; service arrete = erreur, jamais de backtest non filtre a la place.
 */
class BacktestServiceAiFilterTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final SnapshotSeries BARS = FakeIaClient.bars("AAPL", 700);

    private BacktestRepository repository;
    private StrategyService strategies;
    private MarketDataService marketData;
    private ResearchLiveSeriesLoader live;
    private FakeIaClient client;
    private BacktestService service;
    private User user;

    @BeforeEach
    void setUp() {
        repository = mock(BacktestRepository.class);
        strategies = mock(StrategyService.class);
        marketData = mock(MarketDataService.class);
        SimulationDefaultsService defaults = mock(SimulationDefaultsService.class);
        when(defaults.current()).thenReturn(BacktestSettings.BUILT_IN);
        live = mock(ResearchLiveSeriesLoader.class);
        client = new FakeIaClient(f -> (f.get("rsi_14") * 7.3) % 1.0);
        service = new BacktestService(repository, strategies, marketData, JSON, defaults);
        service.setAiFilter(new AiBacktestFilterService(client, mock(tn.esprit.marketsim.analysis.research
                .ResearchRegistryService.class), live, null, null));
        user = new User();
        user.setId(7L);
        Strategy s = new Strategy();
        s.setId(5L);
        s.setName("MACD");
        s.setType(StrategyType.MACD);
        s.setOwner(user);
        when(strategies.findOne(5L, user)).thenReturn(s);
        when(marketData.series(anyString())).thenReturn(appPrices());
    }

    private static PriceSeries appPrices() {
        return AiBacktestFilterService.engineSeries(BARS, "AAPL", "YAHOO");
    }

    private void researchBars() {
        ResearchInstrument instrument = new ResearchInstrument();
        instrument.setSymbol("AAPL");
        instrument.setAppSymbol("AAPL");
        instrument.setCategory(ResearchCategory.STOCK);
        when(live.load("AAPL")).thenReturn(Optional.of(new ResearchLiveSeriesLoader.Live(instrument, BARS)));
    }

    private static BacktestRequest request(Boolean aiFilter) {
        return new BacktestRequest(5L, "AAPL", null, null, null, null, null, null, null, null, null, null, aiFilter);
    }

    private Backtest saved() {
        ArgumentCaptor<Backtest> captor = ArgumentCaptor.forClass(Backtest.class);
        verify(repository).save(captor.capture());
        return captor.getValue();
    }

    @Test
    void withoutTheOptionNothingCallsTheFilter() {
        client.modelFailure = new IllegalStateException("le filtre ne doit pas être appelé");
        for (Boolean flag : new Boolean[] {null, false}) {
            BacktestDetail d = service.run(request(flag), user);
            assertNull(d.aiFilter());
        }
        verifyNoInteractions(live);
        ArgumentCaptor<Backtest> captor = ArgumentCaptor.forClass(Backtest.class);
        verify(repository, org.mockito.Mockito.times(2)).save(captor.capture());
        for (Backtest b : captor.getAllValues()) {
            assertFalse(b.getAiFilter());
            assertNull(b.getAiModelCardSha256());
            assertNull(b.getAiThreshold());
            assertFalse(b.getResultJson().contains("aiFilter"), "JSON du resultat inchange");
        }
        // meme resultat que le backtest d'avant la phase 7
        BacktestResult before = BacktestService.simulate(appPrices(), StrategyType.MACD,
                tn.esprit.marketsim.analysis.StrategyRules.normalize(StrategyType.MACD, null), BacktestSettings.BUILT_IN,
                null, null, null);
        for (Backtest b : captor.getAllValues()) {
            assertEquals(before.trades(), JSON.readValue(b.getResultJson(), BacktestResult.class).trades());
        }
    }

    @Test
    void withTheOptionTheFilteredResultIsSavedWithTheModelHashAndThreshold() {
        researchBars();
        BacktestDetail d = service.run(request(true), user);
        verify(marketData, never()).series(anyString());
        Backtest b = saved();
        assertTrue(b.getAiFilter());
        assertEquals(FakeIaClient.CARD, b.getAiModelCardSha256());
        assertEquals(FakeIaClient.THRESHOLD, b.getAiThreshold());
        assertEquals("TIINGO", b.getDataSource());
        assertEquals("AAPL", b.getSymbol());
        assertNotNull(d.aiFilter());
        assertEquals(AiFilterReport.EXPLORATORY_WARNING, d.aiFilter().warning());
        assertTrue(d.aiFilter().training().sameAsTraining(), "parametres par defaut d'origine = entrainement");
        assertTrue(d.aiFilter().counts().examined() > 0);
        BacktestResult reread = JSON.readValue(b.getResultJson(), BacktestResult.class);
        // la courbe sans filtre (phase 8) contient des tableaux : un record les compare par reference, d'ou la
        // comparaison des valeurs, puis du bloc entier sous sa forme JSON
        assertNotNull(reread.aiFilter().unfilteredCurve());
        assertArrayEquals(d.aiFilter().unfilteredCurve().equity(), reread.aiFilter().unfilteredCurve().equity());
        assertArrayEquals(d.aiFilter().unfilteredCurve().drawdown(), reread.aiFilter().unfilteredCurve().drawdown());
        assertEquals(JSON.writeValueAsString(d.aiFilter()), JSON.writeValueAsString(reread.aiFilter()),
                "bloc du filtre relu a l'identique depuis le JSON enregistre");
        assertEquals(d.trades(), reread.trades());
    }

    @Test
    void aStoppedServiceGivesAnErrorAndSavesNothing() {
        researchBars();
        client.modelFailure = new IaServiceUnavailableException(IaServiceClient.STOPPED + " (aucune réponse).");
        IaServiceUnavailableException e = assertThrows(IaServiceUnavailableException.class,
                () -> service.run(request(true), user));
        assertTrue(e.getMessage().startsWith(IaServiceClient.STOPPED));
        verify(repository, never()).save(any());
        verify(marketData, never()).series(anyString());

        client.modelFailure = null;
        client.failure = new IaServiceUnavailableException("Le service IA ne répond pas : délai de lecture de 10 s "
                + "dépassé (/predict).");
        assertThrows(IaServiceUnavailableException.class, () -> service.run(request(true), user));
        verify(repository, never()).save(any());
    }

    @Test
    void withoutResearchBarsTheUsualPricesAreUsedAndEverySignalPasses() {
        when(live.load("AAPL")).thenReturn(Optional.empty());
        BacktestDetail d = service.run(request(true), user);
        verify(marketData).series("AAPL");
        assertEquals(0, client.predictCalls);
        assertEquals(AiFilterReport.DataKind.APP_DATA, d.aiFilter().data().kind());
        assertEquals(d.aiFilter().counts().examined(), d.aiFilter().counts().outOfDomain());
        assertTrue(d.aiFilter().warnings().stream().anyMatch(w -> w.contains("filtre sans effet")));
        assertEquals("YAHOO", saved().getDataSource());
    }

    @Test
    void theFilterMustExistOnTheServer() {
        SimulationDefaultsService defaults = mock(SimulationDefaultsService.class);
        when(defaults.current()).thenReturn(BacktestSettings.BUILT_IN);
        BacktestService without = new BacktestService(repository, strategies, marketData, JSON, defaults);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> without.run(request(true), user));
        assertTrue(e.getMessage().startsWith("aiFilter"), e.getMessage());
    }

    @Test
    void theDataCheckOfAFilteredBacktestReadsTheResearchBars() {
        researchBars();
        service.run(request(true), user);
        Backtest b = saved();
        b.setId(99L);
        when(repository.findByIdAndOwnerId(99L, 7L)).thenReturn(Optional.of(b));
        DataCheckResult check = service.dataCheck(99L, user);
        assertEquals(DataCheck.Status.SAME, check.status());
        verify(live, org.mockito.Mockito.atLeast(2)).load("AAPL");
        verify(marketData, never()).series(anyString());
    }

    @Test
    void oldJsonWithoutTheNewFieldsIsStillReadable() {
        String oldRequest = "{\"strategyId\":5,\"symbol\":\"AAPL\",\"feeRate\":0.001}";
        assertNull(JSON.readValue(oldRequest, BacktestRequest.class).aiFilter());
        BacktestResult old = BacktestService.simulate(appPrices(), StrategyType.RSI,
                tn.esprit.marketsim.analysis.StrategyRules.normalize(StrategyType.RSI, null), BacktestSettings.BUILT_IN,
                null, null, null);
        String text = JSON.writeValueAsString(old);
        assertFalse(text.contains("aiFilter"));
        BacktestResult reread = JSON.readValue(text, BacktestResult.class);
        assertNull(reread.aiFilter());
        assertEquals(old.trades(), reread.trades());
    }
}
