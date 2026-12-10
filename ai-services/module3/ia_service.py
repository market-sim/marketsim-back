"""
Module 3 - phase 6 : service IA (FastAPI) qui sert le modele de meta-labeling v1 fige en phase 5.

Modele servi : regression logistique C=1, variables m3-features-v1 (sans les regimes), figee le 2026-12-10 dans
<dossier de donnees>/test-etendu-v1/frozen/lr_C1.0_v1 (manifeste 7630310a...). Statut EXPLORATOIRE : au test de la
phase 5 il a fait mieux que « tout accepter » (+0,43 pt par trade, IC 95 % [+0,14 ; +0,77], bloc principal de 3 522
trades), mais ce n'etait pas la configuration retenue d'avance (la retenue etait la v2, avec les regimes). Ce n'est
donc pas un resultat valide par un test propre. Le statut est renvoye par toutes les routes.

Rien n'est appris ici, rien n'est ecrit : le service lit les fichiers figes, en verifie les empreintes au demarrage
et refuse de demarrer si l'une differe du manifeste, ou si le dossier fige manque.

Calcul (identique pour /predict et /explain) :
  - imputation (mediane + indicatrice « valeur absente ») et mise a l'echelle par les etapes du pipeline fige ;
  - log-odds = SOMME EXACTE (math.fsum) de l'ordonnee a l'origine et des termes coefficient x valeur mise a l'echelle ;
  - probabilite = expit(log-odds), comme LogisticRegression.predict_proba ; accepte si probabilite >= seuil.
  predict_proba n'est pas utilise : son produit matriciel (OpenBLAS) additionne dans un ordre qui depend de la taille
  du lot et de l'emplacement memoire, et deux appels identiques peuvent differer au dernier bit. La somme exacte donne
  toujours le meme resultat pour un signal, quel que soit le lot (ecart a predict_proba : au plus ~1e-15).

Lancement :  start-ia.bat   (ou : python ia_service.py [--port 8093] [--data-dir ...] [--check])
Ecoute sur 127.0.0.1 seulement, un seul processus, calcul sur un seul coeur.
"""
import os

# Un seul coeur pour BLAS et OpenMP, AVANT tout import qui charge numpy (meme regle que les scripts).
for _variable in ("OPENBLAS_NUM_THREADS", "OMP_NUM_THREADS", "MKL_NUM_THREADS"):
    os.environ[_variable] = "1"

import argparse  # noqa: E402
import datetime  # noqa: E402
import json  # noqa: E402
import math  # noqa: E402
import socket  # noqa: E402
import sys  # noqa: E402
import threading  # noqa: E402
from pathlib import Path  # noqa: E402
from typing import Any, Optional  # noqa: E402

import joblib  # noqa: E402
import numpy as np  # noqa: E402
from fastapi import FastAPI, Request  # noqa: E402
from fastapi.exceptions import RequestValidationError  # noqa: E402
from fastapi.responses import JSONResponse  # noqa: E402
from pydantic import BaseModel, ConfigDict  # noqa: E402
from scipy.special import expit  # noqa: E402
from threadpoolctl import threadpool_limits  # noqa: E402

import holdout as ho  # noqa: E402  (empreinte d'un fichier, nom du manifeste, nom de l'approche v1)

# ===================== modele servi : fixe par la decision de la phase 6 =====================

HOST = "127.0.0.1"                       # jamais d'autre adresse : service local, appele par le back
DEFAULT_PORT = 8093                      # 8081 back, 5173 front, 3306 MySQL, 80/443 Apache, 8090/8091 module 5
FROZEN_DIR = Path("test-etendu-v1") / "frozen"
FROZEN_MANIFEST_SHA256 = "7630310aebc4c594440250281f3cd816cba3d048de99ae9258cf90a3bd599398"
APPROACH = ho.V1                         # "lr_C1.0_v1"
MODEL_FILES = ("model.joblib", "model_card.json", "metrics.json")
FEATURE_VERSION = "m3-features-v1"
MODEL_TYPE = "LOGISTIC_REGRESSION"
NUMERIC_COUNT = 15                       # 15 variables numeriques, puis 9 indicatrices (3 cat_, 6 strat_)
CATEGORY_PREFIX, STRATEGY_PREFIX = "cat_", "strat_"
MAX_SIGNALS = 5000                       # taille maximale d'un lot (/predict et /explain)
MAX_LISTED_ERRORS = 50
ACCEPT, IGNORE = "ACCEPTER", "IGNORER"
OUT_OF_DOMAIN = "hors du domaine du modèle : jamais vu à l'entraînement"

