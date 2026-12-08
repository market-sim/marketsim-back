# Module 3 — scripts hors ligne : meta-labeling et régimes de volatilité

Deux scripts, lancés à la main, jamais branchés à l'application :
- `meta_labeling.py` : modèle de meta-labeling (ci-dessous) ;
- `regimes.py` : régimes de volatilité par un HMM (section « Régimes de volatilité »).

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

## Tests

```powershell
C:\Users\Acer\marketsim-research\.venv-m3\Scripts\python.exe -m pytest tests -q -p no:cacheprovider
```

Données synthétiques seulement : aucune donnée réelle dans le dépôt.
