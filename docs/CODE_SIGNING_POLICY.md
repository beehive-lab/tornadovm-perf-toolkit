# Code signing policy

> **Draft.** The project has not applied to SignPath Foundation yet, and **no release is signed so far**. This page
> takes effect when SignPath Foundation accepts the project; until then nothing here describes a published file.

<!-- To publish after the approval: remove the note above and this comment, and fill in the names.
     SignPath's terms (https://signpath.org/terms) ask for the sentence below, the roles and the privacy statement, and for
     the words "Code signing policy" on the project's home page and on its download pages. -->

Free code signing provided by [SignPath.io](https://about.signpath.io), certificate by
[SignPath Foundation](https://signpath.org).

## What is signed

| File | Signature |
|---|---|
| `tornado-perf-<version>-setup.exe`, and the launcher and uninstaller that it installs | SignPath Foundation. Windows shows "SignPath Foundation" as the publisher, not TornadoVM. |
| `tornado-perf-<version>.dmg` | not part of this policy: signed with the project's own Apple Developer ID, see [SIGNING.md](SIGNING.md) |
| other packages | not signed; compare them with `SHA256SUMS` of the release |

The installer also contains unsigned libraries of other open source projects: `webview.dll` (webview, MIT) and the
libraries inside the JNA jar (Apache-2.0). They are listed in [THIRD_PARTY_NOTICES.md](../THIRD_PARTY_NOTICES.md).

Signed files are built from this repository by the [Release workflow](../.github/workflows/release.yml), on GitHub's
machines up to the signature. An approver confirms every signing request by hand.

## Team roles

Every member uses multi-factor authentication for GitHub and SignPath.

| Role | Task | Members |
|---|---|---|
| Authors | may change the source code | _to be filled in_ |
| Reviewers | review every change that comes from somebody else | _to be filled in_ |
| Approvers | approve each signing request | _to be filled in_ |

## Privacy

This program will not transfer any information to other networked systems unless specifically requested by the user or
the person installing or operating it.

It connects to other machines only when you ask for it: to a GPU server that you entered in the settings (over your own
`ssh`), and when you open a link. An AI agent that you connect receives the results that it asks for. On Windows, the
window uses the Microsoft Edge WebView2 Runtime of the system, for which the
[Microsoft privacy statement](https://privacy.microsoft.com/privacystatement) applies.

## Changes to the system, and removal

The setup installs for the current user, adds a Start menu entry and, if selected, `tornado-perf` to the user's `PATH`.
Settings → Apps removes all of it; sessions and settings stay in your data folder.

## Reporting a problem

Open an [issue](https://github.com/beehive-lab/tornadovm-perf-toolkit/issues), or write to support@signpath.io if you
think a signed file breaks this policy.