STATUS = {
    "code": "EXPLORATORY",
    "label": "exploratoire, non validé par un test propre",
    "explanation": ("Au test de la phase 5 (bloc principal : 3 522 trades sur 26 instruments jamais vus, entrées à "
                    "partir de 2021), ce modèle a fait mieux que « tout accepter » : +0,43 pt par trade, IC 95 % "
                    "[+0,14 ; +0,77]. Mais ce n'était pas la configuration retenue d'avance (la retenue était la "
                    "régression logistique C=1 v2, avec les régimes, qui n'a rien apporté). Ce résultat n'est donc pas "
                    "validé par un test propre."),
    "reference": {
        "phase": 5,
        "testDirectory": "test-etendu-v1/test",
        "frozenManifestSha256": FROZEN_MANIFEST_SHA256,
        "freezeCommit": "b0b6c0f96b914e3dc1f5381888ecbbd56f1fa53d",
        "block": "principal",
        "trades": 3522,
        "gapVsAcceptAll": 0.0043,
        "ci95": [0.0014, 0.0077],
    },
}

COMPUTATION = ("Imputation (médiane + indicatrice « valeur absente ») et mise à l'échelle par le pipeline figé ; "
               "log-odds = somme exacte (math.fsum) de l'ordonnée à l'origine et des termes coefficient × valeur mise "
               "à l'échelle ; probabilité = 1 / (1 + exp(−log-odds)) ; accepté si probabilité ≥ seuil.")


class StartupRefused(Exception):
    """Le service ne demarre pas : dossier fige absent, empreinte differente, fiche inattendue."""


def default_data_dir():
    """Dossier des donnees de recherche : M3_IA_DATA_DIR, sinon <home>/marketsim-research (comme le back)."""
    return Path(os.environ.get("M3_IA_DATA_DIR") or Path.home() / "marketsim-research")


# ===================== chargement et verification du modele fige =====================

