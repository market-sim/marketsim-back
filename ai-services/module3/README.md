# Module 3 — modèle de meta-labeling (hors ligne)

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
