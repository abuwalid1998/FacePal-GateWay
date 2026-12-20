"""The Windows admin and test scripts (scripts/windows, ADR-0064), driven through PowerShell.

Stage B's goal is that every engineer runs the same tools with one command; these scripts are that
command on Windows. They are checked here with PowerShell 7 on any platform: PWSH names the
program (default: pwsh on PATH), and PSSA_MODULE the PSScriptAnalyzer module (default: an
installed one). Without PowerShell the tests are skipped; without PSScriptAnalyzer only that one.
"""

import json
import os
import re
import shutil
import socket
import stat
import subprocess
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[2]
WIN = ROOT / "scripts" / "windows"
PWSH = os.environ.get("PWSH") or shutil.which("pwsh")
ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]")

pytestmark = pytest.mark.skipif(not PWSH, reason="PowerShell (pwsh) not installed; set PWSH to its path")


def pwsh(*args, cwd=ROOT, timeout=300):
    """Runs pwsh; returns (exit code, output without colour codes)."""
    env = dict(os.environ, NO_COLOR="1", FACEPAL_NO_PAUSE="1")
    if Path(PWSH).stem.lower() == "powershell":
        # Started from PowerShell 7 (a CI step), Windows PowerShell inherits 7's module path and
        # loads the wrong modules; a launcher started from cmd or Explorer has its own.
        env.pop("PSModulePath", None)
    p = subprocess.run([PWSH, "-NoLogo", "-NoProfile", "-NonInteractive", *args], cwd=cwd, env=env,
                       capture_output=True, text=True, timeout=timeout)
    return p.returncode, ANSI.sub("", p.stdout + p.stderr)


def module_json(expression, root=ROOT):
    """Evaluates a PowerShell expression with FacePal.psm1 loaded; returns its JSON result."""
    module = root / "scripts" / "windows" / "FacePal.psm1"
    # Write-Host lines share the output: the JSON follows a marker.
    code, out = pwsh("-Command", f"Import-Module '{module}' -Force; "
                     f"Write-Output ('@@json@@' + (ConvertTo-Json -Depth 8 -InputObject ({expression})))")
    assert code == 0 and "@@json@@" in out, out
    return json.loads(out.split("@@json@@", 1)[1])


def script(name, *args, root=ROOT):
    return pwsh("-File", str(root / "scripts" / "windows" / name), *args)


def code_files():
    return sorted(p for p in WIN.rglob("*") if p.suffix in {".ps1", ".psm1", ".psd1", ".bat"})


def catalogue():
    return module_json("Get-FacePalServerCatalogue")


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


# ---- every file ---------------------------------------------------------------------------------

def test_B1_every_script_parses_in_powershell():
    files = [p for p in code_files() if p.suffix != ".bat"]
    paths = ",".join(f"'{p}'" for p in files)
    code, out = pwsh("-Command", f"""
        $bad = 0
        foreach ($f in @({paths})) {{
            $t = $null; $e = $null
            [System.Management.Automation.Language.Parser]::ParseFile($f, [ref]$t, [ref]$e) | Out-Null
            foreach ($x in $e) {{ Write-Output ("{{0}}:{{1}} {{2}}" -f $f, $x.Extent.StartLineNumber, $x.Message); $bad++ }}
        }}
        exit $bad""")
    assert code == 0, out
    assert len(files) >= 30


def test_B1_every_script_is_plain_ascii_for_windows_powershell():
    # Windows PowerShell 5.1 reads a file without a byte order mark as the ANSI code page.
    for p in code_files():
        data = p.read_bytes()
        assert all(b < 128 for b in data), f"{p.relative_to(ROOT)} is not plain ASCII"


def test_B1_no_powershell_7_only_syntax():
    # 5.1 has no ?? ?. && || or ternary: the token kinds PowerShell 7 added for them.
    files = ",".join(f"'{p}'" for p in code_files() if p.suffix != ".bat")
    code, out = pwsh("-Command", f"""
        $kinds = @('QuestionQuestion', 'QuestionQuestionEquals', 'QuestionDot', 'QuestionLBracket', 'AndAnd', 'OrOr', 'QuestionMark')
        $bad = 0
        foreach ($f in @({files})) {{
            $t = $null; $e = $null
            [System.Management.Automation.Language.Parser]::ParseFile($f, [ref]$t, [ref]$e) | Out-Null
            foreach ($x in $t) {{ if ($kinds -contains [string]$x.Kind) {{ Write-Output ("{{0}}:{{1}} {{2}}" -f $f, $x.Extent.StartLineNumber, $x.Text); $bad++ }} }}
        }}
        exit $bad""")
    assert code == 0, out


