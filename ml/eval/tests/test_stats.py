import math

import pytest

from facepal_eval import stats


def test_zero_errors_use_the_exact_one_sided_bound():
    # With no errors in n trials the 95% upper bound is 1 - 0.05^(1/n), about 3/n.
    assert stats.upper_bound(0, 300_000) == pytest.approx(1 - 0.05 ** (1 / 300_000))
    assert stats.upper_bound(0, 300_000) < 1e-5
    assert stats.upper_bound(0, 290_000) > 1e-5


def test_impostor_comparisons_needed_for_one_in_100000():
    n = stats.trials_needed(1e-5)
    assert 299_000 < n < 300_000
    assert stats.upper_bound(0, n) <= 1e-5
    assert stats.upper_bound(0, n - 1) > 1e-5


def test_wilson_interval_brackets_the_estimate():
    low, high = stats.wilson(97, 100)
    assert low < 0.97 < high
    assert low == pytest.approx(0.9155, abs=1e-3)
    assert stats.wilson(0, 0) == (0.0, 1.0)


def test_lower_bound_of_all_successes_is_exact():
    assert stats.lower_bound(1000, 1000) == pytest.approx(0.05 ** (1 / 1000))


def test_median_and_percentile():
    assert stats.median([3, 1, 2]) == 2
    assert stats.median([4, 1, 2, 3]) == 2.5
    assert stats.percentile(list(range(1, 101)), 95) == pytest.approx(95.05)
    assert math.isnan(stats.median([]))
