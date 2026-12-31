# Merging and releasing

The `merge-gate` status says whether a pull request may merge. It compares the pull request with main, works out what the change must prove and
looks for the proof on GitHub. Missing, damaged or outdated proof refuses. **Until the settings below are switched on it only informs.**

## What a pull request must prove

| The change | Needs |
|---|---|
| Anything | `android` and `coverage` pass, the branch contains the newest main, every review thread is resolved, it isn't a draft |
| Anything but a version bump | two reviews by different models with nothing left to fix, and a finished CodeRabbit review, all of the exact commit |
| Anything that goes into the Android app | both engines have sliced on a phone through the app's own code, with exactly these app files |
| Work from someone else's account or fork, Dependabot's and the workflows' too | the maintainer's approving review of the exact commit |

A version bump is a change of `versionCode` and `versionName`, with their changelogs under `fastlane/`, and of nothing else. A path the gate doesn't know counts as part of the app (`NOT_IN_APP` in `gate.py`), and so does everything under `iosApp/`: nothing here tests that part.

A CodeRabbit check that is green because the review was skipped or rate-limited doesn't count: wait, then comment `@coderabbitai review`. A pull
request of the maintainer's account with the label `needs-maintainer-approval` waits until the maintainer takes it off. One that a workflow opened starts no
checks: close and reopen it.

The status is posted within a minute or so of a push, comment, review or finished check. What GitHub doesn't report to a workflow (a resolved thread)
is picked up by a run every 15 minutes. To judge at once: Actions › Merge gate › Run workflow. A rule that isn't met is a failed status, never a failed run.

## Producing the proof

In a clean checkout of the pull request's newest commit:

    python3 tools/gate/evidence.py review PR [--answers FILE]    # answer wrong findings; the reviewer decides
    python3 tools/gate/evidence.py status PR                     # what is still missing

`review` asks two or more models through OpenCode, which can only read a copy of the committed files. A reviewer that is asked again about the same commit
gets its own findings back along with the answers. A pass that didn't judge them doesn't count, so nobody can ask until the answer suits them. Each posts a
record as a comment. For someone else's pull request, read the change first, then run main's copy of the tools on it with `PANDY_CHECKOUT=<folder>`:
they refuse until the maintainer has approved that commit.

## The phone test

    python3 tools/gate/evidence.py phone PR --serial SERIAL

It builds a test app of its own (`…pandy.gate.testbed`), installs it, lets it slice with each engine through the slicer add-on's test build and
removes it again. That build (`…pandy.slicer.testbed`, from the add-on's repository, signed with the same debug key) must be on the phone already:

| | Bambu Studio | OrcaSlicer |
|---|---|---|
| `plate`: a box from Studio | ✓ | ✓ |
| `filaments`: two boxes in two filaments, with the prime tower | ✓ | ✓ |
| `project`: a 3MF project for another printer, as from MakerWorld | ✓ | (the add-on has no such mode for it) |

The app checks each file as it does before a print, and the script checks the G-code again: engine and version, printer, build plate, filaments, temperatures and
tower. **Nothing is printed and no printer is contacted:** the test app starts without any printer, its screen
never opens a connection, and it refuses to run where a printer or a Home Assistant is saved. Other apps on the phone are left alone. The record counts until a file of the app changes. `on_phone.py` decides what is in it, so a record made by
another version of that file doesn't count.

## Releasing

A `v…` tag starts the Build workflow, which publishes the release. Its first job, `merged-through-the-gate` (`release.py`), refuses if

- the tagged commit isn't on main, or its version isn't the tag's or isn't higher than the last release's,
- a commit since the last release isn't a pull request that had a passed `merge-gate`, `android` and `coverage` when it was merged, or main holds
  something else than what was tested.

Nothing is built, signed or published before that. It counts from the first commit after the one that brought this gate. A pull request that is
merged without a passed gate therefore stops the next release, even while `merge-gate` isn't a required check yet.

## The files

`core.py`, `reviewing.py` and `test_core.py` are the same in pandy, pandy-slicer and pandy-slicer-plugin: change them in all three. `evidence.py same` compares
them with each main. What is this repository's own is in `gate.py`, `evidence.py`, `on_phone.py` and `release.py`.

## Switching it on

Nothing here changes a setting. When the open pull requests can meet the rules, the owner changes these in Settings › Rules › Rulesets:

1. **"main: changes through pull requests"** (ruleset 25458516):
   - Bypass list: remove "Repository admin". As long as it is there, the maintainer's account can merge past every check.
   - Require status checks: `merge-gate`, `android` and `coverage`, each with the source "GitHub Actions" (integration 15368). Without the source, any app or token could post them.
   - Require branches to be up to date before merging: on.
   - Require conversation resolution before merging: on.
   - Allowed merge methods: squash only. The release check refuses a rebase merge, whose commits aren't one pull request each.
2. "main: no force-push or deletion": leave as it is, without a bypass.
3. "release tags: maintainers only": whoever may create `v*` tags can still publish from another commit (see below). The add-on's way, a deploy key that only a workflow
   of main can use, would close that.

**Auto-merge can't get round it.** `auto-merge.yml` merges with the workflow's own token, which no rule makes an exception for, and only after `gh pr checks --required`
passes. Until `merge-gate` is required, it merges as before, without asking the gate. Dependabot's pull requests will wait for the maintainer's approval.

## What this can't prove

- The records come from the maintainer's account. A script writes them, but whoever holds that account could forge one.
- Anyone who can push to this repository counts as the maintainer: GitHub doesn't record reliably who pushed a commit.
- A branch in this repository can carry a workflow of its own that posts a green status. The reviews are what would notice.
- The owner can change the settings above at any time.
- Work that someone else asked for but the maintainer's account made looks like the maintainer's own. The label `needs-maintainer-approval` is what marks it.
- `review-changed.yml` runs the pull request's own copy. Where it doesn't run, a new commit has no verdict until the next scheduled run.
- Withdrawing an approval, a label or a record takes the gate a minute to notice. To stop a merge at once, make it a draft.
- Reviews prove that two models read the change and raised nothing they wanted fixed, not that it is right. They run as the maintainer's user:
  OpenCode's own permissions hold them to reading.
- The phone test uses the add-on that is on the phone. The record names its version and hash, but the gate doesn't ask for a certain one.
- No test here runs the iOS app. `iosApp/` and shared code are only tested as far as `ios` builds them at a release.
- The tag's own copy of the workflow runs, so a tag on a commit whose workflow was changed could publish anything. Only the tag rule
  (who may create `v*`) stops that.
