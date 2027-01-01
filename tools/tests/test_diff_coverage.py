import contextlib
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest import mock

from tools import diff_coverage as coverage


APP_FILE = "app/src/main/java/com/example/App.kt"
OTHER_APP_FILE = "app/src/main/java/com/example/Other.kt"
CORE_FILE = "core/src/main/kotlin/com/example/Core.kt"


def line(missed=0, covered=0):
    return coverage.LineCoverage(missed=missed, covered=covered)


def modules(app_files=None, core_files=None, app_present=True, core_present=True):
    return {
        "app": coverage.ModuleCoverage(
            app_present,
            [] if app_present else ["missing app report"],
            app_files or {},
        ),
        "core": coverage.ModuleCoverage(
            core_present,
            [] if core_present else ["missing core report"],
            core_files or {},
        ),
    }


def report_for(changed, module_coverage):
    return coverage.build_report(
        "base-ref",
        "a" * 40,
        "b" * 40,
        False,
        changed,
        module_coverage,
    )


class DiffParsingTest(unittest.TestCase):
    def test_added_lines_use_new_file_numbering(self):
        diff = """diff --git a/app/src/main/java/com/example/App.kt b/app/src/main/java/com/example/App.kt
--- a/app/src/main/java/com/example/App.kt
+++ b/app/src/main/java/com/example/App.kt
@@ -1 +1,2 @@
-old
+new
+second
@@ -10,2 +10,3 @@
 context
-old
+new
+another
"""
        self.assertEqual(
            coverage.parse_added_lines(diff),
            {APP_FILE: {1, 2, 11, 12}},
        )

    def test_added_source_that_starts_like_a_header_is_not_a_header(self):
        diff = """diff --git a/app/src/main/java/com/example/App.kt b/app/src/main/java/com/example/App.kt
--- /dev/null
+++ b/app/src/main/java/com/example/App.kt
@@ -0,0 +1,2 @@
+++ literal
++++ literal
"""
        self.assertEqual(coverage.parse_added_lines(diff), {APP_FILE: {1, 2}})

    def test_rename_uses_destination_path_and_only_edited_lines(self):
        diff = """diff --git a/app/src/main/java/com/example/Old.kt b/app/src/main/java/com/example/App.kt
similarity index 90%
rename from app/src/main/java/com/example/Old.kt
rename to app/src/main/java/com/example/App.kt
--- a/app/src/main/java/com/example/Old.kt
+++ b/app/src/main/java/com/example/App.kt
@@ -4 +4 @@
-old
+new
"""
        self.assertEqual(coverage.parse_added_lines(diff), {APP_FILE: {4}})

    def test_tests_resources_and_deleted_files_are_ignored(self):
        diff = """diff --git a/app/src/test/java/com/example/AppTest.kt b/app/src/test/java/com/example/AppTest.kt
--- a/app/src/test/java/com/example/AppTest.kt
+++ b/app/src/test/java/com/example/AppTest.kt
@@ -0,0 +1 @@
+test
diff --git a/app/src/main/res/values/strings.xml b/app/src/main/res/values/strings.xml
--- a/app/src/main/res/values/strings.xml
+++ b/app/src/main/res/values/strings.xml
@@ -0,0 +1 @@
+resource
diff --git a/core/src/main/kotlin/com/example/Old.kt b/core/src/main/kotlin/com/example/Old.kt
--- a/core/src/main/kotlin/com/example/Old.kt
+++ /dev/null
@@ -1 +0,0 @@
-old
"""
        self.assertEqual(coverage.parse_added_lines(diff), {})


