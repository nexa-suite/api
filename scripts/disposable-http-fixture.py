#!/usr/bin/env python3
"""Run only the repository's disposable HTTP fixture; never reads .env.local or controls existing services."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import stat
import secrets
import subprocess
import sys
import tempfile
import time
import uuid

ROOT = Path(__file__).resolve().parents[1]


def private_directory(raw):
    path = Path(raw)
    if path.is_symlink() or not path.is_dir():
        raise RuntimeError("An existing private fixture state directory is required")
    path = path.resolve()
    mode = path.stat()
    if mode.st_uid != os.getuid() or stat.S_IMODE(mode.st_mode) & 0o077:
        raise RuntimeError("Fixture state must be owned by the current user with mode 0700")
    return path


def private_write(path, text):
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "w") as output:
        output.write(text)


def start(args):
    if args.state_directory:
        state = private_directory(args.state_directory)
        if state == ROOT.parent or ROOT.parent in state.parents:
            raise RuntimeError("Fixture state must be outside the suite checkout")
        if any(state.iterdir()):
            raise RuntimeError("New fixture state directory must be empty; existing state is never replaced")
    else:
        state = Path(tempfile.mkdtemp(prefix="nexa-http-fixture-", dir="/private/tmp")).resolve()
    if not 1 <= args.seconds <= 3600:
        raise RuntimeError("Fixture lifetime must be between 1 and 3600 seconds")
    clean_env = {key: os.environ[key] for key in ("HOME", "PATH", "JAVA_HOME") if key in os.environ}
    if args.console or args.staging:
        operators = {str(uuid.uuid4()): secrets.token_hex(32) for _ in range(2)}
        private_write(state / "operators.json", json.dumps(operators))
        clean_env["NEXA_INTERNAL_OPERATOR_ALLOWLIST"] = ",".join(
            operator + "=" + hashlib.sha256(token.encode("ascii")).hexdigest()
            for operator, token in operators.items())
        clean_env["NEXA_SECURITY_ALLOWED_ORIGINS"] = ",".join(
            [f"http://{host}:{port}" for host in ("localhost", "127.0.0.1") for port in (4200, 4300, 8000)]
            + ["https://localhost:8443"])
    endpoint = subprocess.run(["docker", "context", "inspect", "--format", "{{.Endpoints.docker.Host}}"],
                              capture_output=True, text=True, check=True).stdout.strip()
    if not endpoint.startswith("unix://"):
        raise RuntimeError("Disposable fixture requires the local Docker socket")
    clean_env["DOCKER_HOST"] = endpoint
    clean_env["SPRING_CONFIG_LOCATION"] = "classpath:/application.yml,classpath:/application-local.yml"
    agents = list((Path.home() / ".m2/repository/net/bytebuddy/byte-buddy-agent").glob("*/*.jar"))
    if not agents:
        raise RuntimeError("Run ./mvnw -DskipTests test-compile first to prepare the existing test dependencies")
    agent = max(agents, key=lambda item: tuple(int(part) for part in item.parent.name.split(".") if part.isdigit()))
    command = [str(ROOT / "mvnw"), "-q", "-Dnexa.integration.enabled=true", "-Dnexa.http-fixture.enabled=true",
               "-Dtest=DisposableHttpTenantFixtureIT", f"-Dnexa.fixture.state-directory={state}",
               f"-Dnexa.fixture.maximum-seconds={args.seconds}", f"-DargLine=-javaagent:{agent}"]
    if args.dispatch or args.staging:
        command.append("-Dnexa.fixture.dispatch=true")
    if args.split_dispatch or args.staging:
        command.append("-Dnexa.fixture.split-dispatch=true")
    if args.staging:
        command.append("-Dnexa.fixture.staging=true")
    if args.capacity_actors:
        command.append("-Dnexa.fixture.capacity-actors=true")
    command.append(f"-Dnexa.fixture.central-pool-size={args.central_pool_size}")
    command.append("test")
    descriptor = os.open(state / "runner.log", os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    with os.fdopen(descriptor, "w") as output:
        process = subprocess.Popen(command, cwd=ROOT, env=clean_env, stdin=subprocess.DEVNULL,
                                   stdout=output, stderr=subprocess.STDOUT, start_new_session=True)
    private_write(state / "runner.json", json.dumps({"pid": process.pid, "state": str(state)}))
    deadline = time.monotonic() + 300
    while time.monotonic() < deadline:
        if (state / "fixture.properties").is_file():
            if args.staging:
                print("Local staging isolation verified: central PostgreSQL and two Tenant clusters; each write stayed in its Tenant database.")
            print(f"Disposable API ready. Private connection details: {state / 'fixture.properties'}")
            print(f"Stop: python3 {Path(__file__).resolve()} stop --state-directory {state}")
            return
        if process.poll() is not None:
            (state / "operators.json").unlink(missing_ok=True)
            raise RuntimeError(f"Fixture failed to start; inspect the private log at {state / 'runner.log'}")
        time.sleep(0.25)
    private_write(state / "stop", "stop\n")
    raise RuntimeError(f"Fixture startup exceeded its deadline; stop requested. Private log: {state / 'runner.log'}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("start", "stop", "status"))
    parser.add_argument("--state-directory")
    parser.add_argument("--seconds", type=int, default=1800)
    parser.add_argument("--staging", action="store_true", help="verify local physical isolation and prepare Console, Dispatch and Driver fixtures")
    parser.add_argument("--console", action="store_true", help="enable two disposable internal operators for local console tests")
    parser.add_argument("--dispatch", action="store_true", help="prepare one dispatched delivery when starting")
    parser.add_argument("--split-dispatch", action="store_true", help="use a dedicated Dispatch coordinator and Driver for the dispatched delivery")
    parser.add_argument("--capacity-actors", action="store_true", help="provision 100 disposable workforce identities for the mixed capacity probe")
    parser.add_argument("--central-pool-size", type=int, choices=range(1, 17), default=8,
                        help="number of shared central connections in the disposable fixture (default 8)")
    args = parser.parse_args()
    if args.split_dispatch and (args.action != "start" or not (args.dispatch or args.staging)):
        parser.error("--split-dispatch requires start --dispatch")
    if args.action == "start":
        start(args)
        return
    if args.console:
        parser.error("--console requires start")
    if args.staging:
        parser.error("--staging requires start")
    if args.dispatch:
        parser.error("--dispatch requires start")
    if args.capacity_actors:
        parser.error("--capacity-actors requires start")
    if args.central_pool_size != 8:
        parser.error("--central-pool-size requires start")
    if not args.state_directory:
        parser.error("stop/status require --state-directory")
    state = private_directory(args.state_directory)
    if not (state / "runner.json").is_file():
        raise RuntimeError("This directory is not a disposable fixture runner state")
    if args.action == "stop":
        if not (state / "stop").exists():
            private_write(state / "stop", "stop\n")
        print("Stop requested for this disposable fixture only.")
    else:
        print("ready" if (state / "fixture.properties").is_file() else "not ready; inspect the private runner log")


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, subprocess.SubprocessError, OSError) as failure:
        print(str(failure), file=sys.stderr)
        sys.exit(1)
