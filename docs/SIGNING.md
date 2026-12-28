# Signing the installers

For maintainers. The Release workflow can sign and notarize the macOS disk image, and sign the Windows setup. **Neither is
active until the accounts below exist.** Without them, the workflow builds the same installers unsigned and says so: in the
run's summary, as a warning on tag builds, and in the text of the draft release.

## Checklist

Enter certificates, keys and passwords only in GitHub's own pages, or in the prompts of `gh secret set`. Never put them
into a chat, an issue or a file of the repository.

### 1. GitHub

- [ ] Settings → Environments → **New environment**: `signing`.
- [ ] In it, *Deployment branches and tags* → **Selected branches and tags**: branch `main` and tag `v*`. No other branch
      can then read the secrets, even with a changed workflow.
- [ ] Settings → Rules: allow only maintainers to push to `main` and to create `v*` tags.

### 2. macOS: Apple Developer Program

- [ ] Decide whose name users see: the certificate shows the person's or the organization's name. Ask first whether the
      university already has an organization account. A new one costs a yearly fee (with waivers for some educational and
      non-profit institutions), and an organization needs a D-U-N-S number.
- [ ] As the account holder, create a **Developer ID Application** certificate (not *Installer*, not *Apple
      Development*), with the **G2 Sub-CA**.
- [ ] In Keychain Access, export the certificate *with its private key* as a `.p12` with a strong password.
- [ ] In App Store Connect → Users and Access → Integrations, create a **team** API key with the role *Developer*. Its
      `.p8` file can be downloaded only once.
- [ ] Enter the values:

| Name | Kind | Value |
|---|---|---|
| `APPLE_CERTIFICATE_P12` | secret, in `signing` | the `.p12`, base64 |
| `APPLE_CERTIFICATE_PASSWORD` | secret, in `signing` | the password of the `.p12` |
| `APPLE_API_KEY_P8` | secret, in `signing` | the text of the `.p8` file |
| `APPLE_API_KEY_ID` | secret, in `signing` | the key's ID |
| `APPLE_API_ISSUER_ID` | secret, in `signing` | the issuer ID above the list of keys |
| `APPLE_TEAM_ID` | **repository variable**, enter it last | the 10-character team ID; it switches macOS signing on |

```bash
base64 < DeveloperID.p12 | gh secret set APPLE_CERTIFICATE_P12 --env signing
```

```bash
gh secret set APPLE_API_KEY_P8 --env signing < AuthKey.p8
```

### 3. Windows: SignPath Foundation

