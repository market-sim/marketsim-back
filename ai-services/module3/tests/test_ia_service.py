"""
Tests du service IA (ia_service.py, phase 6) sur un modele SYNTHETIQUE fige dans un dossier temporaire, avec son
manifeste d'empreintes (meme structure que test-etendu-v1/frozen). Aucune donnee reelle, aucun reseau : les routes sont
appelees par le client de test de FastAPI (httpx).

Lancement :  python -m pytest tests/test_ia_service.py -q
"""
import json
import math
import os

import numpy as np
import pandas as pd
import pytest
from fastapi.testclient import TestClient
from scipy.special import expit
from threadpoolctl import threadpool_limits

import holdout as ho
import ia_service as ia
import walk_forward as wf
from conftest import DATA_DIR

NUMERIC = ["rsi_14", "macd_hist_rel", "dist_sma_20", "dist_sma_50", "dist_sma_200", "vol_20", "vol_60", "ret_5",
           "ret_20", "ret_60", "drawdown_252", "bollinger_pos", "atr_14_pct", "close_location", "gap_open"]
ONEHOT = ["cat_etf", "cat_stock", "cat_crypto", "strat_sma_cross", "strat_ema_cross", "strat_rsi", "strat_macd",
          "strat_bollinger", "strat_buy_and_hold"]
COLUMNS = NUMERIC + ONEHOT
THRESHOLD = 0.4567


def synthetic_rows():
    """Jeu synthetique du depot, sans la crypto (comme l'entrainement reel, qui exclut BTC/USD)."""
    df = pd.read_csv(DATA_DIR / "research-dataset-synthetic.csv")
    return df[df.cat_crypto == 0].reset_index(drop=True)


def write_frozen(root):
    """Modele fige synthetique : pipeline LR C=1 du projet, fiche, metriques et manifeste. Renvoie son empreinte."""
    rows = synthetic_rows()
    x = rows[COLUMNS].to_numpy(dtype=float)
    model = wf.fit_model("LR", {"C": 1.0}, x, rows.label.to_numpy().astype(int), rows.weight.to_numpy(dtype=float))
    frozen = root / ia.FROZEN_DIR
    folder = frozen / ia.APPROACH
    folder.mkdir(parents=True)
    import joblib
    joblib.dump(model, folder / "model.joblib")
    card = {"name": "synthetique-lr_C1.0_v1", "approach": ia.APPROACH, "modelType": "LOGISTIC_REGRESSION",
            "params": {"C": 1.0}, "threshold": THRESHOLD,
            "features": {"version": "m3-features-v1", "columns": COLUMNS}}
    (folder / "model_card.json").write_text(json.dumps(card, indent=2), encoding="utf-8")
    (folder / "metrics.json").write_text(json.dumps({"approach": ia.APPROACH}), encoding="utf-8")
    files = {f"{ia.APPROACH}/{n}": ho.file_sha256(folder / n) for n in ia.MODEL_FILES}
    manifest = {"name": "synthetique", "files": files, "thresholds": {ia.APPROACH: {"threshold": THRESHOLD}}}
    (frozen / ho.MANIFEST).write_text(json.dumps(manifest, indent=2), encoding="utf-8")
    return ho.file_sha256(frozen / ho.MANIFEST), model


@pytest.fixture
def frozen(tmp_path):
    sha, model = write_frozen(tmp_path)
    return tmp_path, sha, model


@pytest.fixture
def client(frozen):
    root, sha, _ = frozen
    return TestClient(ia.create_app(root, sha))


def signal(row, sid=None):
    """Signal JSON d'une ligne du jeu : NaN -> null, indicatrices en entiers."""
    features = {}
    for c in COLUMNS:
        v = row[c]
        features[c] = None if pd.isna(v) else (int(v) if c in ONEHOT else float(v))
    return {"id": sid if sid is not None else row["id"], "features": features}


def batch(rows):
    return {"signals": [signal(r) for _, r in rows.iterrows()]}


def post(client, route, body):
    """Corps JSON ecrit par json.dumps (flottants exacts ; NaN et Infinity possibles pour tester le refus)."""
    return client.post(route, content=json.dumps(body), headers={"Content-Type": "application/json"})


# ===================== demarrage =====================

def test_demarrage_refuse_si_le_manifeste_n_a_pas_l_empreinte_attendue(frozen):
    root, _, _ = frozen
    with pytest.raises(ia.StartupRefused, match="Manifeste du gel différent"):
        ia.create_app(root, "0" * 64)


