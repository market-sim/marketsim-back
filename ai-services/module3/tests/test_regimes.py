"""
Tests des regimes de marche (regimes.py), sur des cours SYNTHETIQUES generes ici (aucune donnee reelle) :
une alternance de periodes calmes et agitees, sur des jours ouvres de 2014 a 2019.

Lancement :  python -m pytest tests -q
"""
import hashlib
import itertools
import json

import numpy as np
import pandas as pd
import pytest

import regimes as rg

SEEDS = [0, 1]          # deux graines suffisent ici : les tests restent rapides


def synthetic_close(seed=7, n=1500):
    """Cloture synthetique : blocs de 60 seances, tour a tour calmes (+0,05 %/j, 0,6 %) et agites (-0,1 %/j, 2,5 %)."""
    rng = np.random.default_rng(seed)
    returns = np.empty(n)
    for start in range(0, n, 60):
        calm = (start // 60) % 2 == 0
        size = min(60, n - start)
        returns[start:start + size] = rng.normal(0.0005 if calm else -0.001, 0.006 if calm else 0.025, size)
    return 100 * np.exp(np.cumsum(returns))


def synthetic_dates(n=1500):
    return pd.bdate_range("2014-01-01", periods=n)


@pytest.fixture(scope="module")
def full_run():
    dates, close = synthetic_dates(), synthetic_close()
    return dates, close, rg.regimes_for("SYN", dates, close, SEEDS)


def fitted_model():
    """Un HMM appris sur les variables synthetiques (meme mise a l'echelle que le script)."""
    log_ret, vol = rg.features(synthetic_close())
    x = np.column_stack([log_ret, vol])[~np.isnan(vol)]
    x = (x - x.mean(axis=0)) / x.std(axis=0)
    model, _, _, _ = rg.fit_best(x[:800], SEEDS)
    return model, x


# ----- filtre avant -----

def test_le_filtre_avant_egale_la_derniere_ligne_de_predict_proba_sur_le_prefixe():
    model, x = fitted_model()
    filtered = rg.forward_filter(model, x)
    for t in [1, 2, 50, 333, 800, len(x)]:
        # sur le prefixe 0..t-1, la probabilite lissee du dernier jour est la probabilite filtree
        np.testing.assert_allclose(filtered[t - 1], model.predict_proba(x[:t])[-1], rtol=0, atol=1e-8)
    np.testing.assert_allclose(filtered.sum(axis=1), 1.0, rtol=0, atol=1e-12)


def test_ajouter_des_jours_futurs_ne_change_aucune_probabilite_passee():
    model, x = fitted_model()
    assert np.array_equal(rg.forward_filter(model, x[:600]), rg.forward_filter(model, x)[:600])


def test_les_regimes_passes_ne_dependent_pas_des_donnees_posterieures(full_run):
    """Tout le calcul (mise a l'echelle, apprentissage, filtre) relance sur une serie coupee mi-2018."""
    dates, close, (d_full, p_full, regime_full, _) = full_run
    keep = dates <= pd.Timestamp("2018-06-29")
    d_cut, p_cut, regime_cut, _ = rg.regimes_for("SYN", dates[keep], close[keep], SEEDS)
    assert d_cut.equals(d_full[:len(d_cut)])
    assert np.array_equal(p_cut, p_full[:len(d_cut)])
    assert regime_cut == regime_full[:len(d_cut)]


# ----- apprendre, puis appliquer (separes a la phase 5, sans changer les calculs) -----

def test_apprendre_puis_appliquer_redonne_exactement_regimes_for(full_run):
    dates, close, (d_full, p_full, regime_full, info_full) = full_run
    fitted = rg.fit_regime_model("SYN", dates, close, SEEDS)
    d, p, regime = rg.apply_regime_model(fitted, dates, close)
    assert d.equals(d_full) and np.array_equal(p, p_full) and regime == regime_full
    assert fitted["bestSeed"] == info_full["bestSeed"]
    assert fitted["bestLogLikelihood"] == info_full["bestLogLikelihood"]
    assert [s["label"] for s in fitted["states"]] == [s["label"] for s in info_full["states"]]


def test_un_modele_appris_puis_applique_a_une_serie_plus_longue_ne_change_pas_le_passe():
    """HMM appris sur une serie coupee mi-2018, applique ensuite a la serie complete : passe identique, sans
    rien reapprendre (c'est ce que fait le test de la phase 5 avec les HMM figes)."""
    dates, close = synthetic_dates(), synthetic_close()
    keep = dates <= pd.Timestamp("2018-06-29")
    window = (pd.Timestamp.min, pd.Timestamp("2017-12-31"))
    fitted = rg.fit_regime_model("SYN", dates[keep], close[keep], SEEDS, window=window)
    d_cut, p_cut, regime_cut = rg.apply_regime_model(fitted, dates[keep], close[keep])
    d_all, p_all, regime_all = rg.apply_regime_model(fitted, dates, close)
    assert len(d_all) > len(d_cut)
    assert d_all[:len(d_cut)].equals(d_cut)
    assert np.array_equal(p_all[:len(d_cut)], p_cut) and regime_all[:len(d_cut)] == regime_cut


# ----- reproductibilite -----

def test_memes_graines_memes_regimes(full_run):
    dates, close, (d1, p1, regime1, info1) = full_run
    d2, p2, regime2, info2 = rg.regimes_for("SYN", dates, close, SEEDS)
    assert np.array_equal(p1, p2) and regime1 == regime2
    assert info1["bestSeed"] == info2["bestSeed"]
    assert info1["bestLogLikelihood"] == info2["bestLogLikelihood"]


def test_apprentissage_jusqu_a_fin_2017_et_btc_sur_2019_2020(full_run):
    _, _, (_, _, _, info) = full_run
    assert info["trainTo"] <= "2017-12-31" and info["trainFrom"] >= "2014-01-01"
    assert rg.training_window("BTC/USD") == (pd.Timestamp("2019-01-01"), pd.Timestamp("2020-12-31"))
    assert rg.training_window("SPY")[1] == pd.Timestamp("2017-12-31")


# ----- nommage -----

def test_le_nommage_ne_depend_pas_de_l_ordre_des_etats():
    cases = [
        # (rendement moyen, volatilite moyenne) par etat -> nom attendu
        {(0.0010, 0.008): "HAUSSIER_CALME", (-0.0020, 0.030): "AGITE", (0.0004, 0.012): "NEUTRE"},
        {(0.0010, 0.008): "HAUSSIER_CALME", (0.0030, 0.035): "AGITE", (-0.0004, 0.012): "BAISSIER"},
    ]
    for case in cases:
        states = list(case)
        for order in itertools.permutations(range(3)):
            ret = np.array([states[i][0] for i in order])
            vol = np.array([states[i][1] for i in order])
            slots, labels = rg.name_states(ret, vol)
            for k, i in enumerate(order):
                assert labels[k] == case[states[i]]
                assert slots[k] == {"HAUSSIER_CALME": 0, "BAISSIER": 1, "NEUTRE": 1, "AGITE": 2}[labels[k]]


def test_les_etats_sont_ranges_par_case_et_le_regime_est_la_colonne_la_plus_probable(full_run):
    _, _, (_, p, regime, info) = full_run
    assert [s["slot"] for s in info["states"]] == rg.SLOTS
    assert info["states"][2]["label"] == "AGITE"
    assert info["states"][2]["meanVolatility"] == max(s["meanVolatility"] for s in info["states"])
    labels = [s["label"] for s in info["states"]]
    assert regime == [labels[k] for k in p.argmax(axis=1)]


# ----- fichiers -----

def test_fit_ecrit_un_csv_et_une_description_coherents(tmp_path):
    lines = ["symbol,date,adj_open,adj_high,adj_low,adj_close,adj_volume"]
    for symbol, seed in [("SPY", 7), ("BBB", 8)]:
        for d, c in zip(synthetic_dates(), synthetic_close(seed)):
            lines.append(f"{symbol},{d.date()},{c},{c},{c},{c},1000.0")
    text = "\n".join(lines) + "\n"
    (tmp_path / "research-prices-test.csv").write_text(text, encoding="utf-8", newline="")
    (tmp_path / "research-prices-test.json").write_text(json.dumps({
        "snapshotId": 1, "snapshotName": "test", "snapshotSha256": "a" * 64, "csvFile": "research-prices-test.csv",
        "sha256": hashlib.sha256(text.encode("utf-8")).hexdigest(), "rows": len(lines) - 1}), encoding="utf-8")

    desc = rg.fit(tmp_path, "test", SEEDS)

    raw = (tmp_path / desc["csvFile"]).read_text(encoding="utf-8")
    assert rg.sha256_lines(raw) == desc["sha256"]
    df = pd.read_csv(tmp_path / desc["csvFile"])
    assert list(df.columns) == ["symbol", "date"] + rg.COLUMNS + ["regime"]
    assert len(df) == desc["rows"] == 2 * (1500 - rg.VOL_WINDOW)
    np.testing.assert_allclose(df[rg.COLUMNS].sum(axis=1), 1.0, rtol=0, atol=1e-9)
    slot = df[rg.COLUMNS].to_numpy().argmax(axis=1)
    expected = {"HAUSSIER_CALME": 0, "BAISSIER": 1, "NEUTRE": 1, "AGITE": 2}
    assert (df.regime.map(expected).to_numpy() == slot).all()
    assert set(desc["instruments"]) == {"SPY", "BBB"}
    assert desc["snapshotSha256"] == "a" * 64

    # rapport : la performance par regime doit venir de ces regimes (meme empreinte)
    row = {"strategy": "RSI", "regime": "AGITE", "trades": 3, "winners": 2, "winRate": 2 / 3, "meanReturn": 0.01}
    perf = {"regimeSha256": desc["sha256"], "scope": "Trades synthétiques.", "signalDate": "veille de l'entrée.",
            "caution": "test.", "trades": 4, "setAside": 1, "setAsideNote": "BTC/USD 2019-2020 à part.",
            "withoutRegime": 1, "overall": [row], "byStrategy": [dict(row, regime=None)],
            "byRegime": [dict(row, strategy=None)],
            "byBlock": [{"block": "TEST", "trades": 3, "rows": [row], "byStrategy": [dict(row, regime=None)],
                         "byRegime": [dict(row, strategy=None)]},
                        {"block": "UNSEEN_ASSET_HMM_TRAINING", "trades": 1, "rows": [row],
                         "byStrategy": [dict(row, regime=None)], "byRegime": [dict(row, strategy=None)]}]}
    perf_path = tmp_path / "research-regime-performance-test.json"
    perf_path.write_text(json.dumps(perf), encoding="utf-8")
    rg.report(tmp_path, "test")
    html = (tmp_path / "regimes-test" / "report.html").read_text(encoding="utf-8")
    assert "SPY pendant trois crises" in html and "Test (à partir de 2021)" in html
    assert "BTC/USD 2019-2020 (période d'apprentissage de son HMM, mis à part)" in html
    perf_path.write_text(json.dumps(dict(perf, regimeSha256="b" * 64)), encoding="utf-8")
    with pytest.raises(SystemExit):
        rg.report(tmp_path, "test")

    (tmp_path / "research-prices-test.csv").write_text(text.replace("SPY,", "SPZ,", 1), encoding="utf-8",
                                                       newline="")
    with pytest.raises(SystemExit):
        rg.fit(tmp_path, "test", SEEDS)


# ----- crises : regime dominant par mois et delai du filtre -----

def test_regime_dominant_par_mois_et_delai_du_filtre():
    dates = pd.bdate_range("2020-01-27", "2020-03-06")
    # indices 18-19 neutre, 20 agite (isole), 21-22 neutre, 23 et suivants agite (7 seances)
    codes = ["HAUSSIER_CALME"] * 18 + ["NEUTRE"] * 2 + ["AGITE"] + ["NEUTRE"] * 2 + ["AGITE"] * (len(dates) - 23)
    regimes = pd.DataFrame({"symbol": "SPY", "date": dates, "regime": codes})
    prices = pd.DataFrame({"symbol": "SPY", "date": dates, "adj_close": np.linspace(100, 80, len(dates))})

    months = rg.monthly_dominant(regimes, "SPY", "2020-01", "2020-03")
    assert [m["month"] for m in months] == ["2020-01", "2020-02", "2020-03"]
    assert months[0]["sessions"] == 5 and months[0]["dominant"] == "HAUSSIER_CALME"
    # fevrier (indices 5 a 24) : 13 haussier calme, 4 neutre, 3 agite
    assert months[1]["counts"] == {"HAUSSIER_CALME": 13, "BAISSIER": 0, "NEUTRE": 4, "AGITE": 3}
    assert months[1]["dominant"] == "HAUSSIER_CALME" and months[2]["dominant"] == "AGITE"

    r = rg.reaction(regimes, prices, "SPY", "2020-02-20")          # seance d'indice 18 : debut du « neutre »
    assert r["start"] == "2020-02-20" and r["dayBefore"] == "HAUSSIER_CALME"
    assert r["lag"] == 2 and r["date"] == "2020-02-24" and r["regime"] == "AGITE"
    assert r["changeSinceStart"] == pytest.approx(prices.adj_close[20] / prices.adj_close[17] - 1)
    assert r["stableLag"] == 5 and r["stableDate"] == "2020-02-27", "le jour agite isole ne compte pas"
    assert r["stableChangeSinceStart"] == pytest.approx(prices.adj_close[23] / prices.adj_close[17] - 1)
    inside = rg.reaction(regimes, prices, "SPY", "2020-03-02")     # deja dans la serie agitee
    assert inside["lag"] == 0 and inside["stableLag"] == 0 and inside["stableDate"] == "2020-03-02"
    assert rg.reaction(regimes, prices, "SPY", "2021-01-04")["start"] is None      # apres la fin de la serie
    calm = regimes.assign(regime="NEUTRE")
    assert rg.reaction(calm, prices, "SPY", "2020-02-20")["lag"] is None