def test_B1_PSScriptAnalyzer_finds_nothing():
    module = os.environ.get("PSSA_MODULE")
    if not module:
        code, out = pwsh("-Command", "(Get-Module -ListAvailable PSScriptAnalyzer | Select-Object -First 1).Path")
        module = out.strip()
    if not module:
        pytest.skip("PSScriptAnalyzer not installed; set PSSA_MODULE to its .psd1")
    code, out = pwsh("-Command", f"""
        Import-Module '{module}'
        $r = @(Invoke-ScriptAnalyzer -Path '{WIN}' -Recurse -Settings '{WIN / "PSScriptAnalyzerSettings.psd1"}')
        $r | ForEach-Object {{ Write-Output ("{{0}}:{{1}} {{2}} {{3}}" -f $_.ScriptName, $_.Line, $_.RuleName, $_.Message) }}
        exit $r.Count""")
    assert code == 0, out


# ---- launchers ----------------------------------------------------------------------------------

def test_B1_every_script_has_a_launcher_that_matches_it():
    code, out = script("update-launchers.ps1", "-Check")
    assert code == 0, out
    for ps1 in WIN.rglob("*.ps1"):
        bat = ps1.with_suffix(".bat")
        assert bat.exists(), bat
        data = bat.read_bytes()
        assert b"\r\n" in data and b"\n" not in data.replace(b"\r\n", b""), f"{bat.name}: cmd needs CRLF line ends"


def test_B1_a_launcher_passes_arguments_keeps_the_exit_code_and_pauses_only_when_double_clicked():
    text = (WIN / "test.bat").read_text(encoding="utf-8")
    assert '-ExecutionPolicy Bypass -File "%~dp0test.ps1" %*' in text
    assert "where pwsh >nul 2>nul || set \"FACEPAL_PS=powershell\"" in text
    assert "exit /b %FACEPAL_CODE%" in text
    assert "if not defined FACEPAL_NO_PAUSE echo %CMDCMDLINE%" in text


def test_B1_launcher_comments_hold_nothing_cmd_would_expand():
    for bat in WIN.rglob("*.bat"):
        for line in bat.read_text(encoding="utf-8").splitlines():
            if line.startswith("rem "):
                assert not re.search(r"[%!^]", line), f"{bat.name}: {line}"


def test_B1_line_ends_are_pinned_for_launchers_and_shell_scripts():
    out = subprocess.run(["git", "check-attr", "eol", "scripts/windows/test.bat", "tests/e2e/run.sh"],
                         cwd=ROOT, capture_output=True, text=True, check=True).stdout
    assert "scripts/windows/test.bat: eol: crlf" in out
    assert "tests/e2e/run.sh: eol: lf" in out


# ---- catalogues ---------------------------------------------------------------------------------

def test_B1_every_server_has_its_prepare_script():
    names = [s["Name"] for s in catalogue()["Servers"]]
    assert len(names) == len(set(names)) == 18
    prepared = {p.stem.removeprefix("prepare-") for p in (WIN / "prepare").glob("prepare-*.ps1")}
    assert prepared == set(names) | {"all"}
    for n in names:
        text = (WIN / "prepare" / f"prepare-{n}.ps1").read_text(encoding="utf-8")
        assert f"Invoke-FacePalPrepare -Name '{n}' @PSBoundParameters" in text
        assert "[ValidateSet('local', 'sandbox', 'production')]" in text