@pytest.mark.parametrize("name", ia.MODEL_FILES)
def test_demarrage_refuse_si_un_fichier_fige_a_change(frozen, name):
    root, sha, _ = frozen
    path = root / ia.FROZEN_DIR / ia.APPROACH / name
    path.write_bytes(path.read_bytes() + b" ")
    with pytest.raises(ia.StartupRefused, match=f"modifié depuis le gel : {ia.APPROACH}/{name}"):
        ia.create_app(root, sha)


def test_demarrage_refuse_si_un_fichier_fige_manque(frozen):
    root, sha, _ = frozen
    (root / ia.FROZEN_DIR / ia.APPROACH / "metrics.json").unlink()
    with pytest.raises(ia.StartupRefused, match="Fichier figé absent"):
        ia.create_app(root, sha)


def test_demarrage_refuse_sans_dossier_fige_avec_un_message_clair(tmp_path, capsys):
    with pytest.raises(ia.StartupRefused, match="introuvable") as e:
        ia.create_app(tmp_path)
    assert "ne démarre pas" in str(e.value) and "hors du dépôt" in str(e.value)
    assert ia.main(["--data-dir", str(tmp_path), "--check"]) == 2
    assert "Démarrage refusé" in capsys.readouterr().err


def test_port_invalide_refuse():
    assert ia.main(["--port", "80", "--check"]) == 2


def test_un_seul_coeur_et_ecoute_locale():
    for v in ("OPENBLAS_NUM_THREADS", "OMP_NUM_THREADS", "MKL_NUM_THREADS"):
        assert os.environ[v] == "1"
    assert ia.HOST == "127.0.0.1"


# ===================== /health et /model =====================

def test_health_et_model_disent_le_statut_et_les_empreintes(client, frozen):
    root, sha, _ = frozen
    card_sha = ho.file_sha256(root / ia.FROZEN_DIR / ia.APPROACH / "model_card.json")
    h = client.get("/health").json()
    assert h["state"] == "UP" and h["status"]["code"] == "EXPLORATORY"
    assert h["status"]["label"] == "exploratoire, non validé par un test propre"
    assert h["model"]["modelCardSha256"] == card_sha and h["hashes"]["frozenManifest"] == sha
    m = client.get("/model").json()
    assert [v["name"] for v in m["variables"]] == COLUMNS
    assert m["threshold"] == THRESHOLD and m["maxSignals"] == 5000 and m["status"]["code"] == "EXPLORATORY"
    assert m["nullableVariables"] == ["dist_sma_200", "drawdown_252"]          # les colonnes vides a l'entrainement
    # indicatrices jamais a 1 a l'entrainement (le jeu synthetique n'a ni crypto, ni EMA_CROSS, ni BUY_AND_HOLD)
    assert m["outOfDomain"]["variables"] == ["cat_crypto", "strat_ema_cross", "strat_buy_and_hold"]


# ===================== /predict et /explain =====================

def test_predict_egal_au_pipeline_et_seuil(client, frozen):
    _, _, model = frozen
    rows = synthetic_rows()
    r = post(client, "/predict", batch(rows)).json()
    p = np.array([x["probability"] for x in r["results"]])
    with threadpool_limits(1):
        ref = wf.predict(model, rows[COLUMNS].to_numpy(dtype=float))
    assert np.max(np.abs(p - ref)) <= 1e-15
    assert [x["accepted"] for x in r["results"]] == list(p >= THRESHOLD)
    assert [x["decision"] for x in r["results"]] == ["ACCEPTER" if a else "IGNORER" for a in p >= THRESHOLD]
    assert [x["id"] for x in r["results"]] == list(rows.id)
    assert r["status"] == "EXPLORATORY" and r["model"]["approach"] == "lr_C1.0_v1" and r["count"] == len(rows)


def test_explain_la_somme_des_contributions_redonne_le_log_odds(client):
    rows = synthetic_rows()
    pred = post(client, "/predict", batch(rows)).json()["results"]
    r = post(client, "/explain", batch(rows)).json()
    assert r["status"] == "EXPLORATORY"
    for e, p in zip(r["results"], pred):
        terms = []
        for c in e["contributions"]:
            assert c["contribution"] == c["coefficient"] * c["scaledValue"]
            terms.append(c["contribution"])
            if c["missingIndicator"]:
                ind = c["missingIndicator"]
                assert ind["contribution"] == ind["coefficient"] * ind["scaledValue"]
                terms.append(ind["contribution"])
        assert [c["variable"] for c in e["contributions"]] == COLUMNS
        assert math.fsum([e["intercept"]] + terms) == e["logOdds"]                       # exact
        total = e["intercept"] + sum(c["totalContribution"] for c in e["contributions"])
        assert abs(total - e["logOdds"]) <= 1e-12
        assert e["probability"] == float(expit(e["logOdds"])) == p["probability"]
        assert e["accepted"] == p["accepted"]


