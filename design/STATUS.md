# NNOMM status

## 2026-12-30: development branch

The published 0.1.2-beta.1 is a test release on both platforms. **0.2.0 is planned, not published.** The plan is one normal release with Windows stable and [Linux support in beta](../docs/linux.md). Linux users will not need the test update channel. The development branch adds native Linux support alongside Proton and [temporary agent access](../docs/agent-access.md).

Local checks on the development branch:

| Platform | Normal core tests | Compose UI | Crash tests | Performance tests |
| --- | --- | --- | --- | --- |
| Linux | 530 passed | 80 passed | 10 passed | 3 passed |
| Windows | 528 passed, 2 skipped | 80 passed | 10 passed | 3 passed |

The Windows machine had one writable volume. Both cross-volume recovery tests passed on Linux. The Windows tests now start a controlled child process rather than a shell script. They exercise a real write denial on a temporary folder. The [first Windows results](WINDOWS-RESULTS.md) describe the old fixtures.

On both platforms the loader tests covered 1,792 cases with manual file changes and 2,600 cases with a second interruption during recovery. The Linux run used a memory-backed temporary folder for the core and crash tests. The Windows run used NTFS.

Recovery tests read the paths from the JSON journal and check that the requested interruption occurred. The previous Windows config test could pass without an interruption. Undo tests advance a clock instead of waiting for a deadline. The normal suite checks the results of Library operations. Only the separate performance suite enforces time budgets.

The UI tests send key and pointer events to Compose scenes. They exposed a focus bug: Library shortcuts could require a click on a row first. The shell and table now track focus separately. The tests check that shortcuts work after a control disappears and that pressing Tab immediately followed by Delete does not uninstall a mod when focus has moved to a button.