class FrozenModel:
    """Modele v1 fige, verifie contre le manifeste. Lecture seule."""

    def __init__(self, data_dir, expected_manifest_sha256=FROZEN_MANIFEST_SHA256):
        self.data_dir = Path(data_dir)
        self.frozen = self.data_dir / FROZEN_DIR
        folder = self.frozen / APPROACH
        manifest_path = self.frozen / ho.MANIFEST
        if not manifest_path.is_file():
            raise StartupRefused(
                f"Dossier figé de la phase 5 introuvable ou incomplet : {manifest_path} n'existe pas. Le service a "
                f"besoin de {FROZEN_DIR.as_posix()}/ dans le dossier de données ({self.data_dir}), hors du dépôt "
                "(M3_IA_DATA_DIR ou --data-dir pour un autre dossier). Le service ne démarre pas.")
        manifest_sha = ho.file_sha256(manifest_path)
        if manifest_sha != expected_manifest_sha256:
            raise StartupRefused(f"Manifeste du gel différent : empreinte {manifest_sha}, attendue "
                                 f"{expected_manifest_sha256}. Le service ne démarre pas.")
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
        hashes = {}
        for name in MODEL_FILES:
            key = f"{APPROACH}/{name}"
            path = folder / name
            if key not in manifest.get("files", {}):
                raise StartupRefused(f"{key} n'est pas dans le manifeste du gel. Le service ne démarre pas.")
            if not path.is_file():
                raise StartupRefused(f"Fichier figé absent : {path}. Le service ne démarre pas.")
            actual = ho.file_sha256(path)
            if actual != manifest["files"][key]:
                raise StartupRefused(f"Fichier figé modifié depuis le gel : {key} (empreinte {actual}, manifeste "
                                     f"{manifest['files'][key]}). Le service ne démarre pas.")
            hashes[name] = actual
        self.manifest_sha256 = manifest_sha
        self.card_sha256 = hashes["model_card.json"]
        self.joblib_sha256 = hashes["model.joblib"]
        self.metrics_sha256 = hashes["metrics.json"]
        self.card = json.loads((folder / "model_card.json").read_text(encoding="utf-8"))
        self.metrics = json.loads((folder / "metrics.json").read_text(encoding="utf-8"))
        self._check_card(manifest)
        self.pipeline = joblib.load(folder / "model.joblib")
        self._check_pipeline()

    def _check_card(self, manifest):
        card = self.card
        problems = []
        if card.get("modelType") != MODEL_TYPE:
            problems.append(f"type {card.get('modelType')!r} au lieu de {MODEL_TYPE}")
        if card.get("approach") != APPROACH:
            problems.append(f"approche {card.get('approach')!r} au lieu de {APPROACH}")
        features = card.get("features", {})
        if features.get("version") != FEATURE_VERSION:
            problems.append(f"variables {features.get('version')!r} au lieu de {FEATURE_VERSION}")
        columns = list(features.get("columns", []))
        numeric, onehot = columns[:NUMERIC_COUNT], columns[NUMERIC_COUNT:]
        if (len(columns) != NUMERIC_COUNT + 9 or len(set(columns)) != len(columns)
                or any(c.startswith((CATEGORY_PREFIX, STRATEGY_PREFIX)) for c in numeric)
                or sum(c.startswith(CATEGORY_PREFIX) for c in onehot) != 3
                or sum(c.startswith(STRATEGY_PREFIX) for c in onehot) != 6):
            problems.append("liste de variables inattendue (15 numériques, 3 cat_, 6 strat_ attendues)")
        threshold = card.get("threshold")
        if not isinstance(threshold, float) or threshold != manifest["thresholds"][APPROACH]["threshold"]:
            problems.append("seuil absent ou différent de celui du manifeste")
        if problems:
            raise StartupRefused("Fiche du modèle inattendue : " + " ; ".join(problems) + ". Le service ne démarre pas.")
        self.columns = columns
        self.numeric = numeric
        self.onehot = onehot
        self.threshold = threshold
        self.name = card["name"]

    def _check_pipeline(self):
        steps = [name for name, _ in getattr(self.pipeline, "steps", [])]
        if steps != ["imputer", "scaler", "model"]:
            raise StartupRefused(f"Pipeline inattendu (étapes {steps}). Le service ne démarre pas.")
        self.imputer = self.pipeline.named_steps["imputer"]
        self.scaler = self.pipeline.named_steps["scaler"]
        self.model = self.pipeline.named_steps["model"]
        indicator = getattr(self.imputer, "indicator_", None)
        n = len(self.columns)
        if (self.imputer.n_features_in_ != n or indicator is None or list(self.model.classes_) != [0, 1]
                or self.model.coef_.shape != (1, n + len(indicator.features_))):
            raise StartupRefused("Pipeline incompatible avec la fiche (nombre de variables, indicatrices ou classes). "
                                 "Le service ne démarre pas.")
        # variables qui acceptent une valeur absente : celles qui ont une indicatrice (absentes a l'entrainement)
        self.nullable_index = [int(j) for j in indicator.features_]
        self.nullable = [self.columns[j] for j in self.nullable_index]
        # indicatrices jamais a 1 a l'entrainement : moyenne du scaler nulle (ex. cat_crypto, strat_buy_and_hold)
        self.out_of_domain = [c for j, c in enumerate(self.columns)
                              if j >= NUMERIC_COUNT and float(self.scaler.mean_[j]) == 0.0]
        self.coefficients = [float(w) for w in self.model.coef_[0]]
        self.intercept = float(self.model.intercept_[0])

    # ----- calcul -----

    def scaled(self, x):
        """Valeurs apres imputation et mise a l'echelle (etapes du pipeline fige, operations element par element)."""
        return self.scaler.transform(self.imputer.transform(x))

    def log_odds(self, z_row):
        """Somme exacte de l'ordonnee a l'origine et des termes coefficient x valeur mise a l'echelle."""
        return math.fsum([self.intercept] + [w * float(v) for w, v in zip(self.coefficients, z_row)])

    def probabilities(self, x):
        z = self.scaled(x)
        logits = np.array([self.log_odds(row) for row in z], dtype=float)
        return expit(logits), logits, z

    def version(self):
        return {"name": self.name, "approach": APPROACH, "featureVersion": FEATURE_VERSION,
                "modelCardSha256": self.card_sha256, "joblibSha256": self.joblib_sha256}

    def hashes(self):
        return {"frozenManifest": self.manifest_sha256, "modelCard": self.card_sha256, "joblib": self.joblib_sha256,
                "metrics": self.metrics_sha256}