def test_valeur_absente_imputee_par_la_mediane_avec_indicatrice(client, frozen):
    _, _, model = frozen
    rows = synthetic_rows()
    missing = rows[rows.dist_sma_200.isna()].iloc[[0]]
    e = post(client, "/explain", batch(missing)).json()["results"][0]
    c = {x["variable"]: x for x in e["contributions"]}["dist_sma_200"]
    median = model.named_steps["imputer"].statistics_[COLUMNS.index("dist_sma_200")]
    assert c["value"] is None and c["imputed"] is True and c["valueUsed"] == median
    assert c["missingIndicator"] is not None


def test_meme_entree_meme_sortie_quel_que_soit_le_lot(client):
    rows = synthetic_rows()
    body = batch(rows)
    first = post(client, "/predict", body).json()
    assert post(client, "/predict", body).json() == first
    by_id = {x["id"]: x["probability"] for x in first["results"]}
    alone = [post(client, "/predict", {"signals": [s]}).json()["results"][0] for s in body["signals"][:40]]
    assert all(a["probability"] == by_id[a["id"]] for a in alone)                     # au bit pres
    shuffled = {"signals": list(reversed(body["signals"]))}
    assert all(x["probability"] == by_id[x["id"]] for x in post(client, "/predict", shuffled).json()["results"])


# ===================== validation stricte (422) =====================

def one(**changes):
    s = signal(synthetic_rows().iloc[0])
    for k, v in changes.items():
        if v is ...:
            del s["features"][k]
        else:
            s["features"][k] = v
    return {"signals": [s]}


@pytest.mark.parametrize("body, fragment", [
    (one(rsi_14=...), "rsi_14 : variable manquante"),
    (one(volume=1.0), "volume : variable inconnue du modèle"),
    (one(rsi_14=None), "rsi_14 : valeur absente non gérée par le modèle"),
    (one(rsi_14="50"), "n'est pas un nombre"),
    (one(rsi_14=True), "n'est pas un nombre"),
    (one(rsi_14=float("nan")), "valeur non finie"),
    (one(ret_5=float("inf")), "valeur non finie"),
    (one(cat_etf=0.5), "indicatrice : 0 ou 1 attendu"),
    (one(cat_etf=1, cat_stock=1), "une et une seule indicatrice de catégorie"),
    (one(strat_rsi=0, strat_macd=0, strat_sma_cross=0, strat_bollinger=0), "une et une seule indicatrice de stratégie"),
    (one(cat_etf=0, cat_stock=0, cat_crypto=1), "cat_crypto : hors du domaine du modèle : jamais vu à l'entraînement"),
    (one(strat_rsi=0, strat_macd=0, strat_sma_cross=0, strat_bollinger=0, strat_buy_and_hold=1),
     "strat_buy_and_hold : hors du domaine du modèle"),
    ({"signals": []}, "Lot vide"),
    ({"signals": one()["signals"] * 5001}, "Lot trop grand : 5001 signaux, 5000 au plus"),
    ({"signals": one()["signals"], "autre": 1}, "Requête invalide"),
    ({"signaux": []}, "Requête invalide"),
])
def test_validation_stricte_422(client, body, fragment):
    for route in ("/predict", "/explain"):
        r = post(client, route, body)
        assert r.status_code == 422
        assert fragment in r.json()["message"] or any(fragment in f"{e.get('variable')} : {e.get('problem')}"
                                                       for e in r.json()["errors"])
        assert r.json()["status"] == "EXPLORATORY"


def test_valeur_absente_acceptee_pour_une_variable_avec_indicatrice(client):
    r = post(client, "/predict", one(dist_sma_200=None, drawdown_252=None))
    assert r.status_code == 200


def test_toutes_les_erreurs_sont_listees(client):
    r = post(client, "/predict", one(rsi_14=..., ret_5=None, volume=2.0)).json()
    assert r["message"].startswith("3 problème(s)")
    assert {e["variable"] for e in r["errors"]} == {"rsi_14", "ret_5", "volume"}
