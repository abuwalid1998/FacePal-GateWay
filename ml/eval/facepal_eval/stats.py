"""Confidence bounds for rates measured on a finite test set.

One-sided bounds decide the gates: a false match rate passes only if its upper bound is under the
target, a success rate only if its lower bound is over it. With no failures the exact binomial
bound is used (1 - alpha^(1/n), about 3/n at 95%); otherwise the Wilson score bound.
"""
from __future__ import annotations

import math
from statistics import NormalDist


def _z(confidence: float) -> float:
    return NormalDist().inv_cdf(confidence)


def _wilson(k: int, n: int, z: float) -> tuple[float, float]:
    p = k / n
    denom = 1 + z * z / n
    centre = (p + z * z / (2 * n)) / denom
    margin = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / denom
    return max(0.0, centre - margin), min(1.0, centre + margin)


def wilson(k: int, n: int, confidence: float = 0.95) -> tuple[float, float]:
    """Two-sided Wilson interval, for reporting."""
    if n == 0:
        return 0.0, 1.0
    return _wilson(k, n, _z(1 - (1 - confidence) / 2))


def upper_bound(k: int, n: int, confidence: float = 0.95) -> float:
    """One-sided upper bound of an error rate with k errors in n trials."""
    if n == 0:
        return 1.0
    if k == 0:
        return 1 - (1 - confidence) ** (1 / n)
    return _wilson(k, n, _z(confidence))[1]


def lower_bound(k: int, n: int, confidence: float = 0.95) -> float:
    """One-sided lower bound of a success rate with k successes in n trials."""
    if n == 0:
        return 0.0
    if k == n:
        return (1 - confidence) ** (1 / n)
    return _wilson(k, n, _z(confidence))[0]


def trials_needed(rate: float, confidence: float = 0.95) -> int:
    """Error-free trials needed before the upper bound reaches `rate`."""
    return math.ceil(math.log(1 - confidence) / math.log(1 - rate))


def percentile(values: list[float], p: float) -> float:
    """Linear interpolation between closest ranks (the common default)."""
    if not values:
        return math.nan
    ordered = sorted(values)
    pos = p / 100 * (len(ordered) - 1)
    low = math.floor(pos)
    high = min(low + 1, len(ordered) - 1)
    return ordered[low] + (ordered[high] - ordered[low]) * (pos - low)


def median(values: list[float]) -> float:
    return percentile(values, 50)