These checks do not prove that the packaged window routes keys correctly or that Steam starts the right game. See [test commands and platform checks](../docs/development.md#tests).

## What works

- **Screens:** the window with its own title bar, sidebar, Play box, command search (Ctrl K), light and dark theme, narrow layout; Browse (registry, filters, search with match reasons, grid and list, the three rows on top, the state button per mod); Library (table, quick filters, selection and bulk actions, problem badges with fixes, Undo, keyboard, Add from a file, file drop); the mod panel (About, Readme from the GitHub repository, What's new from the release feed, Needs, per-profile switches and versions); Settings (search, profile selector, per-profile values, danger zone); dialogs (command search, pack import and update, new profile, share, rename, licences, the broken-mod test); first start, empty, loading and offline states; the download queue. Servers says "Coming later".
- **Real data and files:** the NOMNOM registry with a saved copy for offline use, sizes and dates from HEAD requests, release notes from `releases.atom`, readmes from raw.githubusercontent.com, tag cleaning; verified downloads, one stored copy per version, per-profile versions, packs (share, import with preview, follow an address), the mod loader installed when the first mod is turned on, Play through Steam and Play without mods.
- **The player's files:** first start previews the selected folder. Confirming takeover copies existing mods without changing the game folder. Play can apply mods, install the loader and set the BepInEx console preference. Play without mods temporarily changes the loader configuration. Deferred changes can apply on observed exit. The journal recovers each entry separately, not the whole profile at once. See [file safety](../core/IO.md).
- **Remove all mods:** removes every mod from the Library and every profile, including local and taken-over mods. It keeps profiles, settings and stored copies. Only unchanged loader files owned by this NNOMM home are eligible for removal.

## Upstream NOMM

NNOMM started at upstream NOMM 5.5.0 and is merged with upstream 5.6.0 (`8786356`, merge `249c469`), without its tag. Its changes were carried over by hand where they apply: an update keeps a mod's disabled state, download progress and Cancel, and the Flatpak settings. NNOMM keeps its own version and changelog. How to sync next time: the "Syncing with upstream NOMM" section in `AGENTS.md`.

## November 2026 review and test history

The first version was checked on Linux in a sandbox and then on Windows 11 against game copies. The [first Windows run](WINDOWS-RESULTS.md) on 2026-11-12 recorded 385 of 405 core tests passing and all 24 UI tests passing. The owner reported normal Windows use including Steam Play from 2026-11-13. On 2026-11-15 the Linux record was 449 normal core tests, 11 separate crash tests and 41 UI tests passing. These results refer to the builds tested then.

The first two test releases were 0.1.0-beta.1 on 2026-11-15 and 0.1.2-beta.1 on 2026-11-22.

Every part was reviewed by an Opus agent and a Sol agent, then fixed, several rounds deep: the core, the kit, each page, the real IO (five safety reviews), two acceptance checks against the owner's requirements, and closing checks of each later fix round. The review notes are in `design/notes/` and the core's `*FIXES*.md` and `REAL-IO-ROUND*.md` files.

The Windows run used another method: run the real app first, change code only where a check fails, one independent review per batch of fixes, then stop. It found nine defects that no test and no earlier review had found, among them an app that did not start. Findings that need two rare events together are listed under "Known limits" and are not worked on.

## Known limits

The November 2026 review recorded the following limits. Use the [Windows checklist](WINDOWS-CHECKS.md) for a new build, not the old results as proof of coverage.

- Loader changes recheck each file before its rename; another program can still change it in the instant between the check and rename. See `core/IO.md`.

- The November Windows run did not verify automatic updates, an install for all users, display scaling other than 100 %, a second Steam library, settings and game on different drives, file drop, or unusual Doorstop and interrupted loader cases.
- A hostile 7z file can make the unpacker use much memory before NNOMM's size limit applies. Registry downloads are checked against the registry's hash first.
- A game version with a letter at its end (for example `0.35.0b`) shows as unknown; NNOMM then compares with the newest game version the registry names.
- NNOMM and NOMM both register the `.nommpack` file type. The program installed last owns it, and uninstalling that program leaves the file type without a program until the other one is repaired.
- Repair of the mod loader works only for BepInEx 5.4.23.4. A game folder with another version (5.4.23.5 was seen in a real install) is used as it is.
- When a mod change fails because of a locked file or a junction, a toast names the mod, but the Problems filter of the Library still shows 0.
- Arrow keys of the number pad do not move a selection.
- The current import dialog blocks import until the registry is ready. Losing the connection during an import is a separate case.
- Loose files taken over from the game folder are not later matched to registry mods.
- The broken-mod test assumes one cause; two mods that only fail together give an inconclusive result.
- On Windows and Proton, Play without mods temporarily edits `doorstop_config.ini`. A pending restore can block Play for that folder. Repair skips the INI while restoration is pending. See [Doorstop settings](../core/IO.md#doorstop-settings).

## Linux packaging checks

- Flatpak uses `org.freedesktop.Platform` / `org.freedesktop.Sdk` 24.08.
  Nucleus 2.5.18's `FlatpakSettings.finishArgs` adds network, home and
  `xdg-data/Steam` access to its defaults, plus an explicit grant for Flatpak Steam's
  `~/.var/app/com.valvesoftware.Steam` library. Home access alone excludes
  `~/.var/app`. Other libraries outside these grants need a separate filesystem grant.
  Build and start the package with `flatpak-builder`; no release or tag is needed.
  Check registry/download access, game-folder selection and both native and Flatpak
  Steam libraries. Check process detection inside the sandbox: `ProcessHandle` may
  not see the native or Proton game process, so the close-the-game guards
  and the Play-without-mods wait may not work. The November record did not
  establish that the package ran successfully.

## November 2026 closing fixes

- A recorded recovery rollback accepts a missing previous copy as an already completed move;
  a later player deletion cannot leave recovery pending forever.
- Without the detection DLL, changed or foreign loader binaries (`winhttp.dll` or
  files under `BepInEx/core`) block Install and Play before launch. Foreign-file
  guidance does not blame the player. A present incomplete loader with changed
  binaries still allows mod placement and Play, with one warning per game folder
  per app session; NNOMM adds no loader files. An edited or foreign INI alone permits
  Install and stays untouched. Repair without the detection DLL offers Install only
  if no loader files remain except unchanged files this home owns; otherwise it
  refuses the unidentified loader. Complete unowned BepInEx 5.4.23.4 stays usable.
- Interrupted loader installs recover before Play, mod actions and Retry apply the
  changed/foreign binary guards. A failed recovery keeps recovery-specific guidance;
  the guards apply again once recovery finishes. A present loader that allows resume
  gets its missing files even beside extra unknown core files, which stay unchanged.
  A complete loader is never downloaded again after a mod recovery, so Play works
  offline; an install that recovery completes is announced like a normal install, and
  recovering an interrupted Repair of a complete loader announces nothing.
- Immediate download Retry replaces a cancelled transfer during its cleanup. Cancelled
  return handover deletes staging; tests await worker cleanup before deleting fixtures.
- Responses without Content-Length show an indeterminate download bar and “Downloading”.
  The bar uses the kit's loading animation and respects reduced motion.

## Differences from the mock

- No Servers page content, join helper or server settings in this version (agreed).
- The mod panel has a fourth tab, **Readme**, between About and What's new (owner's request, 2026-11-14): the GitHub readme, because most registry descriptions are short. The mock has no picture of it; `renderShots` draws `readme-*` with the demo readme. It draws headings, paragraphs with bold, italic, code and links, lists, quotes and GitHub alerts, code blocks, tables, rules, `<details>` sections (closed, as on GitHub) and pictures, including moving GIFs. Code and tables with more than three columns scroll sideways, with a fade and a scrollbar. Layout HTML is reduced to its content (only centring is kept), badges are left out (a badge with a link keeps the link as text), and a first heading that repeats the mod's name is not shown twice. Pictures load when they come into view and let go of their pixels when they leave; pictures over 25 million pixels (moving: 4 million) are not drawn. A GIF plays only while it is on screen, the window is not minimised and the game does not run; it keeps its own repeat count. Not drawn: SVG pictures (their alt text shows), videos (GitHub's bare video links and `<video>` become a "Watch the video" link), syntax colours, task lists, footnotes, `colspan`. Links inside the readme to its own sections open the GitHub page. Tests: `ReadmeParserTest`, `ReadmeParserVideoAndBadgeTest`, `ReadmeLoadTest`, `RealReadmesTest`. Measured on bram (software rendering, no GPU): one visible GIF costs about 50-60 % of one core and memory stays flat; with no GIF in view, or the window minimised, the app is idle.
- The sidebar, the Browse filters, the mod panel and the Settings section list can be resized by dragging their inner edge (owner's request, 2026-11-13); a double-click on the edge restores the mock's width. Widths are kept in `window.properties`. The page between them keeps at least 480 px, the Browse results 300 px; a pane gives way first when the window is too small. The narrow layouts keep their fixed widths.
- Font shaping and line wrapping differ slightly from Chromium in some pictures; Browse strips leave room for their scrollbar.
- Safety texts are longer than the mock where the real behaviour needs saying: ownership and recovery notices, "Remove all mods" (all mods leave the Library, stored copies stay), storage numbers.
- Pack previews can show several bundled-file warnings and the pack's mod settings switch.
- Linux uses Swing file choosers; saving over a file asks first and keeps the previous pack.
- The drop layer uses real file drops, without the mock's simulation buttons.

## Decisions recorded without the owner in November 2026

Each can be changed later.

- Servers settings keep only "Show Servers in the sidebar"; the Servers page says "A list of dedicated servers comes in a later version of NNOMM." Other option: no Servers tab until the page exists.
- The installer's publisher is "NNOMM".
- When the game version cannot be read, "Made for" marks compare with the newest game version the registry names.
- Installing the mod loader shows "Installed the mod loader BepInEx 5.4.23.4. Mods need it to run."
- An older version that the registry no longer has is shown as not available; it is never replaced by another download.
- Superseded: the original removal design left local, taken-over and unknown-origin mods in the Library, turned off. See [current behaviour](#what-works).
- A replaced pack file is kept beside the new one, without automatic deletion.
- Bundled files in a pack start switched off.
- Hiding profiles selects Default at once; the game folder follows at the next mod action or Play.
- First start without a found game says "Choose your game folder".
- Tags are shown in sentence case; acronyms and all-capital tags keep their case.
