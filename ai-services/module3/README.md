# Module 3 — scripts hors ligne : meta-labeling, régimes de volatilité, validation glissante

Trois scripts, lancés à la main, jamais branchés à l'application :
- `meta_labeling.py` : modèle de meta-labeling (ci-dessous) ;
- `regimes.py` : régimes de volatilité par un HMM (section « Régimes de volatilité ») ;
- `walk_forward.py` : validation glissante du meta-labeling, avec ou sans régimes (section « Validation glissante »).

## Meta-labeling

Le modèle apprend, pour chaque signal d'achat d'une stratégie à règles, si le trade sera gagnant après frais, puis
**accepte ou rejette** le signal. Il n'est pas encore branché à l'application.

Le script compare quatre approches :
- « tout accepter » ;
- « stratégie seule » ;
- régression logistique ;
- Random Forest.

Il ajoute des explications SHAP.

## Installation (une fois)

L'environnement virtuel se crée hors du dépôt, avec Python 3.11 ou 3.12 :

```powershell
python -m venv C:\Users\Acer\marketsim-research\.venv-m3
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe -m pip install -r requirements.txt
```

## Données d'entrée

Les données viennent du back, et ne sont jamais copiées dans le dépôt. Il faut deux fichiers :
- `research-dataset-<nom>.csv` ;
- `research-dataset-<nom>.json`.

Ils sont produits par `POST /api/analysis/admin/research/snapshots/{id}/dataset/export`, dans le dossier `app.analysis.research.export-dir` (par défaut `C:\Users\<utilisateur>\marketsim-research`).

## Lancement

```powershell
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe meta_labeling.py --data-dir C:\Users\Acer\marketsim-research --name pilote-v1
```

