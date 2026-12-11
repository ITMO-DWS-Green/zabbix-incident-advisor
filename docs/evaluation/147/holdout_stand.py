"""Private localhost Compose stack for the frozen #147 holdout (Python 3.11+)."""
import hashlib
import json
import os
import subprocess
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[2]
SPEC = json.loads((HERE / "holdout.json").read_text())
TEST_SERVER_SHA = "9c0c125044d17f94aa7d2bb5ffd5e4e04c15c7b263d99514e1ffc40fe791c0e5"
TEST_SERVER_CONTENT_SHA = "ff683f5cb20c6f14de19e83f2b001f2ee286123b97fd1715f8ca5127c932cd05"


def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def stand_jar_hash(path):
    sha = digest(path)
    if sha == TEST_SERVER_SHA:
        return sha
    # A clean Gradle rebuild may change outer ZIP timestamps. Check every class, resource and nested JAR byte.
    contents = hashlib.sha256()
    with zipfile.ZipFile(path) as jar:
        for item in sorted(jar.infolist(), key=lambda entry: entry.filename):
            if not item.is_dir():
                contents.update(item.filename.encode() + b"\0" + hashlib.sha256(jar.read(item)).digest())
    if contents.hexdigest() != TEST_SERVER_CONTENT_SHA:
        raise ValueError("test-server does not match the pinned campaign JAR")
    return sha


def save(path, data):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, ensure_ascii=False))
    tmp.replace(path)


def command(*args, timeout=30, stdin=None, env=None):
    return subprocess.check_output(args, text=True, timeout=timeout, input=stdin, env=env).strip()


def local_docker():
    # Docker gives an explicit context precedence over DOCKER_HOST.
    context = os.environ.get("DOCKER_CONTEXT")
    endpoint = os.environ.get("DOCKER_HOST")
    env = {k: v for k, v in os.environ.items() if not k.startswith(
        ("ADVISOR_", "TELEGRAM_", "COMPOSE_", "DOCKER_TLS", "DOCKER_CERT"))
        and k not in ("DOCKER_CONTEXT", "DOCKER_HOST")}
    if context or not endpoint:
        args = [context] if context else []
        endpoint = command("docker", "context", "inspect", *args, "--format", "{{.Endpoints.docker.Host}}", env=env)
    if not endpoint.startswith("unix:///"):
        raise RuntimeError("The holdout requires a local Docker socket")
    return ["docker", "--host", endpoint], env


class Stand:
    def __init__(self, work, generation, docker):
        self.docker, self.env = docker
        self.project = "holdout147-" + hashlib.sha256(os.fsencode(work)).hexdigest()[:10] + f"-g{generation}"
        config = work / (self.project + ".json")
        self.compose = [*self.docker, "compose", "--env-file", os.devnull, "-p", self.project,
                        "--profile", "stand", "-f", str(config)]
        if config.exists():
            return
        # Never expand regular development, LLM or Telegram credentials into the experiment.
        base = json.loads(command(*self.docker, "compose", "--env-file", os.devnull, "-p", self.project,
                                  "-f", str(REPO / "compose.yaml"), "--profile", "stand", "config",
                                  "--format", "json", env=self.env))
        services = base["services"]
        for name in ("ollama", "ollama-pull"):
            services.pop(name, None)
        for service in services.values():
            service.pop("ports", None)
            service.pop("build", None)
            service["logging"] = {"driver": "json-file", "options": {"max-size": "8m", "max-file": "2"}}
        hosts = SPEC["hosts"]
        for old, new in zip(("gateway", "orders", "payments", "database"), hosts, strict=True):
            srv = services[new] = services.pop(old)
            levels = {"ru.itmo.testserver.chaos." + k: v for k, v in
                      {"ChaosService": "OFF", "ProcessTerminator": "OFF", "ResourceEffects": "ERROR"}.items()}
            levels["ru.itmo.testserver.telemetry.FaultReporter"] = "OFF"
            env = srv["environment"]
            env.update(TESTSERVER_SERVICENAME=new, TESTSERVER_DOWNSTREAM=",".join(SPEC["calls"].get(new, [])),
                       TESTSERVER_TRAFFIC_RPS=str(SPEC["ingressRps"].get(new, 0)), TESTSERVER_COLLECTOR_URL="",
                       LOGGING_FILE_NAME=f"/var/log/stand/{new}.log",
                       SPRING_APPLICATION_JSON=json.dumps({"logging": {"level": levels}, "testserver": {
                           "peers": {h: f"http://{h}:8080" for h in hosts}}}))
        for name in [*hosts, "advisor"]:
            srv = services[name]
            heap = 384 if name == "advisor" else 185
            srv.update(image="eclipse-temurin:21-jre", cpus=2, entrypoint=["java", "-jar", "/app.jar"])
            srv["environment"]["JAVA_TOOL_OPTIONS"] = f"-XX:ActiveProcessorCount=2 -Xmx{heap}m -Xss512k"
            jar = "candidate.jar" if name == "advisor" else "test-server.jar"
            srv["volumes"].append({"type": "bind", "source": str(work / jar), "target": "/app.jar", "read_only": True})
        for name in [*hosts, "advisor", "zabbix-web"]:
            services[name]["ports"] = [{"target": 8080, "host_ip": "127.0.0.1"}]
        for name in ("zabbix-server", "zabbix-web", "zabbix-agent2"):
            services[name]["image"] = services[name]["image"].split(":")[0] + ":alpine-7.0.32"
        services["zabbix-agent2"]["environment"]["ZBX_HOSTNAME"] = "Zabbix server," + ",".join(hosts)
        services["setup"]["environment"]["LAB_HOSTS"] = ",".join(hosts)
        services["setup"]["command"] = ["python", "-u", "-c",
            "import os,sys;sys.path.insert(0,'/setup');import setup;"
            "setup.STAND={h:[] for h in os.environ['LAB_HOSTS'].split(',')};"
            "setup.TEAMS=dict.fromkeys(setup.STAND,'platform');setup.main()"]
        save(config, base)

    def cli(self, *args, timeout=30, stdin=None):
        return command(*self.compose, *args, timeout=timeout, stdin=stdin, env=self.env)

    def port(self, service):
        return "http://" + self.cli("port", service, "8080")

    def sql(self, sql):
        return self.cli("exec", "-T", "advisor-db", "psql", "-XAtq", "-v", "ON_ERROR_STOP=1",
                        "-U", "advisor", "-d", "advisor", stdin="SET TIME ZONE 'UTC';\n" + sql)

    def restarts(self, host):
        return int(command(*self.docker, "inspect", "--format", "{{.RestartCount}}",
                           self.cli("ps", "-aq", host), env=self.env))