class ReportTest(unittest.TestCase):
    def test_only_added_executable_lines_count_and_uncovered_file_is_included(self):
        changed = {
            APP_FILE: {1, 2, 3, 5},
            OTHER_APP_FILE: {8},
        }
        module_coverage = modules(
            app_files={
                APP_FILE: {
                    1: line(covered=2),
                    2: line(missed=1),
                    3: line(),
                    4: line(covered=5),
                },
                OTHER_APP_FILE: {8: line(missed=3)},
            }
        )
        report = report_for(changed, module_coverage)
        self.assertEqual(report["status"], "complete")
        self.assertEqual(report["total"]["executable_lines"], 3)
        self.assertEqual(report["total"]["covered_lines"], 1)
        self.assertEqual(report["total"]["uncovered_lines"], 2)
        self.assertEqual(report["total"]["percentage"], 33.3)
        first, second = report["files"]
        self.assertEqual(first["executable_line_numbers"], [1, 2])
        self.assertEqual(first["uncovered_line_numbers"], [2])
        self.assertEqual(second["path"], OTHER_APP_FILE)
        self.assertEqual(second["status"], "uncovered")
        markdown = coverage.render_markdown(report)
        self.assertIn(OTHER_APP_FILE, markdown)
        self.assertIn("| uncovered |", markdown)

    def test_missing_file_instrumentation_makes_overall_coverage_not_applicable(self):
        report = report_for(
            {APP_FILE: {1}, CORE_FILE: {4}},
            modules(
                app_files={},
                core_files={CORE_FILE: {4: line(covered=1)}},
            ),
        )
        self.assertEqual(report["status"], "incomplete")
        self.assertIsNone(report["total"]["percentage"])
        self.assertEqual(report["files"][0]["status"], "missing_instrumentation")
        markdown = coverage.render_markdown(report)
        self.assertIn("Coverage: N/A", markdown)
        self.assertIn(APP_FILE, markdown)
        self.assertNotIn("Coverage: 100", markdown)

    def test_missing_execution_data_makes_report_incomplete(self):
        report = report_for(
            {APP_FILE: {1}},
            modules(app_present=False),
        )
        self.assertEqual(report["status"], "incomplete")
        self.assertIsNone(report["total"]["percentage"])
        self.assertIn("missing app report", coverage.render_markdown(report))

    def test_no_changed_executable_lines_is_not_reported_as_100_percent(self):
        report = report_for(
            {APP_FILE: {1, 2}},
            modules(app_files={APP_FILE: {9: line(covered=1)}}),
        )
        self.assertEqual(report["status"], "no_changed_executable_lines")
        self.assertEqual(report["total"]["executable_lines"], 0)
        self.assertIsNone(report["total"]["percentage"])
        markdown = coverage.render_markdown(report)
        self.assertIn("no changed executable production lines", markdown)
        self.assertNotIn("100%", markdown)

    def test_no_production_changes_is_not_reported_as_100_percent(self):
        report = report_for({}, modules())
        self.assertEqual(report["status"], "no_changed_production_code")
        self.assertIsNone(report["total"]["percentage"])
        self.assertNotIn("100%", coverage.render_markdown(report))


class XmlReportTest(unittest.TestCase):
    def test_package_and_sourcefile_map_to_changed_production_path(self):
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            xml_path = repo / coverage.REPORTS["app"].xml
            xml_path.parent.mkdir(parents=True)
            xml_path.write_text(
                """<report>
  <package name="com/example">
    <sourcefile name="App.kt">
      <line nr="1" mi="0" ci="2"/>
      <line nr="2" mi="1" ci="0"/>
      <line nr="3" mi="0" ci="0"/>
    </sourcefile>
  </package>
</report>
""",
                encoding="utf-8",
            )
            execution_path = repo / coverage.REPORTS["app"].execution_data
            execution_path.parent.mkdir(parents=True)
            execution_path.write_bytes(b"jacoco")
            result = coverage.load_module_coverage(repo, "app", {APP_FILE: {1, 2, 3}})
            self.assertTrue(result.present)
            self.assertEqual(result.files[APP_FILE][1].covered, 2)
            self.assertEqual(result.files[APP_FILE][2].missed, 1)
            self.assertFalse(result.files[APP_FILE][3].executable)

    def test_missing_or_empty_execution_data_is_rejected(self):
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            xml_path = repo / coverage.REPORTS["core"].xml
            xml_path.parent.mkdir(parents=True)
            xml_path.write_text("<report/>", encoding="utf-8")
            execution_path = repo / coverage.REPORTS["core"].execution_data
            execution_path.parent.mkdir(parents=True)
            execution_path.write_bytes(b"")
            result = coverage.load_module_coverage(repo, "core", {CORE_FILE: {1}})
            self.assertFalse(result.present)
            self.assertIn("missing or empty", result.problems[0])


