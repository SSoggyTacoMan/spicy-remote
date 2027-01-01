#!/usr/bin/env python3

import argparse
import codecs
import html
import json
import os
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
import re
import subprocess
import sys
import xml.etree.ElementTree as ET


SOURCE_ROOTS = {
    "app": (PurePosixPath("app/src/main/java"), PurePosixPath("app/src/main/kotlin")),
    "core": (PurePosixPath("core/src/main/kotlin"), PurePosixPath("core/src/main/java")),
}


@dataclass(frozen=True)
class ReportPaths:
    xml: str
    execution_data: str


REPORTS = {
    "app": ReportPaths(
        "app/build/reports/jacoco/debug/jacocoDebugTestReport.xml",
        "app/build/jacoco/testDebugUnitTest.exec",
    ),
    "core": ReportPaths(
        "core/build/reports/jacoco/test/jacocoTestReport.xml",
        "core/build/jacoco/test.exec",
    ),
}

HUNK_HEADER = re.compile(r"^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@")
GIT_REFERENCE = r"^[A-Za-z0-9][A-Za-z0-9._/@^-]{0,254}$"
GIT_ARGUMENT = r"^[A-Za-z0-9_./:=^{}@+-]+$"
GIT_SHA = r"^[0-9a-fA-F]{40}$"
FIXED_GIT_OPTIONS = frozenset({
    "--",
    "--end-of-options",
    "--exclude-standard",
    "--no-color",
    "--no-ext-diff",
    "--no-textconv",
    "--others",
    "--porcelain",
    "--unified=0",
    "--untracked-files=all",
    "--verify",
})


class CoverageError(Exception):
    pass


@dataclass
class LineCoverage:
    missed: int = 0
    covered: int = 0

    @property
    def executable(self):
        return self.missed + self.covered > 0

    @property
    def is_covered(self):
        return self.covered > 0


@dataclass
class ModuleCoverage:
    present: bool
    problems: list[str]
    files: dict[str, dict[int, LineCoverage]]


def production_module(path):
    candidate = PurePosixPath(path)
    if candidate.is_absolute() or ".." in candidate.parts:
        return None
    if candidate.suffix not in {".kt", ".java"}:
        return None
    for module, roots in SOURCE_ROOTS.items():
        if any(root == candidate or root in candidate.parents for root in roots):
            return module
    return None


def diff_path(header):
    value = header[4:].split("\t", 1)[0]
    if value == "/dev/null":
        return None
    if value.startswith('"'):
        if not value.endswith('"'):
            raise ValueError("unterminated quoted Git pathname")
        encoded = value[1:-1].encode("utf-8")
        decoded, consumed = codecs.escape_decode(encoded)
        if consumed != len(encoded):
            raise ValueError("invalid quoted Git pathname")
        value = decoded.decode("utf-8", errors="surrogateescape")
    if value.startswith("b/"):
        value = value[2:]
    return value


def parse_added_lines(diff_text):
    changed = {}
    current_path = None
    new_line = None
    for line in diff_text.splitlines():
        if line.startswith("diff --git "):
            current_path = None
            new_line = None
            continue
        if new_line is not None:
            match = HUNK_HEADER.match(line)
            if match:
                new_line = int(match.group(1))
                continue
            if line.startswith("+"):
                if current_path is not None:
                    changed[current_path].add(new_line)
                new_line += 1
                continue
            if line.startswith("-"):
                continue
            if line.startswith(" "):
                new_line += 1
                continue
            if line.startswith("\\"):
                continue
        if line.startswith("+++ "):
            path = diff_path(line)
            current_path = path if path and production_module(path) else None
            if current_path is not None:
                changed.setdefault(current_path, set())
            new_line = None
            continue
        match = HUNK_HEADER.match(line)
        if match:
            new_line = int(match.group(1))
    return changed


