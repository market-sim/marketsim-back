"""
Tests des diagnostics ajoutes apres les resultats du test (holdout_diagnostics.py), sur des sorties synthetiques :
ils relisent les sorties officielles sans les modifier, verifient leur empreinte et ne sont jamais ecrases.
"""
import json
import sys
from pathlib import Path

import numpy as np
import pandas as pd
import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import holdout as ho  # noqa: E402
import holdout_diagnostics as hd  # noqa: E402
import regimes as rg  # noqa: E402
import walk_forward as wf  # noqa: E402

FINAL_LIST = ["XLB", "XLE", "XLF", "XLI", "XLK", "XLP", "XLU", "XLV", "XLY", "EWJ", "EWG", "EWU", "EWC", "FXI",
              "EWZ", "IEF", "LQD", "HYG", "TIP", "SLV", "USO", "UNG", "INTC", "MCD", "MO", "C"]


def fake_test_dir(tmp: Path):
    """Sorties d'un faux test : quelques trades du bloc principal, un du bloc secondaire."""
    rows = [("principal", "XLK", "MACD", "2021-03-01", 1, 0.02, [True, True, True, True, True]),
            ("principal", "XLK", "RSI", "2022-05-02", 0, -0.01, [True, True, False, False, True]),
            ("principal", "INTC", "MACD", "2021-07-01", 1, 0.04, [True, True, True, False, True]),
            ("principal", "UNG", "EMA_CROSS", "2022-01-03", 0, -0.03, [True, True, False, False, False]),
            ("secondaire", "XLK", "MACD", "2015-01-02", 1, 0.5, [True, True, True, True, True])]
    records = []
    for k, (block, sym, strat, entry, label, ret, acc) in enumerate(rows):
        rec = {"block": block, "id": f"{sym}:{strat}:{entry}", "symbol": sym, "category": "ETF", "strategy": strat,
               "signal_date": entry, "entry_date": entry, "exit_date": entry, "label": label, "return_rate": ret}
        for j, n in enumerate(ho.APPROACHES):
            rec["p_" + n] = 0.3 + 0.1 * j + 0.01 * k
        for n, a in zip(ho.APPROACHES, acc):
            rec["accepted_" + n] = a
        records.append(rec)
    columns = list(records[0])
    text = wf.csv_text(records, columns)
    tmp.mkdir(parents=True)
    (tmp / "predictions.csv").write_text(text, encoding="utf-8", newline="")
    description = {"outputs": {"predictions.csv": rg.sha256_lines(text)},
                   "thresholds": {n: 0.35 for n in ho.APPROACHES},
                   "frozen": {"manifestSha256": "m" * 64}, "commit": {"commit": "c" * 40}}
    (tmp / "description.json").write_text(json.dumps(description), encoding="utf-8")
    return tmp


def test_classe_de_chaque_instrument_du_test():
    classes = {s: hd.instrument_class(s) for s in FINAL_LIST}
    assert classes["XLK"] == "secteurs" and classes["FXI"] == "international" and classes["EWJ"] == "international"
    assert classes["IEF"] == "obligations" and classes["UNG"] == "matieres_premieres" and classes["INTC"] == "actions"
    assert sorted(pd.Series(classes).value_counts().to_dict().items()) == sorted(
        {"secteurs": 9, "international": 6, "obligations": 4, "matieres_premieres": 3, "actions": 4}.items())
    with pytest.raises(ValueError):
        hd.instrument_class("ZZZ")


def test_groupes_calcules_a_la_main(tmp_path):
    test_dir = fake_test_dir(tmp_path / "test")
    doc = hd.diagnostics(test_dir, tmp_path / "diag", log=lambda m: None)
    assert doc["trades"] == 4                       # bloc principal seulement
    by = {(r["grouping"], r["group"], r["approach"]): r for r in doc["groups"]}
    xlk = by[("classe", hd.CLASS_LABELS["secteurs"], ho.V1)]
    assert xlk["trades"] == 2 and xlk["accepted"] == 1 and xlk["acceptedShare"] == 0.5
    stocks = by[("classe", hd.CLASS_LABELS["actions"], ho.V1)]
    assert stocks["accepted"] == 0 and stocks["meanReturnAccepted"] is None and stocks["delta"] is None
    macd = by[("strategie", "MACD", ho.RETAINED)]
    assert macd["trades"] == 2 and macd["meanReturnAll"] == pytest.approx(0.03) and macd["delta"] == pytest.approx(0)
    y2022 = by[("annee", "2022", ho.STRATEGY_THRESHOLD)]
    assert y2022["trades"] == 2 and y2022["accepted"] == 0 and y2022["winRateAll"] == 0
    y2021 = by[("annee", "2021", ho.V1)]
    assert y2021["meanReturnAccepted"] == pytest.approx(0.02) and y2021["delta"] == pytest.approx(0.02 - 0.03)
    for key, _ in hd.GROUPINGS:                     # chaque decoupage couvre tout le bloc
        assert sum(r["trades"] for r in doc["groups"] if r["grouping"] == key and r["approach"] == ho.RETAINED) == 4
    p = doc["probabilities"][ho.RETAINED]
    assert p["threshold"] == 0.35 and p["shareAtOrAboveThreshold"] == 1.0
    assert p["median"] == pytest.approx(np.median([0.3 + 0.4 + 0.01 * k for k in range(4)]))


def test_sorties_officielles_intactes_et_jamais_ecrasees(tmp_path):
    test_dir = fake_test_dir(tmp_path / "test")
    before = {f.name: f.read_bytes() for f in test_dir.iterdir()}
    hd.diagnostics(test_dir, tmp_path / "diag", log=lambda m: None)
    assert {f.name: f.read_bytes() for f in test_dir.iterdir()} == before
    assert sorted(f.name for f in (tmp_path / "diag").iterdir()) == ["diagnostics.csv", "diagnostics.html",
                                                                    "diagnostics.json"]
    html = (tmp_path / "diag" / "diagnostics.html").read_text(encoding="utf-8")
    assert "ajoutés après les résultats" in html
    with pytest.raises(SystemExit):                 # dossier existant : jamais ecrase
        hd.diagnostics(test_dir, tmp_path / "diag", log=lambda m: None)


def test_empreinte_des_predictions_verifiee(tmp_path):
    test_dir = fake_test_dir(tmp_path / "test")
    text = (test_dir / "predictions.csv").read_text(encoding="utf-8").replace("0.04", "0.05")
    (test_dir / "predictions.csv").write_text(text, encoding="utf-8", newline="")
    with pytest.raises(SystemExit):
        hd.diagnostics(test_dir, tmp_path / "diag", log=lambda m: None)
    assert not (tmp_path / "diag").exists()