- [ ] Read the [terms](https://signpath.org/terms). See "Do we meet the terms?" below.
- [ ] Fill in the team roles in [CODE_SIGNING_POLICY.md](CODE_SIGNING_POLICY.md). Everybody named there needs multi-factor
      authentication on GitHub and SignPath.
- [ ] Apply at [signpath.org/apply](https://signpath.org/apply) with this repository. Expect questions: the form was not
      readable when this page was written, so its fields are not listed here.
- [ ] After the approval, in SignPath: add the trusted build system **GitHub.com** and link it to the project. Create two
      artifact configurations with the slugs `windows-parts` and `windows-setup` from the files in
      [`packaging/signpath`](../packaging/signpath). Create a CI user with an API token, as a *submitter* of both signing
      policies, and name the approvers.
- [ ] Enter the values:

| Name | Kind | Value |
|---|---|---|
| `SIGNPATH_API_TOKEN` | secret, in `signing` | the token of the CI user |
| `SIGNPATH_PROJECT_SLUG` | repository variable | the project's slug |
| `SIGNPATH_POLICY_SLUG` | repository variable | first the slug of the test policy, later the release policy |
| `SIGNPATH_ORGANIZATION_ID` | **repository variable**, enter it last | the organization's ID; it switches Windows signing on |

### 4. First signed build

- [ ] Actions → Release → *Run workflow* on `main` with **sign** ticked. It makes no release. Approve the two SignPath
      requests when they arrive, each within 2.5 hours.
- [ ] Download the artifacts and open both installers on machines that never had them.
- [ ] Set `SIGNPATH_POLICY_SLUG` to the release policy. A tag build accepts only a signature that Windows trusts.
- [ ] Publish the policy and the texts under "Drafts" below, in the same pull request.

To switch signing off again, delete `APPLE_TEAM_ID` or `SIGNPATH_ORGANIZATION_ID`.

## How it works

- **When:** tags, and manual runs with *sign* ticked. Never pull requests. If a variable says an account exists but a
  secret is missing or wrong, the run fails; it does not fall back to an unsigned file.
- **macOS** ([`java/dmg.sh`](../java/dmg.sh)): the certificate goes into a keychain made for this one build
  ([`keychain.sh`](../java/distribution/macos/keychain.sh)), which is always deleted afterwards. The app, the window's
  library and the two macOS libraries inside the JNA jar are signed (Apple looks into jars). Apple notarizes the disk
  image, the ticket is stapled to it, and `stapler` and `spctl` check the result.
- **Windows** ([`java/setup.sh`](../java/setup.sh)): nothing inside a finished NSIS installer can be signed, so there are
  two requests: first the launcher and the uninstaller, then the installer built with them. The test job checks all
  three signatures after a real installation.
- SignPath accepts open source builds only if every job before the signature ran on GitHub's machines. With Windows
  signing on, the macOS library is therefore built on GitHub's Mac instead of our M4 Pro. The disk image still is on ours.
- `SHA256SUMS` is made last, from the signed and stapled files.

## Do we meet the terms?

As read on 24 December 2026. SignPath Foundation decides, not this table.

| SignPath asks for | State |
|---|---|
| OSI-approved licences for everything, nothing proprietary | Apache-2.0; Jackson, JNA (used under Apache-2.0), Plotly.js and webview (MIT), NSIS (zlib). No Java runtime and no WebView2 runtime is shipped. The launcher and `webview.dll` contain Microsoft's C runtime, linked statically: **ask SignPath** whether they count it as a system library. |
| only own files are signed | yes: `webview.dll` and JNA's libraries stay unsigned. SignPath allows that, but may ask for more coverage later. |
| product name and version in every signed file | yes, checked by the artifact configurations |
| released before, documented, maintained | 0.1.0 and 0.2.0, with a user guide |
| uninstaller, system changes announced | yes; the `PATH` entry is a choice in the setup |
| no scanning for or using security holes | yes: it is a profiler |
| built from source by a verifiable build | yes, on GitHub's machines up to the signature |
| policy on the home page and the download pages, roles, multi-factor authentication, reviews | **open**, see the checklist |

## Not tested without the accounts

- Apple's notarization, stapling, and Gatekeeper's answer to the notarized app.
- SignPath's requests, their approval, and whether it accepts the artifact configurations and the build's origin.
- The environment `signing`, and that Windows trusts the final files.

## Drafts, for when signing works

Until then the README and the release notes keep their warnings. Change each system only after its first signed release.

**README**, instead of "The packages are not signed with a certificate …":

> The macOS disk image is signed and notarized by Apple. The Windows setup is signed; Windows shows "SignPath Foundation"
> as its publisher ([code signing policy](CODE_SIGNING_POLICY.md)). SmartScreen may still warn about a new version until
> enough people have used it: check the publisher, then choose **More info → Run anyway**. The other packages are not
> signed; for a `.tar.gz` downloaded with a browser on macOS, run
> `xattr -dr com.apple.quarantine tornado-perf-<version>`.

**README**, a new section:

> ## Code signing policy
>
> Free code signing provided by [SignPath.io](https://about.signpath.io), certificate by
> [SignPath Foundation](https://signpath.org). See the [code signing policy](CODE_SIGNING_POLICY.md) for the roles and the
> privacy statement.

(In the README, the links start with `docs/`.)

**Release notes**, instead of "The first start shows a warning":

> **The installers are signed.** macOS opens the app after its usual question about downloaded apps. On Windows, the
> publisher is "SignPath Foundation", which signs open source projects
> ([code signing policy](https://github.com/beehive-lab/tornadovm-perf-toolkit/blob/main/docs/CODE_SIGNING_POLICY.md)).
> SmartScreen may still warn while the new version is little known.
