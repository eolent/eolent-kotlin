#!/usr/bin/env python3
"""Checks the staged Maven publication before it is signed and uploaded (docs/releasing.md).

    tools/release/check-publication.py <staging directory> <version>

For every published project (kernel/*, modules/*/* and cli/*, read from settings.gradle.kts): the jar, the sources jar, the
javadoc jar, the POM and, for the libraries, the Gradle module file, each with its MD5 and SHA-1 checksums (the Central Portal requires
them); a POM with the metadata Maven Central requires (name, description, URL, licence, developer, source control);
every dependency with a version; the command line's POM lists no dependency at all (its jar bundles them, so the
launcher's one pinned hash covers everything it runs) and its jar names a Main-Class; and no MySQL or MariaDB driver among the dependencies (hub ADR 0014, decision 5).
Nothing else may be staged, at the artifact level or the file level. Prints one line per problem and exits 1 when there is one.
"""
import hashlib
import pathlib
import re
import sys
import xml.etree.ElementTree as ET
import zipfile

GROUP = "com.eolentislabs.eolent"
NS = {"m": "http://maven.apache.org/POM/4.0.0"}
FORBIDDEN_GROUPS = ("com.mysql", "mysql", "org.mariadb.jdbc")


def published_projects(settings: pathlib.Path) -> dict[str, bool]:
    """The published projects, each with whether it is the self-contained command line."""
    names = {}
    for path in re.findall(r'include\("([^"]+)"\)', settings.read_text()):
        if path.startswith((":kernel:", ":modules:", ":cli:")):
            names[path.rsplit(":", 1)[1]] = path.startswith(":cli:")
    return dict(sorted(names.items()))


def text(element, path):
    found = element.find(path, NS)
    return None if found is None or found.text is None else found.text.strip()


def check_pom(pom: pathlib.Path, name: str, version: str, problems: list[str]) -> None:
    root = ET.parse(pom).getroot()
    for path, what in [
        ("m:groupId", GROUP),
        ("m:artifactId", name),
        ("m:version", version),
    ]:
        if text(root, path) != what:
            problems.append(f"{pom.name}: {path[2:]} is {text(root, path)!r}, not {what!r}")
    for path in ["m:name", "m:description", "m:url", "m:licenses/m:license/m:name", "m:licenses/m:license/m:url",
                 "m:developers/m:developer/m:name", "m:scm/m:url", "m:scm/m:connection"]:
        if not text(root, path):
            problems.append(f"{pom.name}: no {path.replace('m:', '')}")
    for dependency in root.findall("m:dependencies/m:dependency", NS):
        coordinates = f"{text(dependency, 'm:groupId')}:{text(dependency, 'm:artifactId')}"
        if not text(dependency, "m:version"):
            problems.append(f"{pom.name}: the dependency {coordinates} has no version")
        if (text(dependency, "m:groupId") or "").startswith(FORBIDDEN_GROUPS):
            problems.append(f"{pom.name}: depends on the database driver {coordinates} (hub ADR 0014, decision 5)")


def check_cli(pom: pathlib.Path, jar: pathlib.Path, problems: list[str]) -> None:
    if ET.parse(pom).getroot().findall("m:dependencies/m:dependency", NS):
        problems.append(f"{pom.name}: the command line's POM lists dependencies; its jar must bundle them")
    if jar.is_file():
        with zipfile.ZipFile(jar) as archive:
            manifest = archive.read("META-INF/MANIFEST.MF").decode()
            if "Main-Class: com.eolentislabs.eolent.cli.MainKt" not in manifest:
                problems.append(f"{jar.name}: no Main-Class")
            if "META-INF/eolent/launcher/Eolent.java" not in archive.namelist():
                problems.append(f"{jar.name}: the launcher is not inside")


def main() -> int:
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    staging, version = pathlib.Path(sys.argv[1]), sys.argv[2]
    root = pathlib.Path(__file__).resolve().parents[2]
    projects = published_projects(root / "settings.gradle.kts")
    problems: list[str] = []
    base = staging / GROUP.replace(".", "/")
    staged = sorted(p.name for p in base.iterdir()) if base.is_dir() else []
    if staged != list(projects):
        problems.append(f"staged {sorted(set(staged) - set(projects))} not published, missing {sorted(set(projects) - set(staged))}")
    for name, is_cli in projects.items():
        folder = base / name / version
        stem = f"{name}-{version}"
        suffixes = [".jar", "-sources.jar", "-javadoc.jar", ".pom"] + ([] if is_cli else [".module"])
        for suffix in suffixes:
            file = folder / f"{stem}{suffix}"
            if not file.is_file():
                problems.append(f"{name}: no {file.name}")
                continue
            for algorithm in ["md5", "sha1"]:
                checksum = file.with_name(f"{file.name}.{algorithm}")
                if not checksum.is_file():
                    problems.append(f"{name}: no {checksum.name}")
                elif checksum.read_text().strip() != hashlib.new(algorithm, file.read_bytes()).hexdigest():
                    problems.append(f"{name}: {checksum.name} does not match")
        expected = {f"{stem}{suffix}{checksum}" for suffix in suffixes
                    for checksum in ["", ".md5", ".sha1", ".sha256", ".sha512"]}
        if folder.is_dir():
            for extra in sorted(p.name for p in folder.iterdir() if p.name not in expected):
                problems.append(f"{name}: {extra} is not part of the publication")
        pom = folder / f"{stem}.pom"
        if pom.is_file():
            check_pom(pom, name, version, problems)
            if is_cli:
                check_cli(pom, folder / f"{stem}.jar", problems)
    for problem in problems:
        print(f"FAIL  {problem}")
    if not problems:
        print(f"ok    {len(projects)} artifacts of {GROUP} {version} are complete")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