# ===================== validation stricte des signaux =====================

class Signal(BaseModel):
    model_config = ConfigDict(extra="forbid")
    id: Optional[str] = None
    features: dict[str, Any]


class Batch(BaseModel):
    model_config = ConfigDict(extra="forbid")
    signals: list[Signal]


class InvalidSignals(Exception):
    def __init__(self, message, errors=None):
        super().__init__(message)
        self.message = message
        self.errors = errors or []


def problem(index, signal_id, variable, text):
    return {"signal": index, "id": signal_id, "variable": variable, "problem": text}


def check_batch(batch: Batch, m: FrozenModel):
    """Matrice des valeurs (NaN = absente) ; InvalidSignals (422) au moindre probleme, avec la liste des erreurs."""
    n = len(batch.signals)
    if n == 0:
        raise InvalidSignals("Lot vide : au moins un signal est attendu.")
    if n > MAX_SIGNALS:
        raise InvalidSignals(f"Lot trop grand : {n} signaux, {MAX_SIGNALS} au plus par appel.")
    known, nullable, out = set(m.columns), set(m.nullable), set(m.out_of_domain)
    x = np.empty((n, len(m.columns)), dtype=float)
    errors = []
    for i, s in enumerate(batch.signals):
        given = s.features
        for name in sorted(set(given) - known):
            errors.append(problem(i, s.id, name, "variable inconnue du modèle"))
        for j, name in enumerate(m.columns):
            if name not in given:
                errors.append(problem(i, s.id, name, "variable manquante"))
                continue
            v = given[name]
            if v is None:
                if name in nullable:
                    x[i, j] = np.nan
                else:
                    errors.append(problem(i, s.id, name, "valeur absente non gérée par le modèle (seules "
                                          + ", ".join(m.nullable) + " acceptent une valeur absente)"))
                continue
            if isinstance(v, bool) or not isinstance(v, (int, float)):
                errors.append(problem(i, s.id, name, "n'est pas un nombre"))
                continue
            v = float(v)
            if not math.isfinite(v):
                errors.append(problem(i, s.id, name, "valeur non finie"))
                continue
            if j >= NUMERIC_COUNT:
                if v not in (0.0, 1.0):
                    errors.append(problem(i, s.id, name, "indicatrice : 0 ou 1 attendu"))
                    continue
                if v == 1.0 and name in out:
                    errors.append(problem(i, s.id, name, OUT_OF_DOMAIN))
            x[i, j] = v
        for prefix, label in ((CATEGORY_PREFIX, "catégorie"), (STRATEGY_PREFIX, "stratégie")):
            group = [c for c in m.onehot if c.startswith(prefix)]
            if all(isinstance(given.get(c), (int, float)) and not isinstance(given.get(c), bool) for c in group):
                ones = sum(1 for c in group if given[c] == 1)
                if ones != 1:
                    errors.append(problem(i, s.id, prefix + "*", f"une et une seule indicatrice de {label} à 1 "
                                          f"attendue ({ones} trouvée(s))"))
    if errors:
        first = errors[0]
        message = (f"{len(errors)} problème(s) dans les signaux ; premier : signal {first['signal']}"
                   + (f" ({first['id']})" if first["id"] else "") + f", {first['variable']} : {first['problem']}.")
        raise InvalidSignals(message, errors[:MAX_LISTED_ERRORS])
    return x