def test_B1_every_catalogue_entry_is_complete():
    tools = module_json("Get-FacePalToolCatalogue")
    tool_names = {t["Name"] for t in tools["Tools"]}
    for t in tools["Tools"]:
        assert set(t) >= {"Name", "Command", "VersionArgs", "VersionPattern", "Minimum", "Winget", "Hint", "EnvOverride"}, t
        assert t["Winget"] or t["Hint"], t["Name"]
    for group, members in tools["Profiles"].items():
        assert set(members) <= tool_names, group
    keys = {"Name", "Kind", "Path", "Package", "Port", "ManagementPort", "Health", "Database",
            "Needs", "Tools", "Secrets", "DevSecrets", "Env", "Files", "Notes"}
    for s in catalogue()["Servers"]:
        assert set(s) == keys, s["Name"]
        assert s["Kind"] in {"kotlin", "go", "python", "web", "connector"}, s["Name"]
        assert (ROOT / s["Path"]).is_dir(), s["Path"]
        assert set(s["Tools"]) <= tool_names, s["Name"]
        assert set(s["Needs"]) <= {"postgres", "redis", "vault", "opa", "kafka"}, s["Name"]
        # A secret is a file: the settings name its path, never its value (CLAUDE.md).
        for k, v in s["Env"].items():
            assert not re.search(r"(?i)(secret|token|password|pin)$", k) or "{{secrets}}" in v or v == "", (s["Name"], k)


def test_B1_every_placeholder_resolves():
    out = module_json("""@(Get-FacePalServer | ForEach-Object {
        $s = $_
        $files = @{}
        foreach ($k in $s.Files.Keys) { $files[$k] = Resolve-FacePalTemplate -Text $s.Files[$k] -Server $s }
        @{ Name = $s.Name; Env = (Get-FacePalServerEnv -Server $s); Files = $files }
    })""")
    assert len(out) == 18
    for s in out:
        for v in list(s["Env"].values()) + list(s["Files"].values()):
            assert "{{" not in v, (s["Name"], v)
    by_name = {s["Name"]: s for s in out}
    assert by_name["transaction-engine"]["Env"]["PORT"] == "8098"
    assert by_name["transaction-engine"]["Env"]["DB_URL"] == "jdbc:postgresql://127.0.0.1:5433/transaction_engine"
    # Single braces are the gateway's own template, not ours.
    assert by_name["gateway-api"]["Env"]["UPSTREAM_URL"] == "https://{service}:8080"


def test_B1_server_ports_match_the_end_to_end_run():
    run = (ROOT / "tests" / "e2e" / "run.sh").read_text(encoding="utf-8")
    ports = dict(re.findall(r"\b([A-Z_]+_PORT)=(\d+)", run))
    expected = {}
    for name, var, mgmt in re.findall(r'"([a-z-]+)\|\$s:\$([A-Z_]+)\|\$h:(\d+)\|', run):
        expected[name] = (int(ports[var]), int(mgmt))
    for name, var in {"bank-sim": "BANK_PORT", "iburaq-sim": "IBURAQ_PORT", "signin-sim": "SIGNIN_PORT"}.items():
        mgmt = re.search(rf"PORT=\${var} MANAGEMENT_PORT=(\d+)", run).group(1)
        expected[name] = (int(ports[var]), int(mgmt))
    expected.pop("risk-model")  # run.sh puts a TLS proxy in front of the model server
    servers = {s["Name"]: s for s in catalogue()["Servers"]}
    assert len(expected) == 14
    for name, (port, mgmt) in expected.items():
        assert (servers[name]["Port"], servers[name]["ManagementPort"]) == (port, mgmt), name
    assert servers["risk-model"]["Port"] == int(ports["MODEL_PORT"])


# ---- prepare ------------------------------------------------------------------------------------

def test_B1_a_dry_run_plans_every_kind_and_changes_nothing():
    local = ROOT / ".local"
    before = sorted(local.rglob("*")) if local.exists() else None
    code, out = script("prepare/prepare-all.ps1", "-DryRun", "-DbPort", str(free_port()), "-DbHost", "127.0.0.1")
    assert code == 0, out
    after = sorted(local.rglob("*")) if local.exists() else None
    assert before == after
    assert "18 planned (dry run), 0 passed, 0 failed, 0 skipped" in out, out
    assert re.search(r"npm(\.cmd)? ci --no-audit", out), out
    for plan in [":services:transaction-engine:bootJar", "go build -o", "-m venv", "facepal-connector",
                 "make secret vault-token", "write .local\\servers\\transaction-engine\\env.ps1"]:
        assert plan in out, plan


