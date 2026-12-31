#!/usr/bin/env python3
"""Open one pull request into main after a feature branch passes the fast gate."""

import json
import os
import re
import subprocess
import sys


class OpenPullRequestError(Exception):
    pass


def gh(*args):
    # This job may only read pull requests and create one.
    if tuple(args[:2]) not in (("pr", "list"), ("pr", "create")):
        raise OpenPullRequestError("Unsupported GitHub command: " + " ".join(args[:2]))
    try:
        result = subprocess.run(["gh", *args], text=True, capture_output=True, check=False,
                                stdin=subprocess.DEVNULL)
    except OSError as error:
        raise OpenPullRequestError(f"Could not run gh: {error}") from error
    if result.returncode != 0:
        detail = result.stderr.strip() or result.stdout.strip() or f"exit code {result.returncode}"
        raise OpenPullRequestError(f"gh {' '.join(args[:2])} failed: {detail}")
    return result.stdout


def branch_subjects(env):
    commit = env.get("GITHUB_SHA") or "HEAD"
    try:
        result = subprocess.run(
            ["git", "log", "--no-merges", "--format=%s", f"origin/main..{commit}", "--"],
            text=True, capture_output=True, check=False,
        )
    except OSError as error:
        raise OpenPullRequestError(f"Could not read branch commits: {error}") from error
    if result.returncode != 0:
        raise OpenPullRequestError(f"Could not read branch commits: {result.stderr.strip()}")
    return result.stdout.splitlines()


def derive_title(branch, feature_id, slug, subjects):
    """Use the latest matching commit subject on the branch, otherwise its slug."""
    pattern = re.compile(rf"FEAT-{re.escape(feature_id)}:\s*(\S.*)")
    for subject in subjects:
        match = pattern.fullmatch(subject.strip())
        if match:
            return f"FEAT-{feature_id}: {match.group(1).strip()}"
    name = re.sub(r"[-_/\s]+", " ", slug or "").strip()
    if name:
        name = name[0].upper() + name[1:]
    else:
        name = f"Feature {feature_id}"
    return f"FEAT-{feature_id}: {name}"


def run(env):
    event = env.get("GITHUB_EVENT_NAME", "")
    ref = env.get("GITHUB_REF", "")
    if event != "push":
        print(f"Skipped: event '{event}' is not a push.")
        return
    if not ref.startswith("refs/heads/"):
        print(f"Skipped: '{ref}' is not a branch.")
        return
    branch = ref[len("refs/heads/"):]
    if branch == "main":
        print("Skipped: push to main.")
        return
    if env.get("BRANCH_DELETED", "").lower() == "true":
        print(f"Skipped: branch '{branch}' was deleted.")
        return
    gate = env.get("FAST_GATE_RESULT", "")
    if gate != "success":
        print(f"Skipped: fast gate result is '{gate or 'missing'}', not success.")
        return

    match = re.fullmatch(r"FEAT-([0-9]+)(?:-(.*))?", branch)
    if not match:
        print(f"Skipped: branch '{branch}' does not start with a FEAT-<id>.")
        return
    feature_id, slug = match.groups()

    repo = env.get("GITHUB_REPOSITORY", "")
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repo):
        raise OpenPullRequestError("GITHUB_REPOSITORY is missing or invalid.")

    listing = gh(
        "pr", "list", "--repo", repo, f"--head={branch}", "--base", "main",
        "--state", "open", "--limit", "100",
        "--json", "number,url,headRefName,baseRefName,isCrossRepository",
    )
    try:
        pulls = json.loads(listing)
    except json.JSONDecodeError as error:
        raise OpenPullRequestError(f"Could not read the list of open pull requests: {error}") from error
    if not isinstance(pulls, list) or any(not isinstance(pr, dict) for pr in pulls):
        raise OpenPullRequestError("Could not read the list of open pull requests: unexpected response.")
    for pr in pulls:
        if (pr.get("headRefName") == branch and pr.get("baseRefName") == "main"
                and not pr.get("isCrossRepository")):
            print(f"Skipped: an open pull request already exists: {pr.get('url', '')}")
            return
    if len(pulls) >= 100:
        raise OpenPullRequestError("Too many open pull requests to confirm that none exists for this branch.")

    title = derive_title(branch, feature_id, slug, branch_subjects(env))
    body = "Opened automatically after the fast gate passed."
    server = env.get("GITHUB_SERVER_URL", "https://github.com")
    run_id = env.get("GITHUB_RUN_ID", "")
    if run_id:
        body += f" [Fast gate run]({server}/{repo}/actions/runs/{run_id})."
    body += "\n\nAdd the test results and visual evidence to this pull request before review."

    try:
        url = gh(
            "pr", "create", "--repo", repo, "--base", "main", f"--head={branch}",
            f"--title={title}", f"--body={body}",
        ).strip()
    except OpenPullRequestError as error:
        raise OpenPullRequestError(
            f"Could not open the pull request for '{branch}'. Check that this job has "
            "contents: read and pull-requests: write, and that the repository setting "
            "'Allow GitHub Actions to create and approve pull requests' is turned on. "
            f"{error}"
        ) from error
    print(f"Opened pull request '{title}': {url}")
    summary = env.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write(f"Opened pull request: [{title}]({url})\n")


def main():
    try:
        run(os.environ)
    except (OpenPullRequestError, OSError) as error:
        message = str(error).replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        print(f"::error title=Could not open pull request::{message}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
