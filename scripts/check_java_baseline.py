#!/usr/bin/env python3
"""Fail when the build or runtime configuration leaves the supported Java baseline.

Checks the compiler targets in pom.xml, every FROM image in the Dockerfile and
every setup-java version in the GitHub workflows. Patch, OS and Maven updates
inside the Java baseline pass; a different JDK major fails. The built runtime
image is checked separately in CI by running `java -version` inside it.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path


JAVA_BASELINE = "21"

POM_PROPERTIES = ("java.version", "kotlin.compiler.jvmTarget")

# image name -> pattern whose "major" group is the JDK major in the tag.
IMAGE_JDK_PATTERNS = {
    "eclipse-temurin": re.compile(r"^(?P<major>\d+)(?:[.\-_].*)?$"),
    "maven": re.compile(r"^.*-eclipse-temurin-(?P<major>\d+)(?:-[a-z].*)?$"),
}

FROM_LINE = re.compile(r"^\s*FROM\s+(?:--platform=\S+\s+)?(?P<image>\S+)", re.IGNORECASE)
JAVA_VERSION_INPUT = re.compile(r"^\s*java-version\s*:\s*['\"]?(?P<value>[^'\"\s#]+)")


def check_pom(root: Path) -> list[str]:
    errors = []
    pom = (root / "pom.xml").read_text(encoding="utf-8")
    for name in POM_PROPERTIES:
        match = re.search(rf"<{re.escape(name)}>\s*([^<\s]+)\s*</{re.escape(name)}>", pom)
        if match is None:
            errors.append(f"pom.xml: property <{name}> is missing")
        elif match.group(1) != JAVA_BASELINE:
            errors.append(f"pom.xml: <{name}> is {match.group(1)}, expected {JAVA_BASELINE}")
    return errors


def image_jdk_major(image: str) -> str | None:
    reference = image.split("@", 1)[0]
    name, _, tag = reference.rpartition(":")
    if not name or "/" in tag:
        return None
    pattern = IMAGE_JDK_PATTERNS.get(name.rsplit("/", 1)[-1])
    if pattern is None:
        return None
    match = pattern.match(tag)
    return match.group("major") if match else None


def check_dockerfile(root: Path) -> list[str]:
    errors = []
    stage_names = set()
    lines = (root / "Dockerfile").read_text(encoding="utf-8").splitlines()
    from_lines = [(number, FROM_LINE.match(line)) for number, line in enumerate(lines, 1)]
    from_lines = [(number, match) for number, match in from_lines if match]
    if not from_lines:
        return ["Dockerfile: no FROM instruction found"]
    for number, match in from_lines:
        image = match.group("image")
        alias = re.search(r"\bAS\s+(\S+)\s*$", lines[number - 1], re.IGNORECASE)
        if image not in stage_names:
            major = image_jdk_major(image)
            if major is None:
                errors.append(
                    f"Dockerfile:{number}: cannot determine the JDK major of {image}; "
                    "use an eclipse-temurin image or extend scripts/check_java_baseline.py"
                )
            elif major != JAVA_BASELINE:
                errors.append(
                    f"Dockerfile:{number}: {image} uses Java {major}, expected Java {JAVA_BASELINE}"
                )
        if alias:
            stage_names.add(alias.group(1))
    return errors


def check_workflows(root: Path) -> list[str]:
    errors = []
    for workflow in sorted((root / ".github" / "workflows").glob("*.y*ml")):
        for number, line in enumerate(workflow.read_text(encoding="utf-8").splitlines(), 1):
            match = JAVA_VERSION_INPUT.match(line)
            if match and match.group("value") != JAVA_BASELINE:
                errors.append(
                    f"{workflow.relative_to(root).as_posix()}:{number}: java-version is "
                    f"{match.group('value')}, expected {JAVA_BASELINE}"
                )
    return errors


def main() -> int:
    root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path.cwd()
    errors = check_pom(root) + check_dockerfile(root) + check_workflows(root)
    if errors:
        print(f"Java {JAVA_BASELINE} baseline check failed:", file=sys.stderr)
        for error in errors:
            print(f"  - {error}", file=sys.stderr)
        print(
            "A JDK major change is a planned migration, not a dependency update. "
            "See docs/configuration.md#java-baseline.",
            file=sys.stderr,
        )
        return 1
    print(f"Java {JAVA_BASELINE} baseline check passed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
