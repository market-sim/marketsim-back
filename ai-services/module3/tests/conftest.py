"""Rend le script meta_labeling.py importable par les tests, et fournit le jeu synthetique."""
import shutil
import sys
from pathlib import Path

import pytest

MODULE_DIR = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(MODULE_DIR))

DATA_DIR = Path(__file__).resolve().parent / "data"
NAME = "synthetic"


@pytest.fixture
def data_dir(tmp_path):
    """Copie du jeu synthetique dans un dossier temporaire (les tests peuvent la modifier)."""
    for f in DATA_DIR.iterdir():
        shutil.copy(f, tmp_path / f.name)
    return tmp_path
