#!/usr/bin/env python3
"""Package a verified build without copying local configuration or Docker volumes."""
import hashlib
from pathlib import Path
import shutil
from zipfile import ZIP_DEFLATED, ZIP_STORED, ZipFile, ZipInfo

ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT / "target/release"
JAR = ROOT / "target/relay-1.0.0.jar"

# Explicit release inputs also work in a source checkout without a .git directory.
INPUTS = """
    .dockerignore .gitignore .github/workflows/verify.yml .github/workflows/stream-capacity.yml .github/workflows/providers.yml
    Dockerfile Dockerfile.runtime Dockerfile.runtime.dockerignore
    README.md configure self-host pom.xml
    compose.yaml compose.https.yaml compose.monitoring.yaml compose.private.yaml
    console/index.html console/package.json console/package-lock.json
    console/tsconfig.json console/vite.config.ts console/public/relay.svg
    console/src/*.tsx console/src/*.css
    public-demo/.gitignore public-demo/index.html public-demo/package.json public-demo/package-lock.json
    public-demo/tsconfig.json public-demo/vite.config.ts public-demo/demo.test.mjs
    public-demo/public/relay.svg public-demo/public/licenses/*.txt
    public-demo/src/*.ts public-demo/src/*.tsx public-demo/src/*.css public-demo/src/cache-guards.regex
    deploy/Caddyfile docs/adr/*.md docs/deployment.md docs/usage.md docs/development.md
    docs/cache-quality.md docs/benchmarks.md docs/licenses/*.txt docs/overview.png docs/architecture.svg
    eval/cache_quality.py eval/cache-pairs.tsv eval/holdout.tsv eval/challenge.tsv eval/validation.tsv eval/*results.txt
    load/concurrent.mjs load/streams.js load/held-streams.js load/results-*.txt
    monitoring/dashboards/relay.json monitoring/prometheus.yml
    monitoring/provisioning/dashboards/relay.yaml monitoring/provisioning/datasources/relay.yaml
    scripts/package.py scripts/smoke.py scripts/test_smoke.py scripts/check_private_release.py
    src/main/java/dev/relay/**/*.java src/test/java/dev/relay/**/*.java
    src/main/resources/application.properties src/main/resources/cache-guards.regex
    src/main/resources/schema.sql
""".split()


def source_files():
    paths = set()
    for pattern in INPUTS:
        matches = list(ROOT.glob(pattern))
        if not matches:
            raise SystemExit(f"Missing release input {pattern}")
        for path in matches:
            if not path.is_file() or path.resolve() != path:
                raise SystemExit(f"Expected regular release file {path}")
            paths.add(path)
    return sorted(paths)


def archive(name, files):
    destination = OUT / name
    with ZipFile(destination, "w") as package:
        for path in files:
            info = ZipInfo("relay/" + path.relative_to(ROOT).as_posix())
            mode = 0o755 if path.name in ("configure", "self-host") else 0o644
            info.external_attr = (0o100000 | mode) << 16
            info.compress_type = ZIP_STORED if path == JAR else ZIP_DEFLATED
            with path.open("rb") as src, package.open(info, "w") as dest:
                shutil.copyfileobj(src, dest)
    with ZipFile(destination) as package:
        if package.testzip() is not None:
            raise SystemExit(f"Corrupt ZIP file {name}")
    return destination


def main():
    if not JAR.is_file() or JAR.is_symlink():
        raise SystemExit("Build the console and run mvn clean verify before packaging.")
    with ZipFile(JAR) as jar:
        names = jar.namelist()
        for member in ("static/index.html", "dev/relay/Relay.class", "schema.sql", "cache-guards.regex"):
            if "BOOT-INF/classes/" + member not in names:
                raise SystemExit(f"Missing {member} in executable JAR")
        if any(p.startswith(".env") or p == ".secrets" for n in names for p in n.split("/")):
            raise SystemExit("JAR contains private configuration")
    files = source_files()
    OUT.mkdir(parents=True, exist_ok=True)
    executable = OUT / "relay.jar"
    shutil.copyfile(JAR, executable)
    artifacts = [
        archive("relay-self-hosted.zip", files + [JAR]),
        archive("relay-source.zip", files),
        executable,
    ]
    with (OUT / "relay-SHA256SUMS.txt").open("w", encoding="ascii") as sums:
        for artifact in artifacts:
            digest = hashlib.sha256(artifact.read_bytes()).hexdigest()
            print(digest, artifact.name, sep="  ", file=sums)
    print(f"Verified {len(files)} source files and packaged the release in {OUT}")


if __name__ == "__main__":
    main()
