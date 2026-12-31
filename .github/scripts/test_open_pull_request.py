import ast
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
SCRIPT = REPO / ".github/scripts/open_pull_request.py"
BRANCH = "FEAT-123-parent-login"
SUBJECT = "FEAT-123: Parent login keeps the parent name"

FAKE_GH = r'''
import json, os, sys
from pathlib import Path

path = Path(os.environ["FAKE_GH_STATE"])
state = json.loads(path.read_text())
args = sys.argv[1:]
state["calls"].append(args)

def save():
    path.write_text(json.dumps(state))

def option(name):
    for i, arg in enumerate(args):
        if arg == name and i + 1 < len(args):
            return args[i + 1]
        if arg.startswith(name + "="):
            return arg[len(name) + 1:]
    return None

save()
if args[:2] == ["pr", "list"]:
    if state.get("list_error"):
        print(state["list_error"], file=sys.stderr)
        sys.exit(1)
    if "raw_list" in state:
        print(state["raw_list"])
    else:
        print(json.dumps([pr for pr in state["pulls"] if pr.get("state", "open") == "open"]))
elif args[:2] == ["pr", "create"]:
    if state.get("create_error"):
        print(state["create_error"], file=sys.stderr)
        sys.exit(1)
    pr = {
        "number": 1,
        "url": "https://github.com/owner/repo/pull/1",
        "headRefName": option("--head"),
        "baseRefName": option("--base"),
        "isCrossRepository": False,
        "title": option("--title"),
        "body": option("--body"),
        "state": "open",
    }
    state["pulls"].append(pr)
    save()
    print(pr["url"])
else:
    print("Unexpected fake gh command", file=sys.stderr)
    sys.exit(2)
'''


def existing_pr(**changes):
    pr = {
        "number": 9,
        "url": "https://github.com/owner/repo/pull/9",
        "headRefName": BRANCH,
        "baseRefName": "main",
        "isCrossRepository": False,
        "title": "Title edited by the developer",
        "state": "open",
    }
    pr.update(changes)
    return pr


class OpenPullRequestTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.base = Path(temp.name)
        self.repo = self.base / "repo"
        self.repo.mkdir()
        bindir = self.base / "bin"
        bindir.mkdir()
        fake = bindir / "gh"
        fake.write_text(f"#!{sys.executable}\n" + FAKE_GH)
        fake.chmod(0o755)
        self.state_path = self.base / "state.json"
        self.save({"calls": [], "pulls": []})
        self.git = shutil.which("git")
        self.git_log = self.base / "git-calls"
        wrapper = bindir / "git"
        wrapper.write_text(
            f"#!{sys.executable}\n"
            "import json, os, sys\n"
            f"with open({str(self.git_log)!r}, 'a') as f:\n"
            "    f.write(json.dumps(sys.argv[1:]) + '\\n')\n"
            f"os.execv({self.git!r}, [{self.git!r}, *sys.argv[1:]])\n"
        )
        wrapper.chmod(0o755)
        self.env = {
            "PATH": str(bindir) + os.pathsep + os.environ.get("PATH", ""),
            "HOME": str(self.base),
            "GIT_CONFIG_GLOBAL": os.devnull,
            "GIT_CONFIG_NOSYSTEM": "1",
            "GIT_AUTHOR_NAME": "Test",
            "GIT_AUTHOR_EMAIL": "test@example.com",
            "GIT_COMMITTER_NAME": "Test",
            "GIT_COMMITTER_EMAIL": "test@example.com",
            "FAKE_GH_STATE": str(self.state_path),
            "GITHUB_EVENT_NAME": "push",
            "GITHUB_REF": "refs/heads/" + BRANCH,
            "GITHUB_REPOSITORY": "owner/repo",
            "GITHUB_RUN_ID": "42",
            "FAST_GATE_RESULT": "success",
            "BRANCH_DELETED": "false",
            "GITHUB_STEP_SUMMARY": str(self.base / "summary.md"),
        }
        self.run_git("init", "-q", "-b", "main")
        self.commit("FEAT-123: Old feature name already on main")
        self.run_git("update-ref", "refs/remotes/origin/main", "HEAD")
        self.run_git("checkout", "-q", "-b", BRANCH)
        self.commit(SUBJECT)
        self.addCleanup(self.assert_no_forbidden_commands)

    def run_git(self, *args):
        subprocess.run([self.git, *args], cwd=self.repo, env=self.env, check=True,
                       capture_output=True, text=True)

    def commit(self, subject):
        self.run_git("commit", "-q", "--allow-empty", "-m", subject)

    def save(self, state):
        self.state_path.write_text(json.dumps(state))

    def state(self):
        return json.loads(self.state_path.read_text())

    def update(self, **changes):
        state = self.state()
        state.update(changes)
        self.save(state)

    def execute(self, **env):
        return subprocess.run([sys.executable, str(SCRIPT)], cwd=self.repo,
                              env={**self.env, **env}, capture_output=True, text=True)

    def commands(self):
        return [tuple(call[:2]) for call in self.state()["calls"]]

    def assert_no_forbidden_commands(self):
        for command in self.commands():
            self.assertIn(command, [("pr", "list"), ("pr", "create")])
        if self.git_log.exists():
            for line in self.git_log.read_text().splitlines():
                self.assertEqual("log", json.loads(line)[0])

    def test_opens_one_pull_request_when_none_exists(self):
        result = self.execute()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([("pr", "list"), ("pr", "create")], self.commands())
        pulls = self.state()["pulls"]
        self.assertEqual(1, len(pulls))
        self.assertEqual(SUBJECT, pulls[0]["title"])
        self.assertEqual(BRANCH, pulls[0]["headRefName"])
        self.assertEqual("main", pulls[0]["baseRefName"])
        self.assertIn("https://github.com/owner/repo/actions/runs/42", pulls[0]["body"])
        self.assertIn("https://github.com/owner/repo/pull/1",
                      (self.base / "summary.md").read_text())

        second = self.execute()
        self.assertEqual(0, second.returncode, second.stderr)
        self.assertEqual(1, len(self.state()["pulls"]))
        self.assertEqual(1, self.commands().count(("pr", "create")))

    def test_existing_open_pull_request_is_left_unchanged(self):
        original = existing_pr()
        self.update(pulls=[original])
        result = self.execute()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([("pr", "list")], self.commands())
        self.assertEqual([original], self.state()["pulls"])

    def test_closed_fork_and_other_pull_requests_do_not_prevent_opening(self):
        self.update(pulls=[
            existing_pr(state="closed"),
            existing_pr(isCrossRepository=True),
            existing_pr(headRefName="FEAT-999-other"),
            existing_pr(baseRefName="release"),
        ])
        result = self.execute()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(1, self.commands().count(("pr", "create")))

    def test_skips_main_other_events_tags_and_deleted_branches(self):
        cases = [
            {"GITHUB_REF": "refs/heads/main"},
            {"GITHUB_EVENT_NAME": "pull_request"},
            {"GITHUB_EVENT_NAME": "pull_request_target"},
            {"GITHUB_EVENT_NAME": "workflow_dispatch"},
            {"GITHUB_EVENT_NAME": ""},
            {"GITHUB_REF": "refs/tags/" + BRANCH},
            {"BRANCH_DELETED": "true"},
        ]
        for case in cases:
            with self.subTest(case=case):
                result = self.execute(**case)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn("Skipped", result.stdout)
        self.assertEqual([], self.commands())

    def test_fast_gate_must_succeed(self):
        for gate in ["failure", "cancelled", "skipped", ""]:
            with self.subTest(gate=gate):
                result = self.execute(FAST_GATE_RESULT=gate)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn("Skipped", result.stdout)
        self.assertEqual([], self.commands())

    def test_branch_without_feature_id_is_skipped(self):
        for branch in ["ci/coverage-and-stories", "FEAT-parent-login", "FEAT-123abc", "feature/FEAT-123-x"]:
            with self.subTest(branch=branch):
                result = self.execute(GITHUB_REF="refs/heads/" + branch)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertIn("Skipped", result.stdout)
        self.assertEqual([], self.commands())

    def title(self, **env):
        self.update(calls=[], pulls=[])
        result = self.execute(**env)
        self.assertEqual(0, result.returncode, result.stderr)
        return self.state()["pulls"][0]["title"]

    def test_title_uses_latest_matching_commit_on_the_branch(self):
        self.assertEqual(SUBJECT, self.title())
        self.commit("FEAT-123: Parent login keeps the whole profile")
        self.commit("Fix formatting")
        self.commit("FEAT-999: Unrelated follow-up")
        self.commit("FEAT-1234: Different feature with a similar id")
        self.assertEqual("FEAT-123: Parent login keeps the whole profile", self.title())

    def test_title_falls_back_to_branch_slug(self):
        self.run_git("checkout", "-q", "-B", "other", "main")
        self.commit("Fix a detail")
        self.commit("FEAT-999: Unrelated follow-up")
        self.commit("FEAT-123:")
        self.assertEqual("FEAT-123: Parent login", self.title())
        self.assertEqual("FEAT-123: Feature 123", self.title(GITHUB_REF="refs/heads/FEAT-123"))

    def test_create_failure_fails_the_job_with_a_clear_error(self):
        self.update(create_error="GitHub Actions is not permitted to create or approve pull requests (createPullRequest)")
        result = self.execute()
        self.assertEqual(1, result.returncode)
        self.assertIn("::error", result.stderr)
        self.assertIn("Could not open the pull request", result.stderr)
        self.assertIn("not permitted to create or approve pull requests", result.stderr)
        self.assertIn("pull-requests: write", result.stderr)
        self.assertEqual([], self.state()["pulls"])
        self.assertEqual(1, self.commands().count(("pr", "create")))

    def test_list_failure_fails_without_creating(self):
        for change in [
            {"list_error": "HTTP 403: Resource not accessible by integration"},
            {"list_error": "", "raw_list": "not json"},
            {"list_error": "", "raw_list": "{}"},
        ]:
            with self.subTest(change=change):
                self.update(**change)
                result = self.execute()
                self.assertEqual(1, result.returncode)
                self.assertIn("::error", result.stderr)
        self.assertNotIn(("pr", "create"), self.commands())

    def test_git_history_failure_fails_without_creating(self):
        self.run_git("update-ref", "-d", "refs/remotes/origin/main")
        result = self.execute()
        self.assertEqual(1, result.returncode)
        self.assertIn("Could not read branch commits", result.stderr)
        self.assertNotIn(("pr", "create"), self.commands())

    def test_script_contains_only_list_and_create_commands(self):
        tree = ast.parse(SCRIPT.read_text())
        commands = []
        for node in ast.walk(tree):
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Name) and node.func.id == "gh":
                commands.append(tuple(arg.value for arg in node.args[:2]))
        self.assertCountEqual([("pr", "list"), ("pr", "create")], commands)


class WorkflowStructureTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.workflow = (REPO / ".github/workflows/ci.yml").read_text()
        _, jobs = cls.workflow.split("\njobs:\n", 1)
        parts = re.split(r"(?m)^  ([A-Za-z0-9_-]+):\n", jobs)
        cls.jobs = dict(zip(parts[1::2], parts[2::2]))

    def job_key(self, job, key):
        prefix = f"    {key}:"
        lines = [line[len(prefix):].strip() for line in self.jobs[job].splitlines()
                 if line.startswith(prefix)]
        return lines[0] if lines else None

    def test_opens_pull_request_only_after_successful_feature_branch_push(self):
        job = self.jobs["open-pull-request"]
        self.assertEqual("[test]", self.job_key("open-pull-request", "needs"))
        self.assertEqual(
            "${{ success() && github.event_name == 'push' && startsWith(github.ref, 'refs/heads/') "
            "&& github.ref != 'refs/heads/main' && !github.event.deleted }}",
            self.job_key("open-pull-request", "if"),
        )
        self.assertIn(
            "    permissions:\n      contents: read\n      pull-requests: write\n    concurrency:",
            job,
        )
        self.assertIn("GH_TOKEN: ${{ github.token }}", job)
        self.assertIn("FAST_GATE_RESULT: ${{ needs.test.result }}", job)
        self.assertIn("fetch-depth: 0", job)
        self.assertIn("persist-credentials: false", job)
        runs = [line.strip() for line in job.splitlines() if line.strip().startswith("run:")]
        self.assertEqual(["run: python3 .github/scripts/open_pull_request.py"], runs)
        self.assertNotIn("continue-on-error", job)
        self.assertNotIn("contents: write", job)

    def test_auto_pull_request_tests_run_in_fast_gate(self):
        self.assertIn("python3 -m unittest discover -s .github/scripts -p 'test_*.py' -v",
                      self.jobs["test"])
        self.assertIsNone(self.job_key("test", "if"))

    def test_pull_request_only_jobs_keep_their_conditions(self):
        _, rest = self.workflow.split("\non:\n", 1)
        triggers = rest.split("\njobs:\n", 1)[0]
        self.assertEqual(
            ["  push:", "  pull_request:", "    branches: [main]"],
            [line for line in triggers.splitlines() if line.strip() and not line.strip().startswith("#")],
        )
        self.assertEqual("github.event_name == 'pull_request'", self.job_key("coverage", "if"))
        self.assertEqual("github.event_name == 'pull_request'", self.job_key("heavy-parallel", "if"))
        self.assertEqual("${{ !cancelled() && github.event_name == 'pull_request' }}",
                         self.job_key("screen-evidence", "if"))
        self.assertIsNone(self.job_key("coverage", "needs"))
        self.assertIsNone(self.job_key("heavy-parallel", "needs"))
        self.assertEqual("[heavy-parallel]", self.job_key("screen-evidence", "needs"))
        self.assertEqual("20", self.job_key("heavy-parallel", "timeout-minutes"))


if __name__ == "__main__":
    unittest.main()
