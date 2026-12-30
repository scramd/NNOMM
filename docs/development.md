# Developing NNOMM

This page is for people who build, test or change NNOMM. Players need only the [README](../README.md) and the [user guide](user-guide.md).

NNOMM is a Kotlin app with Compose Desktop (JVM). It is a fork of [NOMM](https://github.com/Combat787/NOMM) 5.5.0 by Combat787 and is in sync with upstream 5.6.0. The interface, the interactions and the settings are new; NOMM's code is used only where it fits.

## Requirements

- A JDK, version 17 or newer, to start Gradle (Gradle 9.8.2).
- The build downloads the JetBrains JDK 25 toolchain by itself. Packaging and `:composeApp:run` use that toolchain, whatever `JAVA_HOME` is.
- Git.

## Build and run

On Linux, run Gradle through `tools/gradlew-locked`. It is the normal Gradle wrapper with a limit of two parallel builds, for machines with little memory. On Windows use `.\gradlew.bat` with the same tasks. Run the examples from the repository root. Set `NNOMM_HOME` to an isolated folder even in demo mode if you want to keep your window layout unchanged.

```sh
# Build the app and start it with the demo data
tools/gradlew-locked :composeApp:createDistributable
composeApp/build/compose/binaries/main/app/NNOMM/bin/NNOMM --demo     # Linux

# Or start it from Gradle
tools/gradlew-locked :composeApp:run --args=--demo
```

```powershell
# Windows PowerShell
.\gradlew.bat '-PnnommVersion=0.2.0' :composeApp:createDistributable
.\composeApp\build\compose\binaries\main\app\NNOMM\NNOMM.exe --demo
```

Close a running NNOMM before `createDistributable`, or the task cannot replace its files.

### Start options

| Option | Effect |
| --- | --- |
| `--demo` or `NNOMM_DEMO=1` | Demo mode: the invented data of the design mock, fake downloads, no work on mods or the game folder. Window size and pane widths are still saved. |
| `--kit` | The component gallery (also in demo mode). |
| `NNOMM_HOME=<folder>` | Use this folder for settings and the mod store, in place of `%APPDATA%\NNOMM` or `$XDG_CONFIG_HOME/NNOMM` (`~/.config/NNOMM`). |
| `NNOMM_SANDBOX_LAUNCHER=<absolute path to test executable>` | Play runs this file instead of opening a Steam URI. NNOMM checks the location of the settings home, **not** the executable. |

Without `--demo`, `--kit` or `NNOMM_DEMO=1`, NNOMM runs in real mode: persistent settings, the real registry and real file operations. Set up a sandbox first (next section).

### Never use your real game folder

**`NNOMM_HOME` does not disable Steam discovery or redirect Play.** A fresh home can find the real installation. Without a launcher override, Play asks Steam to start its own installation even if you selected a test folder.

Close any running NNOMM first. In a separate shell, create a fresh home and an empty game folder under your user's `nnomm-sandbox`. These examples point the launcher at the empty file to prevent a Steam launch. They are for folder checks only.

```sh
# Linux
mkdir -p "$HOME/nnomm-sandbox"
root=$(mktemp -d "$HOME/nnomm-sandbox/check.XXXXXX") || exit 1
export NNOMM_HOME="$root/home"
export NNOMM_SANDBOX_LAUNCHER="$root/game/NuclearOption.exe"
mkdir "$NNOMM_HOME" "$root/game" && touch "$NNOMM_SANDBOX_LAUNCHER" &&
  composeApp/build/compose/binaries/main/app/NNOMM/bin/NNOMM
```

```powershell
# Windows PowerShell
$root = Join-Path "$HOME\nnomm-sandbox" ([guid]::NewGuid().ToString())
$env:NNOMM_HOME = Join-Path $root 'home'
$env:NNOMM_SANDBOX_LAUNCHER = Join-Path $root 'game\NuclearOption.exe'
New-Item -ItemType Directory -Path $env:NNOMM_HOME, "$root\game" -Force
New-Item -ItemType File -Path $env:NNOMM_SANDBOX_LAUNCHER
.\composeApp\build\compose\binaries\main\app\NNOMM\NNOMM.exe
```

1. On first start, use **Choose another folder** (or **Choose folder**). Select the new `game` folder. Check the displayed path **before** choosing **Open my Library** or **Look for mods first**. Both confirm takeover.
2. Before edits or agent access, check the selected folder in Settings. Do not select or take over a real installation.
3. **Do not press Play or grant Launch game with an empty file.** For launch tests, use a runnable test executable or a disposable game copy. Set `NNOMM_SANDBOX_LAUNCHER` to its absolute path before starting NNOMM. Verify both the target and the selected game folder. The override bypasses Steam, so this cannot test Steam integration.
4. Close the test shell when done. For [agent checks](agent-access.md), the CLI needs the same `NNOMM_HOME` as the manager. The launcher override does not isolate process detection or Stop game.

## Tests

Run the normal suites locally on Windows and Linux from the same revision. Do not wait for a GitHub build to find platform differences. The release workflow tests only on Ubuntu.

Close Nuclear Option first. Run only one core suite at a time on each machine. The process detection tests start a child using the test JDK, not the game. Other tests can see that child as a running game.

```sh
# Normal tests: core and UI
tools/gradlew-locked --no-daemon :core:test :composeApp:jvmTest

# Exhaustive crash runs (slow)
tools/gradlew-locked --no-daemon :core:crashTests

# Time the Library, profile switches and takeover on an idle machine
tools/gradlew-locked --no-daemon :core:performanceTests --rerun

# Check formatting. Use :core:spotlessApply separately to rewrite files.
tools/gradlew-locked :core:spotlessCheck
```

Windows PowerShell: quote the full version property. Use `--continue` to run the independent UI tests even if a core test fails. Gradle still reports a failed build if either suite fails.

```powershell
.\gradlew.bat --no-daemon --continue '-PnnommVersion=0.2.0' :core:test :composeApp:jvmTest
.\gradlew.bat --no-daemon '-PnnommVersion=0.2.0' :core:crashTests
.\gradlew.bat --no-daemon '-PnnommVersion=0.2.0' :core:performanceTests --rerun
```

Normal tests include focused recovery cases. Run the separate crash tests before a release and after changes to disk writes, recovery or the loader. Disk tests force writes to disk. A memory-backed `java.io.tmpdir` makes them faster. Run the performance tests separately to check the time budgets without other builds competing for resources. `--rerun` forces fresh measurements.

Check the reports under `core/build/reports/tests/<task>/` and `composeApp/build/reports/tests/jvmTest/` for failures **and skips**. See [dated results](../design/STATUS.md). The UI tests exercise Compose scenes and application state, not the packaged window or Steam.

Two recovery tests need a real move between file systems. They try `/dev/shm` and the system temporary folder. If neither is on a different volume from the test game, Gradle reports both tests as skipped. Set `NNOMM_TEST_OTHER_VOLUME` to an existing writable folder on a second volume to run them. An invalid override fails the tests. Confirm that these tests ran on at least one machine before a release.

### Test the packaged agent client

By default, `AgentBatchTest` calls the CLI in process. To test the actual launcher, build `:composeApp:createDistributable` first. Point `NNOMM_TEST_CLIENT` at that executable and force the test to run again. The test supplies its own temporary home and game fixture. Do not start a live session.

```sh
NNOMM_TEST_CLIENT="$PWD/composeApp/build/compose/binaries/main/app/NNOMM/bin/NNOMM" \
  tools/gradlew-locked --no-daemon :core:test --tests nnomm.core.AgentBatchTest --rerun-tasks
```

For PowerShell and manual checks, see [Temporary agent access on Windows](../design/WINDOWS-CHECKS.md#temporary-agent-access).

### Screen renders

```sh
tools/gradlew-locked :composeApp:renderShots   # renders to composeApp/build/shots/
tools/compare-shots                            # mock left, app right, in composeApp/build/shots/compare/
```

`renderShots` draws named states of the app in demo mode without a window. Set `NNOMM_SHOTS` to a comma-separated list of name prefixes to render just those screens. For the current Library, Updates, Import and troubleshooting pictures, use `library-needs-dark-1360,06-library-updates,13-import,15-troubleshoot`. Inspect the PNGs before copying them into `docs/images/`. The Browse picture is a screenshot of the real app on Windows.

## Windows installer

```powershell
$node = (Get-Command node.exe).Source
.\gradlew.bat ':composeApp:packageMsi' '-PnnommVersion=0.2.0' "-Pcompose.electronBuilder.nodePath=$node"
```

It needs Node.js 18 or newer with npm beside `node.exe`. After a version change, delete `composeApp/build/compose/binaries/main/msi` and run it with `--rerun-tasks`, or the old package is kept.

## Releases

The plan for **0.2.0** is one normal release: Windows stable, [Linux support in beta](linux.md). That describes platform maturity, not two update channels. Linux users will not need **Get test versions of NNOMM** for this release.

- The [release workflow](../.github/workflows/release.yaml) takes one version for both platforms. A normal tag such as `v0.2.0` selects `latest.yml` and `latest-linux.yml`. A tag such as `v0.2.0-beta.1` selects `beta.yml` and `beta-linux.yml` and publishes a pre-release.
- With test versions on, the updater considers both normal and test releases in the feed. A normal version ranks above its own betas. Automatic installation depends on package support. Windows portable and ZIP builds require manual updates.
- The workflow runs normal core and UI tests on Ubuntu, then builds packages on Ubuntu and Windows. Packaging is not a Windows test run. A manual **Run workflow** trial produces artifacts, not a published release, release notes or update metadata. Pushing a valid release tag triggers publication. Obtain the owner’s approval first. See [release approval](../AGENTS.md#releases).
- For local checks pass the version explicitly, for example `tools/gradlew-locked -PnnommVersion=0.2.0 :composeApp:packageReleaseDeb`. The local default is `0.1.2`, not the planned version. Windows packages and RPM use the numeric part. Check the full app version in **About and updates**.

### Platform checks

Use the [Windows checklist](../design/WINDOWS-CHECKS.md). On Linux, check both native and Proton layouts, Steam discovery, loader installation and removal, Play without mods and restoration after exit. Check external process detection and deferred changes. Verify library access and process visibility inside Flatpak, update support for each package tested and the packaged CLI. `LinuxSupportTest` uses fixtures, not a running Steam installation. Record real Steam checks separately from sandbox runs. Leave them unverified if no isolated Steam test environment is available.

## How the code is organised

| Module | Contents |
| --- | --- |
| `:core` | Kotlin/JVM, **no Compose dependency** (a Compose import fails the build). Domain model, `AppStore` and its actions, all rules (filters, search, problems, updates, packs, the broken-mod test), settings, downloads, disk and network work. |
| `:composeApp` | Compose Desktop app: window, theme, NNOMM's own component kit (no Material), screens, dialogs, the render harness. |

The UI collects `store.state` and calls store actions. Actions return at once; slow work runs on `Dispatchers.IO`. Disk changes run through a queue. Game-folder recovery works per entry, not as one transaction for the whole profile.

## Documents

| Document | What it says |
| --- | --- |
| [`AGENTS.md`](../AGENTS.md) | Fixed decisions, limits, review rules, build notes, and how to merge upstream NOMM. |
| [`design/DESIGN.md`](../design/DESIGN.md) | What to build: direction, colours and type, structure, model, screens. |
| [`design/mock/`](../design/mock/) | UI reference, not the live settings source. [Do not regenerate settings from the mock](../core/README.md#io-and-settings). |
| [`design/ARCHITECTURE.md`](../design/ARCHITECTURE.md) | Modules, packages, state and threads, disk layout, modes, render harness. |
| [`design/STATUS.md`](../design/STATUS.md) | What works, known limits, differences from the mock, decisions made without the owner. |
| [`composeApp/COMPONENT-KIT.md`](../composeApp/COMPONENT-KIT.md) | The component kit. |
| [Agent access](agent-access.md) | Session scope, permissions, CLI commands and troubleshooting. |
| [`core/README.md`](../core/README.md) | The core's API for the UI. |
| [`core/IO.md`](../core/IO.md) | File ownership, recovery and the rules for the game folder. |
| [`design/WINDOWS-CHECKS.md`](../design/WINDOWS-CHECKS.md), [`design/WINDOWS-RESULTS.md`](../design/WINDOWS-RESULTS.md) | Checks that need Windows, and the results of the first Windows run. |
| [`design/SHELL-INTEGRATION.md`](../design/SHELL-INTEGRATION.md) | How the UI shell works: navigation, the panel host, overlays, downloads, toasts, keyboard and file routing. |

## Data sources

- **Registry:** [NOMNOM](https://github.com/KopterBuzz/NOMNOM), `https://kopterbuzz.github.io/NOMNOM/manifest/manifest.json`.
- **Sizes and dates:** a HEAD request on each version's download address, asked once and kept.
- **Release notes:** `https://github.com/<owner>/<repo>/releases.atom`, no account needed. Do not use the GitHub API without a token (60 requests per hour).

## Licence

MIT, see [LICENSE](../LICENSE). Keep the credits to NOMM (Combat787) and the NOMNOM registry (KopterBuzz).