def test_B1_production_is_refused():
    for name in ["prepare/prepare-bank-sim.ps1", "prepare/prepare-all.ps1"]:
        code, out = script(name, "-Environment", "production", "-DryRun")
        assert code == 1, out
        assert "production is changed by a person (docs/golive/checklist.md)" in out


@pytest.fixture
def sandbox_root(tmp_path):
    """A copy of scripts/windows in an empty checkout, so .local is made there, not here."""
    shutil.copytree(WIN, tmp_path / "scripts" / "windows")
    return tmp_path


def test_B1_secrets_are_made_once_kept_private_and_never_printed(sandbox_root):
    if not shutil.which("go"):
        pytest.skip("go not installed")
    args = ["-SkipBuild", "-DbPort", str(free_port())]
    code, out = script("prepare/prepare-signin-sim.ps1", *args, root=sandbox_root)
    assert code == 0, out
    secrets = sandbox_root / ".local" / "secrets"
    values = {}
    for name in ["oidc-client-secret", "keycloak-admin-secret", "gateway-client-secret"]:
        f = secrets / name
        values[name] = f.read_text(encoding="utf-8")
        assert re.fullmatch(r"[0-9a-f]{48}", values[name])
        if os.name != "nt":
            assert stat.S_IMODE(f.stat().st_mode) == 0o600
    settings = sandbox_root / ".local" / "servers" / "signin-sim"
    written = "".join(p.read_text(encoding="utf-8") for p in settings.iterdir())
    for v in values.values():
        assert v not in out and v not in written
    assert "$env:PORT = '8105'" in (settings / "env.ps1").read_text(encoding="utf-8")
    assert (settings / "env.cmd").read_bytes().count(b"\r\n") >= 2
    # A second run keeps them.
    code, out = script("prepare/prepare-signin-sim.ps1", *args, root=sandbox_root)
    assert code == 0, out
    assert {n: (secrets / n).read_text(encoding="utf-8") for n in values} == values
    assert "secret oidc-client-secret exists" in out


def test_B1_missing_tools_stop_prepare_with_how_to_get_them(sandbox_root):
    tools = sandbox_root / "scripts" / "windows" / "tools.psd1"
    tools.write_text(tools.read_text(encoding="utf-8").replace("Command = 'go'", "Command = 'no-such-go-facepal'"))
    code, out = script("prepare/prepare-bank-sim.ps1", "-SkipBuild", root=sandbox_root)
    assert code == 2, out
    assert "go not found" in out and "winget install --exact --id GoLang.Go" in out
    assert not (sandbox_root / ".local" / "servers" / "bank-sim").exists()


# ---- test, lint, servers, stack -----------------------------------------------------------------

def test_B1_a_check_whose_tool_is_missing_is_skipped_never_passed():
    rows = module_json("""@(
        Invoke-FacePalStep -Suite s -Name missing -Needs 'no-such-tool-facepal' -Run { 0 }
        Invoke-FacePalStep -Suite s -Name ok -Run { 0 }
        Invoke-FacePalStep -Suite s -Name bad -Run { 3 }
        Invoke-FacePalStep -Suite s -Name thrown -Run { throw 'boom' }
        Invoke-FacePalStep -Suite s -Name planned -Run { 0 } -DryRun
    )""")
    assert [(r["Step"], r["Result"]) for r in rows] == [
        ("missing", "SKIP"), ("ok", "PASS"), ("bad", "FAIL"), ("thrown", "FAIL"), ("planned", "PLAN")]
    assert rows[2]["Note"] == "exit 3"
    code, out = pwsh("-Command", f"Import-Module '{WIN / 'FacePal.psm1'}'; "
                     "exit (Write-FacePalSummary -Results @([pscustomobject]@{Suite='s';Step='x';Result='FAIL';Seconds=0;Note=''}))")
    assert code == 1 and "0 passed, 1 failed, 0 skipped" in out


def test_B1_lists_arrive_from_a_launcher_as_one_string_and_are_split():
    # A .bat runs the script with -File, which passes "go,contracts" as one string.
    code, out = script("test.ps1", "-DryRun", "-Suite", "go,contracts")
    if not shutil.which("go"):
        pytest.skip("go not installed")
    assert code == 0, out
    assert "go test ./...   (in .)" in out and "go test ./contracts/..." in out
    code, out = script("test.ps1", "-Suite", "go,bogus")
    assert code != 0 and "-Suite: 'bogus' is not one of" in out


