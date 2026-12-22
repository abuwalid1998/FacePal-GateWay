"""The database, Kafka and Redis every service needs (ADR-0084, ADR-0085)."""
import re
import shutil
import subprocess
from pathlib import Path

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "platform/data"
KAFKA = yaml.safe_load((DATA / "kafka/values.yaml").read_text())


def docs(path):
    return [d for d in yaml.safe_load_all(path.read_text()) if d]


def outbox_services():
    found = {}
    for f in ROOT.glob("services/*/deploy/values.yaml"):
        outbox = yaml.safe_load(f.read_text()).get("outbox") or {}
        if outbox.get("enabled"):
            found[f.parts[-3]] = outbox["database"]
    return found


def test_B1_every_service_with_an_outbox_has_one_connector_and_no_other_does():
    assert KAFKA["outbox"] == outbox_services()


@pytest.mark.parametrize("service", sorted(outbox_services()))
def test_B1_a_service_with_an_outbox_makes_its_own_publication(service):
    folders = [ROOT / f"services/{service}/src/main/resources/db/migration", ROOT / f"services/{service}/migrations"]
    sql = "\n".join(p.read_text() for d in folders if d.is_dir() for p in d.glob("*.sql"))
    assert "CREATE PUBLICATION facepal_outbox" in sql
    assert "_cdc" in sql, "the connector's login needs to read the outbox"


@pytest.mark.skipif(not shutil.which("helm"), reason="needs helm")
def test_B1_each_connector_has_its_own_slot_and_may_not_make_a_publication():
    out = subprocess.run(["helm", "template", "facepal-kafka", str(DATA / "kafka"), "-n", "kafka"],
                         capture_output=True, text=True, check=True).stdout
    connectors = [d for d in yaml.safe_load_all(out) if d and d["kind"] == "KafkaConnector"]
    config = [c["spec"]["config"] for c in connectors]
    assert len({c["slot.name"] for c in config}) == len(config) == len(KAFKA["outbox"])
    assert {c["publication.name"] for c in config} == {"facepal_outbox"}
    assert {c["publication.autocreate.mode"] for c in config} == {"disabled"}


def test_B1_every_event_family_has_a_topic_in_the_cluster_and_locally():
    families = {p.stem for p in (ROOT / "contracts/events").glob("*.avsc")} - {"risk_decision_log"}
    local = re.search(r"for family in (.*?); do", (ROOT / "platform/local/kafka-topics.sh").read_text()).group(1)
    assert set(KAFKA["topics"]) == set(local.split()) == families


def test_B1_events_stay_in_kafka_as_long_as_the_outbox_keeps_them():
    kotlin = (ROOT / "libs/service-kit-data/src/main/kotlin/example/facepal/data/Housekeeping.kt").read_text()
    days = int(re.search(r"Duration\.ofDays\((\d+)\)", kotlin).group(1))
    assert days == 7
    assert KAFKA["retentionHours"] >= days * 24


def test_B1_the_database_uses_its_own_ca_a_password_and_no_public_address():
    db = yaml.safe_load((DATA / "apps/values/yugabytedb.yaml").read_text())
    assert db["tls"]["certManager"] == {"enabled": True, "bootstrapSelfsigned": True}
    assert db["tls"]["enabled"] and db["tls"]["nodeToNode"] and db["tls"]["clientToServer"]
    assert db["tls"]["insecure"] is False
    assert db["gflags"]["tserver"]["ysql_enable_auth"] == "true"
    assert db["enableLoadBalancer"] is False and db["serviceEndpoints"] == []
    assert db["replicas"]["tserver"] == db["replicas"]["totalMasters"] == 3


def test_B1_services_find_the_database_kafka_and_redis_where_they_look():
    named = {(d["metadata"]["namespace"], d["metadata"]["name"], p["port"])
             for d in docs(DATA / "yugabytedb/service.yaml") for p in d["spec"]["ports"]}
    # The operator names Sentinel's Service after the resource.
    sentinel = next(d for d in docs(DATA / "redis/redis.yaml") if d["kind"] == "RedisSentinel")
    named.add(("data", sentinel["metadata"]["name"] + "-sentinel", 26379))
    named.add(("kafka", "facepal-kafka-bootstrap", 9092))   # Strimzi names it after the cluster `facepal`
    text = "\n".join(p.read_text() for p in ROOT.glob("services/*/deploy*/values.yaml"))
    wanted = {(ns, host, int(port)) for host, ns, port in re.findall(r"\b([a-z-]+)\.(data|kafka):(\d+)", text)
              if host != "trino"}   # the lakehouse's (ADR-0038)
    masters = set(re.findall(r"SPRING_DATA_REDIS_SENTINEL_MASTER: (\S+)", text))
    assert masters == {sentinel["spec"]["redisSentinelConfig"]["masterGroupName"]}
    assert len(wanted) >= 3
    assert wanted <= named, wanted - named


def test_B1_every_data_add_on_comes_from_an_allowed_repository_at_a_pinned_version():
    allowed = (ROOT / "platform/bootstrap/projects.yaml").read_text()
    apps = [yaml.safe_load(p.read_text())["addon"] for p in (DATA / "apps").glob("*.yaml")]
    assert {a["name"] for a in apps} == {"strimzi", "yugabytedb", "redis-operator"}
    for app in apps:
        assert app["repoURL"] in allowed
        assert re.fullmatch(r"\d+\.\d+\.\d+", app["version"])
        assert (ROOT / app["manifests"]).is_dir()
        assert (DATA / f"apps/values/{app['name']}.yaml").is_file()


def test_B1_production_has_one_cell_per_cluster_while_cells_share_the_data_services():
    """The design gives every cell its own database, Kafka and Redis; today a cluster has one of
    each (ADR-0085). A second production cell there would share its failures, so split them first."""
    clusters = [yaml.safe_load(p.read_text())["cluster"] for p in (ROOT / "platform/cells").glob("*.yaml")]
    production = [c for c in clusters if c.startswith("production")]
    assert len(production) == len(set(production))
