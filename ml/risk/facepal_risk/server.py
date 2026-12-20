"""The risk model server: the Open Inference Protocol (KServe V2) over HTTP (stage S.3).

KServe runs it as a custom predictor container, one InferenceService per model version, so the
risk engine talks to the live, canary and shadow versions the same way. It answers:

    GET  /v2/health/live, /v2/health/ready
    GET  /v2/models/<name>             metadata, including the feature set it was trained on
                                       and, for a canary, the share it takes (traffic_percent)
    GET  /v2/models/<name>/ready
    POST /v2/models/<name>/infer       input "features" [n, 15] -> outputs "probability" [n]
                                       and "contributions" [n, 16] (SHAP, log-odds; last is the bias)

It logs no inputs: the features are about customers' behaviour. In the cluster it binds the pod's
loopback and the workload proxy in front of it answers the risk engine over mutual TLS (ADR-0054).
"""

from __future__ import annotations

import json
import math
import re
import sys
import time
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import lightgbm as lgb
import numpy as np

from .features import FEATURE_SET, NAMES

MAX_ROWS = 64
MAX_BODY = 1 << 20


class ModelError(ValueError):
    pass


class RiskModel:
    def __init__(self, model_dir: Path, traffic_percent: int | None = None) -> None:
        if traffic_percent is not None and not (isinstance(traffic_percent, int) and 1 <= traffic_percent <= 100):
            raise ModelError("traffic_percent must be 1 to 100")
        self.traffic_percent = traffic_percent
        meta = json.loads((Path(model_dir) / "metadata.json").read_text(encoding="utf-8"))
        if meta["feature_set"] != FEATURE_SET or meta["features"] != NAMES:
            raise ModelError(f"model was trained on {meta['feature_set']}, this server computes {FEATURE_SET}")
        self.name: str = meta["model_name"]
        self.version: str = meta["version"]
        self.meta = meta
        self.booster = lgb.Booster(model_file=str(Path(model_dir) / "model.txt"))
        if self.booster.num_feature() != len(NAMES):
            raise ModelError("model.txt has the wrong number of features")

    def predict(self, x: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        if x.ndim != 2 or x.shape[1] != len(NAMES):
            raise ModelError(f"features must be [n, {len(NAMES)}]")
        if not 1 <= x.shape[0] <= MAX_ROWS:
            raise ModelError(f"1 to {MAX_ROWS} rows per request")
        if not np.isfinite(x).all():
            raise ModelError("features must be finite; unknown is -1")
        return self.booster.predict(x), self.booster.predict(x, pred_contrib=True)

    def metadata(self) -> dict:
        parameters: dict = {"feature_set": FEATURE_SET, "features": NAMES}
        if self.traffic_percent is not None:
            # A canary: the share of payments the risk engine sends it (ADR-0054).
            parameters["traffic_percent"] = self.traffic_percent
        return {
            "name": self.name,
            "versions": [self.version],
            "platform": "lightgbm",
            "inputs": [{"name": "features", "datatype": "FP64", "shape": [-1, len(NAMES)]}],
            "outputs": [
                {"name": "probability", "datatype": "FP64", "shape": [-1]},
                {"name": "contributions", "datatype": "FP64", "shape": [-1, len(NAMES) + 1]},
            ],
            "parameters": parameters,
        }

    def infer(self, body: dict) -> dict:
        inputs = body.get("inputs")
        if not isinstance(inputs, list) or len(inputs) != 1 or inputs[0].get("name") != "features":
            raise ModelError('exactly one input, named "features"')
        tensor = inputs[0]
        if tensor.get("datatype") not in ("FP32", "FP64"):
            raise ModelError("datatype must be FP32 or FP64")
        shape = tensor.get("shape")
        if not (isinstance(shape, list) and len(shape) == 2 and all(isinstance(d, int) for d in shape)):
            raise ModelError("shape must be [n, features]")
        try:
            x = np.asarray(tensor.get("data"), dtype=np.float64).reshape(shape)
        except (TypeError, ValueError) as e:
            raise ModelError("data does not match shape") from e
        p, c = self.predict(x)
        out = {
            "model_name": self.name,
            "model_version": self.version,
            "outputs": [
                {"name": "probability", "datatype": "FP64", "shape": [len(p)], "data": p.tolist()},
                {"name": "contributions", "datatype": "FP64", "shape": list(c.shape), "data": c.ravel().tolist()},
            ],
        }
        if isinstance(body.get("id"), str):
            out["id"] = body["id"][:128]
        return out


def handler_for(model: RiskModel) -> type[BaseHTTPRequestHandler]:
    base = f"/v2/models/{model.name}"
    infer_path = re.compile(rf"^{re.escape(base)}(/versions/{re.escape(model.version)})?/infer$")

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        server_version = "facepal-risk-model"

        def version_string(self) -> str:  # no Python version in the Server header (ASVS 14.3.3)
            return self.server_version

        # Headers and body leave as one segment, without waiting for Nagle and delayed ACKs
        # (otherwise a kept-alive call costs about 40 ms).
        disable_nagle_algorithm = True
        wbufsize = -1

        def log_message(self, fmt: str, *args) -> None:  # method, path, status only; never bodies
            sys.stderr.write(json.dumps({"path": self.path.split("?")[0], "status": args[1] if len(args) > 1 else None}) + "\n")

        def _send(self, status: int, body: dict) -> None:
            data = json.dumps(body).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            self.wfile.flush()

        def do_GET(self) -> None:  # noqa: N802
            path = self.path.split("?")[0]
            if path == "/v2/health/live":
                self._send(200, {"live": True})
            elif path in ("/v2/health/ready", f"{base}/ready"):
                self._send(200, {"name": model.name, "ready": True} if path != "/v2/health/ready" else {"ready": True})
            elif path in (base, f"{base}/versions/{model.version}"):
                self._send(200, model.metadata())
            else:
                self._send(404, {"error": "no such model or path"})

        def do_POST(self) -> None:  # noqa: N802
            path = self.path.split("?")[0]
            if not infer_path.match(path):
                self._send(404, {"error": "no such model or path"})
                return
            length = int(self.headers.get("Content-Length") or 0)
            if not 0 < length <= MAX_BODY:
                self._send(413 if length > MAX_BODY else 400, {"error": "body size"})
                return
            try:
                body = json.loads(self.rfile.read(length))
                if not isinstance(body, dict):
                    raise ModelError("body must be an object")
                self._send(200, model.infer(body))
            except (ModelError, json.JSONDecodeError) as e:
                self._send(HTTPStatus.BAD_REQUEST, {"error": str(e)})

    return Handler


def serve(model_dir: Path, host: str = "127.0.0.1", port: int = 8080,
          traffic_percent: int | None = None) -> ThreadingHTTPServer:
    model = RiskModel(model_dir, traffic_percent)
    server = ThreadingHTTPServer((host, port), handler_for(model))
    server.daemon_threads = True
    return server


def main(model_dir: str, port: int, host: str = "127.0.0.1", traffic_percent: int | None = None) -> None:
    server = serve(Path(model_dir), host=host, port=port, traffic_percent=traffic_percent)
    sys.stderr.write(json.dumps({"msg": "serving", "port": server.server_address[1], "t": math.floor(time.time())}) + "\n")
    server.serve_forever()
