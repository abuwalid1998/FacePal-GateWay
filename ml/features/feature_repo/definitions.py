"""Feast definitions for risk-features/1 (ml/features/features.yaml).

Two kinds of feature live here:

- merchant_daily_stats: batch features computed once a day from confirmed fraud labels and
  materialised into Redis, where the risk engine reads them through the Feast feature server.
- payment_decisions: the realtime features exactly as the risk engine computed them at decision
  time, logged to Iceberg. They are offline only. Training joins them to fraud labels point in
  time, so the model learns from what serving saw ("log and wait").

The offline source is the Iceberg table in production (FEAST_OFFLINE=spark, the default) and a
Parquet file in tests (FEAST_OFFLINE=file).
"""

import os
from datetime import timedelta

from feast import Entity, FeatureService, FeatureView, Field, FileSource
from feast.types import Float64, String
from feast.value_type import ValueType

OFFLINE = os.environ.get("FEAST_OFFLINE", "spark")


def _source(name: str, table: str, file_env: str):
    if OFFLINE == "file":
        return FileSource(name=name, path=os.environ[file_env], timestamp_field="event_timestamp")
    from feast.infra.offline_stores.contrib.spark_offline_store.spark_source import SparkSource

    return SparkSource(name=name, table=table, timestamp_field="event_timestamp")


merchant = Entity(name="merchant", join_keys=["merchant_id"], value_type=ValueType.STRING,
                  description="A merchant that receives FacePal payments.")
payment = Entity(name="payment", join_keys=["payment_id"], value_type=ValueType.STRING,
                 description="One scored payment (pay_ ID).")

merchant_daily_stats = FeatureView(
    name="merchant_daily_stats",
    entities=[merchant],
    ttl=timedelta(days=2),  # a missed daily run shows as unknown (-1), never as stale data
    schema=[
        Field(name="merchant_fraud_rate_30d", dtype=Float64,
              description="Share of the merchant's payments in 30 days confirmed as fraud."),
        Field(name="merchant_age_days", dtype=Float64,
              description="Days since the merchant's first FacePal payment, capped at 365."),
    ],
    source=_source("merchant_daily_stats", "facepal.risk.merchant_daily_stats", "FEAST_MERCHANT_STATS"),
    online=True,
    tags={"stage": "S.1", "owner": "fraud-ml"},
)

_REALTIME = [
    "amount_log10", "amount_vs_median_30d", "fpid_history_30d", "device_age_hours", "payee_new",
    "fpid_payments_10m", "fpid_payments_24h", "fpid_amount_24h_log10", "device_failed_checks_1h",
    "night", "channel_online", "match_margin", "deepfake_score",
]

payment_decisions = FeatureView(
    name="payment_decisions",
    entities=[payment],
    ttl=timedelta(days=400),
    schema=[Field(name=n, dtype=Float64) for n in _REALTIME]
    + [Field(name="model_version", dtype=String), Field(name="tenant_id", dtype=String)],
    source=_source("payment_decisions", "facepal.risk.payment_decisions", "FEAST_PAYMENT_DECISIONS"),
    online=False,
    tags={"stage": "S.1", "owner": "fraud-ml"},
)

risk_model_v1 = FeatureService(
    name="risk_model_v1",
    features=[merchant_daily_stats],
    description="What the risk engine reads online for risk-features/1.",
)