def run_git(repo, arguments):
    for argument in arguments:
        if not re.match(GIT_ARGUMENT, argument):
            raise CoverageError("unsafe character in git argument")
        if argument.startswith("-") and argument not in FIXED_GIT_OPTIONS:
            raise CoverageError(f"unexpected git option: {argument}")
    result = subprocess.run(
        ["git", *arguments],
        cwd=repo,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    if result.returncode != 0:
        message = result.stderr.strip() or result.stdout.strip() or "git command failed"
        raise CoverageError(message)
    return result.stdout


def resolve_commit(repo, reference):
    if not re.match(GIT_REFERENCE, reference):
        raise CoverageError(f"invalid git reference: {reference}")
    sha = run_git(
        repo,
        ["rev-parse", "--verify", "--end-of-options", f"{reference}^{{commit}}"],
    ).strip()
    if not re.match(GIT_SHA, sha):
        raise CoverageError(f"git returned an invalid commit SHA for {reference}")
    return sha.lower()


def production_diff(repo, base_sha, head_sha=None):
    arguments = [
        "diff",
        "--unified=0",
        "--no-color",
        "--no-ext-diff",
        "--no-textconv",
        base_sha,
    ]
    if head_sha is not None:
        arguments.append(head_sha)
    arguments.extend(["--", "app/src/main", "core/src/main"])
    return run_git(repo, arguments)


def discover_commit_changes(repo, base_reference, head_reference):
    base_sha = resolve_commit(repo, base_reference)
    head_sha = resolve_commit(repo, head_reference)
    changed = parse_added_lines(production_diff(repo, base_sha, head_sha))
    return base_sha, head_sha, changed


def production_worktree_dirty(repo):
    return bool(
        run_git(
            repo,
            ["status", "--porcelain", "--untracked-files=all", "--", "app/src/main", "core/src/main"],
        ).strip()
    )


def discover_changes(repo, base_reference, head_reference=None):
    current_head = resolve_commit(repo, "HEAD")
    if head_reference is not None:
        head_sha = resolve_commit(repo, head_reference)
        base_sha = resolve_commit(repo, base_reference)
        if head_sha != current_head:
            raise CoverageError(
                f"requested head {head_sha} does not match workspace HEAD {current_head}; "
                "run coverage in a worktree at the requested head or use --scope-only"
            )
        if production_worktree_dirty(repo):
            raise CoverageError("requested head requires clean app/src/main and core/src/main working trees")
        changed = parse_added_lines(production_diff(repo, base_sha, head_sha))
        return base_sha, head_sha, False, changed
    base_sha = resolve_commit(repo, base_reference)
    changed = parse_added_lines(production_diff(repo, base_sha))
    untracked = run_git(
        repo,
        ["ls-files", "--others", "--exclude-standard", "--", "app/src/main", "core/src/main"],
    ).splitlines()
    for path in untracked:
        if production_module(path) is None:
            continue
        source = repo / path
        if source.is_file():
            line_count = len(source.read_text(encoding="utf-8", errors="replace").splitlines())
            changed.setdefault(path, set()).update(range(1, line_count + 1))
    return base_sha, current_head, production_worktree_dirty(repo), changed


def parse_sourcefile(sourcefile):
    lines = {}
    for element in sourcefile.findall("line"):
        number = int(element.attrib["nr"])
        coverage = lines.setdefault(number, LineCoverage())
        coverage.missed += int(element.attrib.get("mi", "0"))
        coverage.covered += int(element.attrib.get("ci", "0"))
    return lines


def load_module_coverage(repo, module, changed_paths):
    paths = REPORTS[module]
    xml_path = repo / paths.xml
    execution_path = repo / paths.execution_data
    problems = []
    if not xml_path.is_file():
        problems.append(f"missing {paths.xml}")
    if not execution_path.is_file() or execution_path.stat().st_size == 0:
        problems.append(f"missing or empty {paths.execution_data}")
    if problems:
        return ModuleCoverage(False, problems, {})
    try:
        root = ET.parse(xml_path).getroot()
    except (ET.ParseError, OSError) as error:
        return ModuleCoverage(False, [f"cannot read {paths.xml}: {error}"], {})
    if root.tag != "report":
        return ModuleCoverage(False, [f"unexpected root element in {paths.xml}"], {})
    files = {}
    for package in root.findall("package"):
        package_name = package.attrib.get("name", "").replace(".", "/")
        for sourcefile in package.findall("sourcefile"):
            source_name = sourcefile.attrib.get("name")
            if not source_name:
                continue
            relative = PurePosixPath(package_name) / source_name
            for source_root in SOURCE_ROOTS[module]:
                path = (source_root / relative).as_posix()
                if path not in changed_paths:
                    continue
                destination = files.setdefault(path, {})
                for number, coverage in parse_sourcefile(sourcefile).items():
                    combined = destination.setdefault(number, LineCoverage())
                    combined.missed += coverage.missed
                    combined.covered += coverage.covered
    return ModuleCoverage(True, [], files)


def percentage(covered, total):
    return round(covered * 100.0 / total, 1) if total else None


def build_report(base_reference, base_sha, head_sha, dirty, changed, modules):
    files = []
    for path in sorted(changed):
        module = production_module(path)
        if module is None:
            continue
        module_coverage = modules[module]
        added = sorted(changed[path])
        instrumented = module_coverage.present and path in module_coverage.files
        problem = None
        if not module_coverage.present:
            problem = "; ".join(module_coverage.problems)
        elif not instrumented:
            problem = f"no JaCoCo sourcefile entry in {REPORTS[module].xml}"
        line_coverage = module_coverage.files.get(path, {})
        executable = [
            number
            for number in added
            if number in line_coverage and line_coverage[number].executable
        ]
        covered = [number for number in executable if line_coverage[number].is_covered]
        uncovered = [number for number in executable if not line_coverage[number].is_covered]
        if not instrumented:
            status = "missing_instrumentation"
        elif not executable:
            status = "no_changed_executable_lines"
        elif not covered:
            status = "uncovered"
        elif uncovered:
            status = "partial"
        else:
            status = "covered"
        files.append(
            {
                "path": path,
                "module": module,
                "status": status,
                "problem": problem,
                "added_line_numbers": added,
                "executable_line_numbers": executable,
                "covered_line_numbers": covered,
                "uncovered_line_numbers": uncovered,
                "added_lines": len(added),
                "executable_lines": len(executable),
                "covered_lines": len(covered),
                "percentage": percentage(len(covered), len(executable)) if instrumented else None,
            }
        )
    missing_reports = [module for module, coverage in modules.items() if not coverage.present]
    missing_files = [file["path"] for file in files if file["status"] == "missing_instrumentation"]
    total = sum(file["executable_lines"] for file in files)
    covered = sum(file["covered_lines"] for file in files)
    incomplete = bool(missing_reports or missing_files)
    if incomplete:
        status = "incomplete"
    elif not files:
        status = "no_changed_production_code"
    elif total == 0:
        status = "no_changed_executable_lines"
    else:
        status = "complete"
    return {
        "schema_version": 1,
        "status": status,
        "base": {"reference": base_reference, "sha": base_sha},
        "head": {"sha": head_sha, "includes_working_tree_changes": dirty},
        "scope": ["app/src/main", "core/src/main"],
        "total": {
            "covered_lines": covered,
            "executable_lines": total,
            "uncovered_lines": total - covered,
            "percentage": None if incomplete else percentage(covered, total),
        },
        "reports": {
            module: {
                "xml": REPORTS[module].xml,
                "execution_data": REPORTS[module].execution_data,
                "present": coverage.present,
                "problems": coverage.problems,
            }
            for module, coverage in modules.items()
        },
        "files": files,
    }


def build_scope_report(base_reference, base_sha, head_reference, head_sha, changed):
    files = [
        {
            "path": path,
            "module": production_module(path),
            "status": "not_measured",
            "added_line_numbers": sorted(added),
            "added_lines": len(added),
        }
        for path, added in sorted(changed.items())
        if production_module(path) is not None
    ]
    return {
        "schema_version": 1,
        "status": "scope_only",
        "base": {"reference": base_reference, "sha": base_sha},
        "head": {"reference": head_reference, "sha": head_sha},
        "scope": ["app/src/main", "core/src/main"],
        "total": {
            "added_lines": sum(file["added_lines"] for file in files),
            "covered_lines": None,
            "executable_lines": None,
            "uncovered_lines": None,
            "percentage": None,
        },
        "files": files,
    }


def code(value):
    escaped = html.escape(str(value), quote=False).replace("|", "\\|")
    return f"`{escaped}`"


def line_numbers(numbers, limit=30):
    if not numbers:
        return "—"
    shown = ", ".join(str(number) for number in numbers[:limit])
    if len(numbers) > limit:
        shown += f", … (+{len(numbers) - limit} more)"
    return shown


def render_markdown(report):
    total = report["total"]
    lines = [
        "## Changed-line coverage",
        "",
        f"Base: {code(report['base']['sha'])} ({code(report['base']['reference'])}); "
        f"head: {code(report['head']['sha'])}.",
        "Scope: added executable Kotlin/Java lines in `app/src/main` and `core/src/main` only.",
        "",
    ]
    if report["head"]["includes_working_tree_changes"]:
        lines.extend(["The comparison includes uncommitted and untracked working-tree changes.", ""])
    if report["status"] == "incomplete":
        lines.extend(["**Coverage: N/A — coverage data are incomplete.**", ""])
    elif total["executable_lines"] == 0:
        lines.extend(["**Coverage: N/A — no changed executable production lines.**", ""])
    else:
        lines.extend(
            [
                f"**Coverage: {total['percentage']:.1f}% "
                f"({total['covered_lines']}/{total['executable_lines']} changed executable lines).**",
                "",
                f"Uncovered changed executable lines: **{total['uncovered_lines']}**.",
                "",
            ]
        )
    if report["files"]:
        lines.extend(
            [
                "| Changed production file | Status | Covered / executable | Uncovered lines |",
                "| --- | --- | ---: | --- |",
            ]
        )
        for file in report["files"]:
            status = file["status"].replace("_", " ")
            if file["executable_lines"]:
                covered = (
                    f"{file['covered_lines']}/{file['executable_lines']} "
                    f"({file['percentage']:.1f}%)"
                )
            else:
                covered = "—"
            lines.append(
                f"| {code(file['path'])} | {status} | {covered} | "
                f"{line_numbers(file['uncovered_line_numbers'])} |"
            )
        lines.append("")
    problems = []
    for module, details in report["reports"].items():
        problems.extend(f"{module}: {problem}" for problem in details["problems"])
    problems.extend(
        f"{file['path']}: {file['problem']}"
        for file in report["files"]
        if file["problem"]
        and file["status"] == "missing_instrumentation"
        and report["reports"][file["module"]]["present"]
    )
    if problems:
        lines.extend(["### Coverage data problems", ""])
        lines.extend(f"- {problem}" for problem in problems)
        lines.append("")
    if not report["files"] and report["status"] != "incomplete":
        lines.extend(["No changed production Kotlin/Java files were found.", ""])
    return "\n".join(lines).rstrip() + "\n"


def render_scope_markdown(report):
    lines = [
        "## Changed-line coverage scope",
        "",
        f"Base: {code(report['base']['sha'])} ({code(report['base']['reference'])}); "
        f"head: {code(report['head']['sha'])} ({code(report['head']['reference'])}).",
        "Scope: changed Kotlin/Java files in `app/src/main` and `core/src/main` only.",
        "",
        "**Coverage: N/A — scope only; no test execution data was used.**",
        "",
        "| Changed production file | Added lines | Added line numbers |",
        "| --- | ---: | --- |",
    ]
    for file in report["files"]:
        lines.append(
            f"| {code(file['path'])} | {file['added_lines']} | "
            f"{line_numbers(file['added_line_numbers'])} |"
        )
    if not report["files"]:
        lines.extend(["", "No changed production Kotlin/Java files were found."])
    return "\n".join(lines).rstrip() + "\n"


def emit(markdown):
    print(markdown, end="")
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary_path:
        with open(summary_path, "a", encoding="utf-8") as summary:
            summary.write(markdown)
            summary.write("\n")


def write_outputs(json_path, markdown_path, report, markdown):
    json_path.parent.mkdir(parents=True, exist_ok=True)
    markdown_path.parent.mkdir(parents=True, exist_ok=True)
    json_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    markdown_path.write_text(markdown, encoding="utf-8")


def generate(args):
    repo = args.repo.resolve()
    base_reference = args.base or os.environ.get("COVERAGE_BASE")
    head_reference = args.head or os.environ.get("COVERAGE_HEAD") or None
    if not base_reference:
        raise CoverageError("supply --base or set COVERAGE_BASE")
    if args.scope_only:
        if head_reference is None:
            raise CoverageError("--scope-only requires --head or COVERAGE_HEAD")
        base_sha, head_sha, changed = discover_commit_changes(
            repo, base_reference, head_reference
        )
        return build_scope_report(
            base_reference, base_sha, head_reference, head_sha, changed
        )
    base_sha, head_sha, dirty, changed = discover_changes(
        repo, base_reference, head_reference
    )
    modules = {
        module: load_module_coverage(repo, module, changed)
        for module in REPORTS
    }
    return build_report(base_reference, base_sha, head_sha, dirty, changed, modules)


def main(argv=None):
    script_repo = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(
        description="Report JaCoCo coverage only for added executable production lines."
    )
    parser.add_argument("--repo", type=Path, default=script_repo)
    parser.add_argument("--base", help="Git commit or ref to compare against")
    parser.add_argument(
        "--head",
        help="Tested Git commit or ref; coverage reports must come from this same revision",
    )
    parser.add_argument(
        "--scope-only",
        action="store_true",
        help="List changed production files without reading coverage reports",
    )
    parser.add_argument("--json", dest="json_path", type=Path)
    parser.add_argument("--markdown", dest="markdown_path", type=Path)
    args = parser.parse_args(argv)
    repo = args.repo.resolve()
    output_name = "pr-scope" if args.scope_only else "diff-coverage"
    json_path = args.json_path or repo / f"build/coverage/{output_name}.json"
    markdown_path = args.markdown_path or repo / f"build/coverage/{output_name}.md"
    try:
        report = generate(args)
        markdown = (
            render_scope_markdown(report)
            if report["status"] == "scope_only"
            else render_markdown(report)
        )
        write_outputs(json_path, markdown_path, report, markdown)
        emit(markdown)
        return 3 if report["status"] == "incomplete" else 0
    except (CoverageError, OSError, ValueError) as error:
        report = {"schema_version": 1, "status": "error", "error": str(error)}
        markdown = f"## Changed-line coverage\n\n**Coverage: N/A — report generation failed.**\n\n{error}\n"
        try:
            write_outputs(json_path, markdown_path, report, markdown)
        except OSError:
            pass
        emit(markdown)
        return 2


if __name__ == "__main__":
    sys.exit(main())