class GitCommandSecurityTest(unittest.TestCase):
    def test_option_like_and_shell_arguments_are_rejected_before_execution(self):
        arguments = [
            ["rev-parse", "--help"],
            ["diff", "HEAD;touch /tmp/pwned"],
            ["diff", "HEAD", "--output=/tmp/pwned"],
        ]
        with mock.patch.object(coverage.subprocess, "run") as run:
            for argument in arguments:
                with self.subTest(argument=argument):
                    with self.assertRaises(coverage.CoverageError):
                        coverage.run_git(Path("/tmp/repo"), argument)
            run.assert_not_called()

    def test_option_like_reference_is_rejected_before_git_is_called(self):
        with mock.patch.object(coverage, "run_git") as run:
            with self.assertRaises(coverage.CoverageError):
                coverage.resolve_commit(Path("/tmp/repo"), "--help")
            run.assert_not_called()

    def test_resolved_revision_must_be_a_full_hexadecimal_sha(self):
        with mock.patch.object(coverage, "run_git", return_value="not-a-sha\n"):
            with self.assertRaises(coverage.CoverageError):
                coverage.resolve_commit(Path("/tmp/repo"), "HEAD")

    def test_fixed_git_options_and_revision_syntax_remain_supported(self):
        completed = subprocess.CompletedProcess(
            args=[], returncode=0, stdout="a" * 40 + "\n", stderr=""
        )
        with mock.patch.object(coverage.subprocess, "run", return_value=completed) as run:
            sha = coverage.resolve_commit(Path("/tmp/repo"), "upstream/main")
        self.assertEqual(sha, "a" * 40)
        self.assertEqual(
            run.call_args.args[0],
            [
                "git", "rev-parse", "--verify", "--end-of-options",
                "upstream/main^{commit}",
            ],
        )


