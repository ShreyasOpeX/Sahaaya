"""Build a local ZIP from the release allowlist and an explicitly reviewed design PDF."""
import argparse
import json
from pathlib import Path
import re
import subprocess
from zipfile import ZipFile, ZIP_DEFLATED

ROOT = Path(__file__).resolve().parents[1]


def release_files():
    paths = {ROOT / name for name in (
        "README.md", "pom.xml", "mvnw", "mvnw.cmd", "Dockerfile", "docker-compose.yml",
        "nginx.conf", ".dockerignore", ".mvn/wrapper/maven-wrapper.properties",
        "inventory-service/pom.xml", "docs/final-implementation-report.md",
        "docs/engineering-decisions.md", "docs/submission.md", "docs/design-outline.md",
        "docs/evaluation/release-verification.json",
        "docs/evaluation/checkout-burst.json")}
    release = json.loads((ROOT / "docs/evaluation/release-verification.json").read_text())
    evidence_root = ROOT / "docs/evaluation"
    for name in release["evidence_files"]:
        if not re.fullmatch(r"(?:[a-f0-9]{32}/)?[a-z-]+\.json", name):
            raise ValueError(f"Invalid evidence path: {name}")
        paths.add(evidence_root / name)
    recovered = evidence_root / release["optional_recovered_evidence"]
    if not recovered.resolve().is_relative_to(evidence_root.resolve()):
        raise ValueError("Invalid recovered evidence path")
    if recovered.is_file():
        paths.add(recovered)
    for directory in ("inventory-service/src", "harness"):
        for file in (ROOT / directory).rglob("*"):
            if file.is_file() and not any(part.startswith(".") or part in (
                    "target", "venv", "__pycache__", "node_modules") for part in file.relative_to(ROOT).parts):
                if file.name == "Dockerfile" or file.suffix in {
                        ".java", ".yml", ".yaml", ".properties", ".sql", ".py", ".ps1", ".md"} or file.name == "requirements.txt":
                    paths.add(file)
    for path in sorted(paths):
        if not path.resolve().is_relative_to(ROOT) or not path.is_file() or path.is_symlink():
            raise ValueError(f"Missing or unsafe release file: {path}")
        yield path, path.relative_to(ROOT).as_posix()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--full-name", required=True)
    parser.add_argument("--reviewed-design", required=True, type=Path)
    parser.add_argument("--output-dir", type=Path, default=Path.cwd())
    args = parser.parse_args()
    if not re.fullmatch(r"[\w -]+", args.full_name):
        parser.error("Use the submitter's name without directory separators")
    design = args.reviewed_design.resolve(strict=True)
    if design.suffix.lower() != ".pdf" or design.read_bytes()[:5] != b"%PDF-":
        parser.error("Supply the personally reviewed design PDF")
    files = list(release_files()) + [(design, "docs/design.pdf")]
    output = args.output_dir / (args.full_name + "_P1.zip")
    history = subprocess.check_output(["git", "log", "--format=%H %cI %s", "HEAD"], cwd=ROOT)
    with ZipFile(output, "x", compression=ZIP_DEFLATED) as archive:
        archive.writestr("Sahaaya/docs/git-history.txt", history)
        for path, name in files:
            archive.write(path, "Sahaaya/" + name)
    with ZipFile(output) as archive:
        if archive.testzip() or set(archive.namelist()) != ({"Sahaaya/" + name for _, name in files} | {"Sahaaya/docs/git-history.txt"}):
            raise RuntimeError("Archive failed validation")
    print(f"{output.resolve()} ({len(files)+1} files)")


if __name__ == "__main__":
    main()
