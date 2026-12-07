# SPDX-License-Identifier: Apache-2.0
"""Is a before/after change real or noise? Welch's t-test on the logarithms of the measured wall
times: it compares the ratio after/before, does not assume equal variances, and works with the
few repetitions a profile has (3 or more each side). Standard library only."""
from __future__ import annotations

import math


def _betacf(a: float, b: float, x: float) -> float:
    """Continued fraction of the incomplete beta function (Numerical Recipes, Lentz's method)."""
    tiny = 1e-300
    qab, qap, qam = a + b, a + 1.0, a - 1.0
    c, d = 1.0, 1.0 - qab * x / qap
    d = 1.0 / (d if abs(d) > tiny else tiny)
    h = d
    for m in range(1, 300):
        m2 = 2 * m
        aa = m * (b - m) * x / ((qam + m2) * (a + m2))
        d = 1.0 + aa * d
        d = 1.0 / (d if abs(d) > tiny else tiny)
        c = 1.0 + aa / c
        c = c if abs(c) > tiny else tiny
        h *= d * c
        aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
        d = 1.0 + aa * d
        d = 1.0 / (d if abs(d) > tiny else tiny)
        c = 1.0 + aa / c
        c = c if abs(c) > tiny else tiny
        delta = d * c
        h *= delta
        if abs(delta - 1.0) < 1e-12:
            break
    return h


def betainc(a: float, b: float, x: float) -> float:
    """Regularized incomplete beta function I_x(a, b)."""
    if x <= 0:
        return 0.0
    if x >= 1:
        return 1.0
    front = math.exp(math.lgamma(a + b) - math.lgamma(a) - math.lgamma(b) + a * math.log(x) + b * math.log1p(-x))
    if x < (a + 1) / (a + b + 2):
        return front * _betacf(a, b, x) / a
    return 1.0 - front * _betacf(b, a, 1.0 - x) / b


def t_cdf(t: float, df: float) -> float:
    """Cumulative distribution of Student's t."""
    tail = 0.5 * betainc(df / 2.0, 0.5, df / (df + t * t))
    return 1.0 - tail if t >= 0 else tail


def t_quantile(p: float, df: float) -> float:
    lo, hi = -1e3, 1e3
    for _ in range(200):
        mid = (lo + hi) / 2
        if t_cdf(mid, df) < p:
            lo = mid
        else:
            hi = mid
    return (lo + hi) / 2


def welch(before: list[float], after: list[float]) -> dict | None:
    """Welch's t-test of mean(after) - mean(before): {t, df, p_value, difference, ci95}; None with
    fewer than 2 values on a side."""
    a, b = [float(x) for x in before], [float(x) for x in after]
    if len(a) < 2 or len(b) < 2:
        return None
    ma, mb = sum(a) / len(a), sum(b) / len(b)
    va = sum((x - ma) ** 2 for x in a) / (len(a) - 1)
    vb = sum((x - mb) ** 2 for x in b) / (len(b) - 1)
    sa, sb = va / len(a), vb / len(b)
    se2 = sa + sb
    diff = mb - ma
    if se2 == 0:
        return {"t": math.inf if diff else 0.0, "df": float(len(a) + len(b) - 2),
                "p_value": 0.0 if diff else 1.0, "difference": diff, "ci95": [diff, diff]}
    se = math.sqrt(se2)
    df = se2 ** 2 / ((sa ** 2 / (len(a) - 1) if len(a) > 1 else 0) + (sb ** 2 / (len(b) - 1) if len(b) > 1 else 0))
    t = diff / se
    p = 2 * (1 - t_cdf(abs(t), df))
    q = t_quantile(0.975, df)
    return {"t": t, "df": df, "p_value": max(0.0, min(1.0, p)), "difference": diff,
            "ci95": [diff - q * se, diff + q * se]}


def compare_times(before: list[float], after: list[float], min_change: float = 0.03, alpha: float = 0.05) -> dict:
    """Wall times before and after: the ratio after/before with its 95% interval, the p-value, and
    whether the change is real (p < alpha) and large enough to matter (at least ``min_change``)."""
    b = [x for x in before if x and x > 0]
    a = [x for x in after if x and x > 0]
    out: dict = {"n": [len(b), len(a)]}
    test = welch([math.log(x) for x in b], [math.log(x) for x in a])
    if test is None:
        out.update(method="none", significant=None,
                   note="Needs 2 or more measured launches on each side (repeat >= 3 recommended).")
        return out
    ratio = math.exp(test["difference"])
    lo, hi = (math.exp(x) for x in test["ci95"])
    out.update(method="welch-t on log wall times", ratio=round(ratio, 4), ci95=[round(lo, 4), round(hi, 4)],
               p_value=round(test["p_value"], 4),
               significant=bool(test["p_value"] < alpha and abs(ratio - 1) >= min_change))
    if min(len(b), len(a)) < 3:
        out["note"] = "Few launches: use repeat >= 3 for a reliable answer."
    return out