class CommandTest(unittest.TestCase):
    def setUp(self):
        environment = mock.patch.dict(
            os.environ,
            {
                "GIT_CONFIG_GLOBAL": os.devnull,
                "GIT_CONFIG_NOSYSTEM": "1",
                "GIT_TERMINAL_PROMPT": "0",
            },
        )
        environment.start()
        self.addCleanup(environment.stop)
        os.environ.pop("COVERAGE_BASE", None)
        os.environ.pop("COVERAGE_HEAD", None)
        os.environ.pop("GITHUB_STEP_SUMMARY", None)

    def test_cli_git_diff_artifacts_and_step_summary(self):
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            subprocess.run(["git", "init", "-q", str(repo)], check=True)
            subprocess.run(["git", "-C", str(repo), "config", "user.email", "tests@example.invalid"], check=True)
            subprocess.run(["git", "-C", str(repo), "config", "user.name", "Coverage Tests"], check=True)
            source = repo / APP_FILE
            source.parent.mkdir(parents=True)
            source.write_text("class App\n", encoding="utf-8")
            subprocess.run(["git", "-C", str(repo), "add", APP_FILE], check=True)
            subprocess.run(
                ["git", "-c", "commit.gpgsign=false", "-C", str(repo), "commit", "-qm", "base"],
                check=True,
            )
            base = subprocess.run(
                ["git", "-C", str(repo), "rev-parse", "HEAD"],
                check=True,
                capture_output=True,
                text=True,
            ).stdout.strip()
            source.write_text("class App {\n    fun value() = 1\n}\n", encoding="utf-8")
            self.write_report(repo, "app", "com/example", "App.kt", 2, covered=1)
            self.write_report(repo, "core", "com/example", "Core.kt", 1, covered=0)
            summary = repo / "summary.md"
            stdout = io.StringIO()
            with mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": str(summary)}):
                with contextlib.redirect_stdout(stdout):
                    result = coverage.main(["--repo", str(repo), "--base", base])
            self.assertEqual(result, 0)
            artifact = json.loads((repo / "build/coverage/diff-coverage.json").read_text(encoding="utf-8"))
            self.assertEqual(artifact["total"]["executable_lines"], 1)
            self.assertEqual(artifact["total"]["covered_lines"], 1)
            self.assertEqual(artifact["total"]["percentage"], 100.0)
            self.assertIn("Coverage: 100.0%", summary.read_text(encoding="utf-8"))
            self.assertIn(APP_FILE, stdout.getvalue())

    def test_git_diff_includes_paths_with_spaces_and_non_ascii_characters(self):
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            subprocess.run(["git", "init", "-q", str(repo)], check=True)
            subprocess.run(["git", "-C", str(repo), "config", "user.email", "tests@example.invalid"], check=True)
            subprocess.run(["git", "-C", str(repo), "config", "user.name", "Coverage Tests"], check=True)
            paths = [
                APP_FILE,
                "app/src/main/java/com/example/With Space.kt",
                "app/src/main/java/com/example/Ünicode.kt",
            ]
            for path in paths:
                source = repo / path
                source.parent.mkdir(parents=True, exist_ok=True)
                source.write_text("class Before\n", encoding="utf-8")
            subprocess.run(["git", "-C", str(repo), "add", "."], check=True)
            subprocess.run(
                ["git", "-c", "commit.gpgsign=false", "-C", str(repo), "commit", "-qm", "base"],
                check=True,
            )
            base = coverage.resolve_commit(repo, "HEAD")
            for path in paths:
                (repo / path).write_text("class Before\nclass After\n", encoding="utf-8")
            changed = coverage.parse_added_lines(coverage.production_diff(repo, base))
            self.assertEqual(changed, {path: {2} for path in paths})

    def test_cli_incomplete_data_returns_nonzero_and_writes_not_applicable_summary(self):
        report = report_for({APP_FILE: {1}}, modules(app_present=False))
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            summary = repo / "summary.md"
            with mock.patch.object(coverage, "generate", return_value=report):
                with mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": str(summary)}):
                    with contextlib.redirect_stdout(io.StringIO()):
                        result = coverage.main(["--repo", str(repo), "--base", "base"])
            self.assertEqual(result, 3)
            artifact = json.loads((repo / "build/coverage/diff-coverage.json").read_text(encoding="utf-8"))
            self.assertEqual(artifact["status"], "incomplete")
            self.assertIsNone(artifact["total"]["percentage"])
            markdown = summary.read_text(encoding="utf-8")
            self.assertIn("Coverage: N/A", markdown)
            self.assertNotIn("Coverage: 100", markdown)

    def test_scope_only_uses_requested_revisions_without_reading_reports(self):
        changed = {APP_FILE: {2, 3}}
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            with mock.patch.object(
                coverage,
                "discover_commit_changes",
                return_value=("a" * 40, "b" * 40, changed),
            ) as discover:
                with mock.patch.object(coverage, "load_module_coverage") as load:
                    with contextlib.redirect_stdout(io.StringIO()):
                        result = coverage.main(
                            [
                                "--repo", str(repo),
                                "--base", "base",
                                "--head", "head",
                                "--scope-only",
                            ]
                        )
            self.assertEqual(result, 0)
            discover.assert_called_once_with(repo.resolve(), "base", "head")
            load.assert_not_called()
            artifact = json.loads((repo / "build/coverage/pr-scope.json").read_text(encoding="utf-8"))
            self.assertEqual(artifact["status"], "scope_only")
            self.assertIsNone(artifact["total"]["percentage"])
            self.assertEqual(artifact["files"][0]["status"], "not_measured")
            markdown = (repo / "build/coverage/pr-scope.md").read_text(encoding="utf-8")
            self.assertIn("Coverage: N/A", markdown)
            self.assertIn(APP_FILE, markdown)

    def test_head_mismatch_is_rejected_before_reading_reports(self):
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            with mock.patch.object(
                coverage,
                "resolve_commit",
                side_effect=["c" * 40, "d" * 40, "a" * 40],
            ):
                with mock.patch.object(coverage, "load_module_coverage") as load:
                    with contextlib.redirect_stdout(io.StringIO()):
                        result = coverage.main(
                            ["--repo", str(repo), "--base", "base", "--head", "head"]
                        )
            self.assertEqual(result, 2)
            load.assert_not_called()
            artifact = json.loads((repo / "build/coverage/diff-coverage.json").read_text(encoding="utf-8"))
            self.assertEqual(artifact["status"], "error")
            self.assertIn("does not match workspace HEAD", artifact["error"])

    def write_report(self, repo, module, package, source_name, line_number, covered):
        xml_path = repo / coverage.REPORTS[module].xml
        xml_path.parent.mkdir(parents=True, exist_ok=True)
        xml_path.write_text(
            f"""<report><package name="{package}"><sourcefile name="{source_name}">
<line nr="{line_number}" mi="{0 if covered else 1}" ci="{covered}"/>
</sourcefile></package></report>
""",
            encoding="utf-8",
        )
        execution_path = repo / coverage.REPORTS[module].execution_data
        execution_path.parent.mkdir(parents=True, exist_ok=True)
        execution_path.write_bytes(b"jacoco")


if __name__ == "__main__":
    unittest.main()