# ===================== application =====================

def create_app(data_dir=None, expected_manifest_sha256=FROZEN_MANIFEST_SHA256):
    """Application FastAPI ; verifie le modele fige AVANT de la creer (StartupRefused sinon)."""
    m = FrozenModel(data_dir or default_data_dir(), expected_manifest_sha256)
    lock = threading.Lock()                # un seul calcul a la fois
    started = datetime.datetime.now().astimezone().isoformat(timespec="seconds")
    app = FastAPI(title="Module 3 — service IA (modèle v1, exploratoire)", version="1")
    app.state.model = m

    @app.exception_handler(InvalidSignals)
    async def invalid(_: Request, exc: InvalidSignals):
        return JSONResponse(status_code=422, content={"message": exc.message, "errors": exc.errors,
                                                      "status": STATUS["code"]})

    @app.exception_handler(RequestValidationError)
    async def malformed(_: Request, exc: RequestValidationError):
        details = [{"where": ".".join(str(p) for p in e.get("loc", ())), "problem": e.get("msg", "")}
                   for e in exc.errors()[:MAX_LISTED_ERRORS]]
        return JSONResponse(status_code=422, content={
            "message": "Requête invalide : corps JSON attendu de la forme {\"signals\": [{\"id\": \"…\", "
                       "\"features\": {\"variable\": valeur, …}}]}, sans autre champ.",
            "errors": details, "status": STATUS["code"]})

    @app.get("/health")
    def health():
        return {"state": "UP", "service": "module3-ia", "startedAt": started, "status": STATUS,
                "model": m.version(), "hashes": m.hashes(),
                "registry": "le modèle s'identifie par l'empreinte de sa fiche (model.modelCardSha256) ; son id "
                            "dépend de la base", "singleCore": True}

    @app.get("/model")
    def model():
        variables = []
        for j, name in enumerate(m.columns):
            variables.append({"position": j, "name": name,
                              "kind": "numérique" if j < NUMERIC_COUNT else "indicatrice 0/1",
                              "nullable": name in m.nullable, "outOfDomainWhenOne": name in m.out_of_domain})
        return {"status": STATUS, "version": m.version(), "hashes": m.hashes(), "threshold": m.threshold,
                "decisionRule": f"{ACCEPT} si probabilité ≥ seuil, sinon {IGNORE}", "computation": COMPUTATION,
                "maxSignals": MAX_SIGNALS, "featureVersion": FEATURE_VERSION, "variables": variables,
                "nullableVariables": m.nullable, "outOfDomain": {"variables": m.out_of_domain, "message": OUT_OF_DOMAIN},
                "card": m.card}

    @app.post("/predict")
    def predict(batch: Batch):
        x = check_batch(batch, m)
        with lock, threadpool_limits(limits=1):
            p, logits, _ = m.probabilities(x)
        results = [{"id": s.id, "probability": float(p[i]), "decision": ACCEPT if p[i] >= m.threshold else IGNORE,
                    "accepted": bool(p[i] >= m.threshold)} for i, s in enumerate(batch.signals)]
        return {"status": STATUS["code"], "statusLabel": STATUS["label"], "model": m.version(),
                "threshold": m.threshold, "count": len(results), "results": results}

    @app.post("/explain")
    def explain(batch: Batch):
        x = check_batch(batch, m)
        with lock, threadpool_limits(limits=1):
            p, logits, z = m.probabilities(x)
            imputed = m.imputer.transform(x)
        n = len(m.columns)
        indicator_of = {j: n + k for k, j in enumerate(m.nullable_index)}
        out = []
        for i, s in enumerate(batch.signals):
            entries = []
            for j, name in enumerate(m.columns):
                term = m.coefficients[j] * float(z[i, j])
                missing = None
                total = term
                if j in indicator_of:
                    k = indicator_of[j]
                    ind_term = m.coefficients[k] * float(z[i, k])
                    missing = {"scaledValue": float(z[i, k]), "coefficient": m.coefficients[k],
                               "contribution": ind_term}
                    total = math.fsum([term, ind_term])
                raw = x[i, j]
                entries.append({"variable": name, "value": None if np.isnan(raw) else float(raw),
                                "imputed": bool(np.isnan(raw)), "valueUsed": float(imputed[i, j]),
                                "scaledValue": float(z[i, j]), "coefficient": m.coefficients[j],
                                "contribution": term, "missingIndicator": missing, "totalContribution": total})
            out.append({"id": s.id, "probability": float(p[i]), "logOdds": float(logits[i]),
                        "intercept": m.intercept, "decision": ACCEPT if p[i] >= m.threshold else IGNORE,
                        "accepted": bool(p[i] >= m.threshold), "contributions": entries})
        return {"status": STATUS["code"], "statusLabel": STATUS["label"], "model": m.version(),
                "threshold": m.threshold,
                "explanation": ("Contribution exacte de chaque variable au log-odds : coefficient × valeur mise à "
                                "l'échelle (plus, pour les variables qui ont une indicatrice « valeur absente », le "
                                "terme de cette indicatrice). log-odds = ordonnée à l'origine + somme de tous les "
                                "termes (somme exacte) ; probabilité = 1 / (1 + exp(−log-odds)). Pas de SHAP : pour "
                                "une régression logistique, cette décomposition est exacte."),
                "count": len(out), "results": out}

    return app