def test_B1_the_default_test_suites_are_make_test():
    code, out = script("test.ps1", "-DryRun")
    assert code == 0, out
    for step in ["--console=plain -q test", "go test ./...", "go test ./contracts/...", "pytest -q tests/runbooks",
                 "pytest -q tests/golive", "pytest -q tests/pilot", "pytest -q tests/evidence tests/approvals",
                 "scripts/config-maps.py --check", "scripts/w-report.py --check", "tests/load/lib/*.test.js",
                 "pytest -q tests/scripts"]:
        assert step in out or "skipped" in out, step


def test_B1_servers_start_simulators_first_and_kotlin_last():
    order = module_json("Get-FacePalStartOrder")
    assert order[:3] == ["bank-sim", "iburaq-sim", "signin-sim"]
    assert order[3] == "risk-model"
    kinds = {s["Name"]: s["Kind"] for s in catalogue()["Servers"]}
    assert [kinds[n] for n in order[4:]] == sorted((kinds[n] for n in order[4:]), key=["go", "kotlin"].index)
    assert "dashboard-web" not in order and "connector" not in order
    assert len(order) == 16


def test_B1_stack_status_is_graded_like_dev_check():
    array = json.dumps([
        {"Service": "ysql-init", "State": "exited", "ExitCode": 0},
        {"Service": "seed", "State": "exited", "ExitCode": 1},
        {"Service": "yugabyte", "State": "running", "Health": "healthy"},
        {"Service": "kafka", "State": "running", "Health": "starting"},
        {"Service": "bank-sim", "State": "running", "Health": ""},
    ])
    lines = "\n".join(json.dumps(x) for x in json.loads(array))
    for raw in (array, lines):
        rows = module_json(f"@(ConvertFrom-FacePalComposeStatus @'\n{raw}\n'@)")
        assert [(r["Name"], r["Green"]) for r in rows] == [
            ("ysql-init", True), ("seed", False), ("yugabyte", True), ("kafka", False), ("bank-sim", True)]
        assert rows[1]["Detail"] == "exited (exit 1)"
    assert module_json("@(ConvertFrom-FacePalComposeStatus '')") == []


def test_B1_wsl_settings_reach_make_only_when_plain():
    code, out = script("e2e.ps1", "-Set", "RATE=1;rm", "-DryRun")
    assert code == 2 and "is not NAME=value" in out
    code, out = script("e2e.ps1", "-Set", "RATE=1000,DURATION=60s", "-DryRun")
    if shutil.which("wsl"):
        assert code == 0 and "env RATE=1000 DURATION=60s make e2e" in out
    else:
        assert code == 2 and "WSL is not installed" in out


def test_B1_start_and_clean_refuse_what_is_not_ready(sandbox_root):
    code, out = script("start-server.ps1", root=sandbox_root)
    assert code == 2 and "-Name <server>" in out
    code, out = script("start-server.ps1", "-Name", "bank-sim", root=sandbox_root)
    assert code == 1 and "bank-sim is not prepared: run prepare-bank-sim.bat first" in out
    code, out = script("start-server.ps1", "-Name", "no-such-server", root=sandbox_root)
    assert code != 0 and "no server named 'no-such-server'" in out
    code, out = script("clean.ps1", root=sandbox_root)
    assert code == 0 and "nothing to remove" in out


def test_B1_a_server_whose_port_the_stack_holds_is_left_to_it(sandbox_root):
    if not shutil.which("go"):
        pytest.skip("go not installed")
    code, out = script("prepare/prepare-bank-sim.ps1", "-SkipBuild", root=sandbox_root)
    assert code == 0, out
    exe = sandbox_root / ".local" / "bin" / ("bank-sim.exe" if os.name == "nt" else "bank-sim")
    exe.parent.mkdir(parents=True, exist_ok=True)
    exe.write_text("")
    with socket.socket() as busy:
        busy.bind(("127.0.0.1", 8091))
        busy.listen()
        code, out = script("start-server.ps1", "-Name", "bank-sim", "-WaitSeconds", "5", root=sandbox_root)
    assert code == 0, out
    assert "bank-sim not started: port 8091 is in use already" in out
    assert not (sandbox_root / ".local" / "run" / "bank-sim.pid").exists()