- **Vérification** : le script contrôle l'empreinte du jeu de données et l'ordre des dates entre les blocs. Il s'arrête si l'une des deux ne correspond pas.
- **Sorties** : elles vont dans `<data-dir>\model-<nom>\`, hors du dépôt :
  - `report.html` : rapport en français, avec tableaux, courbes et explications ;
  - `metrics.json` ;
  - `model_card.json` : empreintes, réglages, seuils, versions ;
  - `model.joblib`.

## Régimes de volatilité (`regimes.py`)

Un HMM gaussien à 3 états par instrument, sur le rendement logarithmique du jour et la volatilité sur 20 jours (prix
ajustés). Les trois états se distinguent surtout par leur **volatilité** moyenne. Les noms (haussier calme, baissier
ou neutre, agité) viennent d'une règle de nommage fixe : ce ne sont pas des prévisions de hausse ou de baisse.

- **Apprentissage** : jusqu'au 2017-12-31 ; BTC/USD, sans données avant 2019, apprend sur 2019-2020.
- **Filtre avant** codé dans le script : la probabilité d'une date n'utilise que cette date et les jours précédents
  (ni Viterbi, ni probabilités lissées).
- **Un seul cœur, fixé dans le script lui-même**, sans variable à régler à la main :
  - `regimes.py` met `OPENBLAS_NUM_THREADS`, `OMP_NUM_THREADS` et `MKL_NUM_THREADS` à 1 **avant tout import qui
    charge numpy** (hmmlearn, matplotlib, pandas…) ;
  - il ajoute `threadpool_limits(1)` (threadpoolctl) autour du calcul, car sous pytest numpy est importé avant le
    script et les variables n'ont alors plus d'effet ;
  - pourquoi : en parallèle, OpenBLAS change l'ordre des additions. Deux lancements différaient jusqu'à 7e-11 sur une
    probabilité, avec les mêmes régimes partout mais une autre empreinte du CSV. Sur un seul cœur, deux lancements
    donnent exactement le même fichier.

### Données d'entrée

`research-prices-<nom>.csv` et `research-prices-<nom>.json` : prix ajustés de l'instantané, produits par
`POST /api/analysis/admin/research/snapshots/{id}/prices/export` dans le dossier d'export. Le script vérifie leur
empreinte avant tout calcul.

### Lancement

```powershell
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe regimes.py fit --data-dir C:\Users\Acer\marketsim-research --name pilote-v1
```

```powershell
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe regimes.py report --data-dir C:\Users\Acer\marketsim-research --name pilote-v1
```

- `fit` (1 min 30 s environ) écrit, hors du dépôt :
  - `research-regimes-<nom>.csv` : probabilité de chaque régime et régime le plus probable, par instrument et par date ;
  - `research-regimes-<nom>.json` : paramètres, apprentissage, graines, vraisemblance, états, empreintes.
  - On les enregistre ensuite en base par `POST /api/analysis/admin/research/regimes`.
- `report` écrit `<data-dir>\regimes-<nom>\report.html` et `summary.json`, hors du dépôt. Pour la performance des
  stratégies par régime, exporter d'abord `research-regime-performance-<nom>.json` par
  `POST /api/analysis/admin/research/regimes/{id}/performance/export`.

## Validation glissante (`walk_forward.py`)

Évalue 12 configurations de meta-labeling sur 6 blocs de validation de 2 ans (2009-2010 … 2019-2020), 13 instruments.

- **Règle 1** : rien de 2021 ni d'après, ni pour choisir ni pour afficher. Un trade n'est gardé que s'il est fermé
  avant le 2021-01-01, et BTC/USD (actif jamais vu) est écarté. Le script s'arrête si une telle ligne entre dans le
  calcul.
- **Pli Y** (validation [Y, Y+2)) : entraînement = trades entrés ET sortis avant Y (purge exacte), et entrés avant
  les 20 dernières séances de leur instrument avant Y (marge). Tout est appris sur ces seules lignes : poids
  d'unicité (recalculés, même formule que le back), médianes et mise à l'échelle, HMM des régimes (réappris sur les
  prix d'avant Y, même procédure que `regimes.py`, jamais celui de la phase 3), modèle.
- **Seuil du pli Y** : choisi avec le modèle de la frontière Y−2, sur la fin chronologique de l'entraînement du pli
  (trades entrés dans [Y−2, Y)), jamais sur le bloc de validation. Même règle que `meta_labeling.py` : rendement
  moyen maximal, avec au moins 30 % de signaux acceptés.
- **Candidats**, fixés d'avance : variables `m3-features-v1` ou `m3-features-v2` (v1 + probabilités des 3 régimes au
  jour du signal + séances depuis le dernier changement de régime) ; régression logistique (C 0,1 ou 1), Random
  Forest (500 arbres, feuilles de 25 ou 100), HistGradientBoosting (profondeur 2 ou 4).
- **Mesures** par pli, non pondérées : AUC, Brier, part acceptée, rendement net moyen des trades acceptés, écart à
  « tout accepter ». Par configuration : moyenne et écart-type sur les 6 plis, plis gagnés, intervalle bootstrap à
  95 % (tirage par mois d'entrée, 2 000 tirages, graine 42).
- **Règle de choix**, écrite avant le calcul : meilleur écart moyen, à condition qu'il soit > 0 et que la
  configuration batte « tout accepter » dans au moins 4 plis sur 6 ; sinon « pas d'amélioration ».

### Données d'entrée

- `research-dataset-all-<nom>.csv` et `.json` : jeu **complet** (trades purgés et dans la marge compris, colonne
  `exclusion`), produit par `POST /api/analysis/admin/research/snapshots/{id}/dataset/export-all`. Le jeu de
  meta-labeling (`research-dataset-<nom>.csv`) ne suffit pas : la purge et la marge dépendent de la frontière.
- `research-prices-<nom>.csv` et `.json` (voir « Régimes de volatilité »).
- Facultatif : `research-dataset-<nom>.csv`, pour vérifier qu'à la frontière 2018-01-01 le script retrouve
  exactement les exemples d'entraînement du back.
- Facultatif : `research-regimes-<nom>.csv` et `.json` (régimes de la phase 3), lus en lecture seule pour le
  diagnostic d'occupation des états. Leur empreinte et leur instantané sont vérifiés ; la règle 1 s'applique à la
  lecture. Ils ne servent à aucun calcul.

### Lancement

```powershell
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe walk_forward.py --data-dir C:\Users\Acer\marketsim-research --name pilote-v1
```

Sorties dans `<data-dir>\walkforward-<nom>\`, hors du dépôt :
- `folds.csv` : une ligne par configuration et par pli ;
- `configurations.csv` : une ligne par configuration ;
- `description.json` : entrées et empreintes, règles, HMM de chaque frontière, résultats, versions et `pip freeze` ;
- `hmm_occupancy.csv` : part des jours où chaque état des HMM est le plus probable, par instrument, frontière et
  période (apprentissage, puis les 2 ans suivants), plus les HMM de la phase 3 ; un état sous 2 % est signalé ;
- `report.html`.

**Diagnostics ajoutés après les résultats** (section du rapport et clé `diagnosticsAddedAfterResults` de la
description), pour l'affichage seulement : configuration retenue contre « stratégie seule » (IC apparié, mêmes
tirages), le même modèle avec l'autre version des variables, parts acceptées sur la fenêtre de choix et en
validation, occupation des états des HMM. Ils ne changent ni les règles, ni les calculs, ni `folds.csv`, ni
`configurations.csv`.

Un seul cœur, comme `regimes.py`. Lancer sans `-I` : le script importe `meta_labeling.py` et `regimes.py` depuis son
dossier.

## Tests

```powershell
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe -m pytest tests -q -p no:cacheprovider
```

Données synthétiques seulement : aucune donnée réelle dans le dépôt. Les tests de `walk_forward.py` font leurs
lancements complets sur 3 plis et avec des modèles réduits (environ 2 min pour les 35 tests).