# ===================== lancement =====================

def port_in_use(port):
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        try:
            s.bind((HOST, port))
        except OSError:
            return True
    return False


def main(argv=None):
    for stream in (sys.stdout, sys.stderr):      # console Windows (cp1252) : un caractere absent ne fait pas planter
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(errors="replace")
    parser = argparse.ArgumentParser(description="Service IA du module 3 (modèle v1, exploratoire).")
    parser.add_argument("--data-dir", default=None, help="dossier des données (défaut : M3_IA_DATA_DIR ou "
                                                         "<home>/marketsim-research)")
    parser.add_argument("--port", type=int, default=None, help=f"port (défaut : M3_IA_PORT ou {DEFAULT_PORT})")
    parser.add_argument("--check", action="store_true", help="vérifie le modèle figé puis s'arrête")
    args = parser.parse_args(argv)
    port = args.port if args.port is not None else int(os.environ.get("M3_IA_PORT") or DEFAULT_PORT)
    if not 1024 <= port <= 65535:
        print(f"Port invalide : {port} (1024 à 65535).", file=sys.stderr)
        return 2
    try:
        app = create_app(args.data_dir)
    except StartupRefused as e:
        print(f"Démarrage refusé : {e}", file=sys.stderr)
        return 2
    m = app.state.model
    print(f"Modèle vérifié : {m.name} (fiche {m.card_sha256[:8]}…, joblib {m.joblib_sha256[:8]}…, manifeste "
          f"{m.manifest_sha256[:8]}…), statut {STATUS['code']} : {STATUS['label']}.")
    if args.check:
        return 0
    if port_in_use(port):
        print(f"Le port {port} est déjà utilisé sur {HOST} : le service tourne peut-être déjà, sinon choisissez un "
              "autre port (--port ou M3_IA_PORT).", file=sys.stderr)
        return 2
    import uvicorn
    print(f"Service IA sur http://{HOST}:{port} (un seul processus, un seul cœur). Ctrl+C pour l'arrêter.")
    uvicorn.run(app, host=HOST, port=port, workers=1, log_level="info")
    return 0


if __name__ == "__main__":
    sys.exit(main())
