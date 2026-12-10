"""
Parite du service IA (phase 6) avec le test de la phase 5, sur les VRAIES donnees (hors du depot). Sautee, avec un
message, si elles sont absentes (autre machine, integration continue).

Donnees lues (lecture seule), chacune verifiee par son empreinte :
  - modele fige : <donnees>/test-etendu-v1/frozen (manifeste 7630310a..., verifie par le service lui-meme) ;
  - jeu d'etendu-v1 : research-dataset-all-etendu-v1.csv (empreinte de sa description, comme evaluate) ;
  - predictions du test : test-etendu-v1/test/predictions.csv (empreinte notee dans test/description.json).

Critere (decision du 2026-12-10) : decisions identiques a 100 %, ecart de probabilite <= 1e-15. Contre-epreuve :
scikit-learn sur la meme matrice qu'evaluate (21 822 lignes : les 22 052 du jeu moins
les 230 de BTC/USD) redonne la colonne v1 au bit pres.

Echantillon : 300 trades du bloc principal, regulierement espaces ; M3_IA_PARITY_ALL=1 pour les 3 522.
Lancement :  python -m pytest tests/test_ia_service_parity.py -q -s
"""
import csv
import io
import json
import math
import os
from pathlib import Path

import numpy as np
import pytest
from fastapi.testclient import TestClient
from threadpoolctl import threadpool_limits

import ia_service as ia
import regimes as rg
import walk_forward as wf

DATA = Path(os.environ.get("M3_IA_DATA_DIR") or Path.home() / "marketsim-research")
TEST_DIR = DATA / "test-etendu-v1" / "test"
NEEDED = [DATA / ia.FROZEN_DIR / "manifest.json", TEST_DIR / "predictions.csv", TEST_DIR / "description.json",
          DATA / "research-dataset-all-etendu-v1.csv", DATA / "research-dataset-all-etendu-v1.json"]
MISSING = [str(p) for p in NEEDED if not p.is_file()]
pytestmark = pytest.mark.skipif(bool(MISSING), reason="Données réelles de la phase 5 absentes (" + ", ".join(MISSING)
                                + ") : contrôle de parité sauté.")

V1 = "lr_C1.0_v1"
SAMPLE = 300
MAX_GAP = 1e-15


@pytest.fixture(scope="module")
def real():
    app = ia.create_app(DATA)                                   # empreinte du manifeste : la constante du service
    rows_all, desc, _ = wf.load_dataset(DATA, "etendu-v1")      # meme lecture qu'evaluate, empreinte verifiee
    text = (TEST_DIR / "predictions.csv").read_bytes().decode("utf-8")
    expected = json.loads((TEST_DIR / "description.json").read_text(encoding="utf-8"))["outputs"]["predictions.csv"]
    assert rg.sha256_lines(text) == expected, "predictions.csv n'est pas celui du test de la phase 5"
    predictions = list(csv.DictReader(io.StringIO(text)))
    return app, rows_all, predictions


def as_signal(row, columns, onehot):
    return {"id": row["id"], "features": {c: (None if isinstance(row[c], float) and math.isnan(row[c])
                                              else (int(row[c]) if c in onehot else float(row[c])))
                                          for c in columns}}


def principal(real):
    app, rows_all, predictions = real
    block = [p for p in predictions if p["block"] == "principal"]
    if os.environ.get("M3_IA_PARITY_ALL") != "1":
        keep = sorted(set(np.linspace(0, len(block) - 1, SAMPLE).round().astype(int)))
        block = [block[i] for i in keep]
    return block


def test_le_service_verifie_le_vrai_modele_fige(real):
    m = real[0].state.model
    assert m.card_sha256 == "d6656da13dc58fc50ab211ebf5f90b5f1c5448fd1c7c3fdfc91ecd4a04485667"
    assert m.threshold == 0.40893516099390276 and len(m.columns) == 24
    assert m.out_of_domain == ["cat_crypto", "strat_buy_and_hold"]


def test_parite_des_probabilites_et_des_decisions(real):
    app, rows_all, _ = real
    m = app.state.model
    block = principal(real)
    rows = rows_all.set_index("id", drop=False)
    onehot = set(m.onehot)
    signals = [as_signal(rows.loc[p["id"]], m.columns, onehot) for p in block]
    client = TestClient(app)
    results = []
    for k in range(0, len(signals), ia.MAX_SIGNALS):
        r = client.post("/predict", content=json.dumps({"signals": signals[k:k + ia.MAX_SIGNALS]}),
                        headers={"Content-Type": "application/json"})
        assert r.status_code == 200, r.text
        results += r.json()["results"]
    got = np.array([x["probability"] for x in results])
    ref = np.array([float(p["p_" + V1]) for p in block])
    accepted_ref = [p["accepted_" + V1] == "true" for p in block]
    gap = float(np.max(np.abs(got - ref)))
    identical = int((got == ref).sum())
    print(f"\nParité /predict sur {len(block)} trades du bloc principal : {identical} identiques au bit près, "
          f"écart maximal {gap:.3e}, décisions identiques : "
          f"{sum(a == b for a, b in zip([x['accepted'] for x in results], accepted_ref))}/{len(block)}, "
          f"plus petit écart au seuil : {float(np.min(np.abs(ref - m.threshold))):.3e}")
    assert [x["id"] for x in results] == [p["id"] for p in block]
    assert [x["accepted"] for x in results] == accepted_ref                      # 100 % des decisions
    assert gap <= MAX_GAP


def test_contre_epreuve_scikit_learn_sur_la_matrice_d_evaluate(real):
    """Meme matrice, meme ordre, meme appel qu'evaluate (holdout.frozen_scores) : la colonne v1 au bit pres."""
    app, rows_all, predictions = real
    m = app.state.model
    rows = rows_all[rows_all.symbol != wf.UNSEEN_SYMBOL]
    rows = rows.sort_values(["symbol", "strategy", "entry_date"], kind="stable").reset_index(drop=True)
    with threadpool_limits(limits=1):
        p = wf.predict(m.pipeline, rows[m.columns].to_numpy(dtype=float))
    by_id = dict(zip(rows.id, p))
    got = np.array([by_id[x["id"]] for x in predictions])
    ref = np.array([float(x["p_" + V1]) for x in predictions])
    print(f"\nContre-épreuve scikit-learn sur la matrice d'evaluate ({len(rows)} lignes) : "
          f"{int((got == ref).sum())}/{len(ref)} probabilités des trois blocs identiques au bit près")
    assert len(rows) == 21822 and len(ref) == 3522 + 6909 + 1684
    assert (got == ref).all()


def test_explain_redonne_le_log_odds_sur_donnees_reelles(real):
    app, rows_all, _ = real
    m = app.state.model
    block = principal(real)[:50]
    rows = rows_all.set_index("id", drop=False)
    body = {"signals": [as_signal(rows.loc[p["id"]], m.columns, set(m.onehot)) for p in block]}
    client = TestClient(app)
    e = client.post("/explain", content=json.dumps(body), headers={"Content-Type": "application/json"}).json()
    p = client.post("/predict", content=json.dumps(body), headers={"Content-Type": "application/json"}).json()
    for x, y in zip(e["results"], p["results"]):
        terms = [c["contribution"] for c in x["contributions"]]
        terms += [c["missingIndicator"]["contribution"] for c in x["contributions"] if c["missingIndicator"]]
        assert math.fsum([x["intercept"]] + terms) == x["logOdds"]
        assert x["probability"] == y["probability"]
