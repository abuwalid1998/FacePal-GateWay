"""Stage Z.2: the pilot summary's reports are fetched, not exported by hand (ADR-0087)."""
import json
import re
import sys
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import pytest
import yaml

ROOT = Path(__file__).resolve().parents[2]
sys.path[:0] = [str(ROOT / "ops/pilot"), str(Path(__file__).parent)]
import fetch_reports as fr
import pilot_summary as ps
from test_pilot_summary import COLUMNS, DAY, SINCE, healthy

SECRET = "made-for-this-test"


@pytest.fixture
def edge(tmp_path):
    """A token endpoint and gateway-v1 that answers as the summary's own test data does."""
    seen, answers = [], {}

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def reply(self, status, body, **headers):
            self.send_response(status)
            for k, v in headers.items():
                self.send_header(k, v)
            self.end_headers()
            self.wfile.write(json.dumps(body).encode())

        def do_POST(self):
            form = parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode())
            ok = form == {"grant_type": ["client_credentials"], "client_id": ["sbka-pilot-reports"], "client_secret": [SECRET]}
            self.reply(200, {"access_token": "t0"}) if ok else self.reply(401, {"error": f"bad secret {form}"})

        def do_GET(self):
            u = urlsplit(self.path)
            q = {k: v[0] for k, v in parse_qs(u.query).items()}
            seen.append((u.path, q))
            assert self.headers["Authorization"] == "Bearer t0"
            if u.path in answers:
                return self.reply(*answers[u.path][:2], **answers[u.path][2])
            if u.path == "/v1/sdk/settings":
                return self.reply(200, {"version": 0})
            rid = u.path.rsplit("/", 1)[1]
            self.reply(200, {"report_id": rid, **q, "generated_at": f"{DAY}T23:00:00Z", "columns": COLUMNS[rid], "rows": healthy()[rid]})

    server = HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_port}"
    tenant = yaml.safe_load((ROOT / "tenants/sbka.yaml").read_text())
    tenant["operations"] = {"reports_client_id": "sbka-pilot-reports"}
    tenant["sdk"].update(rollout_percent=1, cohorts=["staff"])
    (tmp_path / "tenants").mkdir()
    (tmp_path / "tenants/sbka.yaml").write_text(yaml.safe_dump(tenant))
    (tmp_path / "cohorts.yaml").write_text(yaml.safe_dump({"banks": {"sbka": {"step": 1, "since": SINCE}}}))
    (tmp_path / "secret").write_text(SECRET + "\n")

    def run(**change):
        a = {"bank": "sbka", "day": DAY, "out": tmp_path / "out", "gateway": base, "token-url": f"{base}/token",
             "secret-file": tmp_path / "secret", "tenants": tmp_path / "tenants", "cohorts": tmp_path / "cohorts.yaml", **change}
        return fr.main([x for k, v in a.items() for x in (f"--{k}", str(v))])

    yield type("Edge", (), {"run": staticmethod(run), "seen": seen, "answers": answers, "tmp": tmp_path})
    server.shutdown()


def test_Z2_the_fetched_folder_is_what_the_summary_reads(edge):
    assert edge.run() == 0
    out = edge.tmp / "out"
    assert {("/v1/reports/RP-01", DAY), ("/v1/reports/RP-01", SINCE)} <= {(p, q.get("from")) for p, q in edge.seen}
    assert len(edge.seen) == 2 * len(ps.REPORTS) + 1
    assert ps.main(["--bank", "sbka", "--day", DAY, "--reports", str(out), "--out", str(out), "--tenants", str(edge.tmp / "tenants"),
                    "--cohorts", str(edge.tmp / "cohorts.yaml"), "--rollout", str(out / "rollout.json")]) == 0
    assert (out / f"sbka-{DAY}.md").exists()


@pytest.mark.parametrize("answer", [(503, {"code": "GATEWAY_UNAVAILABLE"}, {}), (302, {}, {"Location": "http://127.0.0.1:1/"})])
def test_Z2_one_failed_report_writes_nothing(edge, capsys, answer):
    edge.answers["/v1/reports/RP-30"] = answer
    assert edge.run() == 2
    assert not (edge.tmp / "out").exists()
    assert str(answer[0]) in capsys.readouterr().err


def test_Z2_the_secret_and_the_token_are_never_printed(edge, capsys):
    (edge.tmp / "secret").write_text("wrong-" + SECRET)
    assert edge.run() == 2
    printed = "".join(capsys.readouterr())
    assert "401" in printed and SECRET not in printed


def test_Z2_no_client_plain_http_or_a_day_before_the_step_is_refused(edge, capsys):
    assert edge.run(gateway="http://gateway.example") == 2
    assert edge.run(day="2027-02-01") == 2
    assert edge.run(tenants=ROOT / "tenants") == 2, "no bank has agreed yet"
    assert "the bank must agree" in capsys.readouterr().err


def test_Z2_the_gateway_lets_the_client_read_exactly_what_the_summary_needs():
    go = (ROOT / "services/gateway-api/gateway.go").read_text()
    allowed = re.search(r"var pilotReads = map\[string\]string\{(.*?)\n\}", go, re.S).group(1)
    assert set(re.findall(r'"(/v1/[^"]+)":', allowed)) == {f"/v1/reports/{r}" for r in ps.REPORTS} | {"/v1/sdk/settings"}
