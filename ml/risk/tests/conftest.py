from pathlib import Path

import pytest

from facepal_risk.synthetic import Params
from facepal_risk.train import train

SMALL = Params(seed=3, days=40, customers=900, merchants=150, takeovers=320)


@pytest.fixture(scope="session")
def model_dir(tmp_path_factory) -> Path:
    out = tmp_path_factory.mktemp("model")
    train(out, SMALL, version="lgbm-test")
    return out
