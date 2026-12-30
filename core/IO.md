# Real IO and player-file safety

`RealRuntime.open()` owns the real ports. Await `shutdown()` before exit. AppStore
drains its disk queue and flushes state before the runtime stops its watchers and
HTTP client. Core has no Compose dependency or Steam sign-in.

## Private files

`NNOMM_HOME`, or NNOMM's platform settings directory, contains state, settings,
registry, HEAD and release-note caches. NOMM's settings are not used. Payloads live
in the configured store, once per id/version. Generations invalidate repaired
payloads. `hashes/<id>/<version>.json` records payload file hashes at storage time.
Game copies are independent files.

JSON writes force a sibling temporary file before rename and attempt directory
fsync. Windows does not support directory channels. Valid previous JSON is kept
as `.bak`. Unreadable primary and backup stop loading rather than reset state.

## Temporary agent sessions

The open manager keeps its home lock. `AgentTransport` listens on IPv4 loopback
and publishes the port and a session credential in the owner-only file
`<settings folder>/.agent-session`. The client reads it from the same home.
Never log, copy or request this file. Any program running as that user can
use the grant. Copied instructions include the launcher path and expiry,
not the credential or a custom `NNOMM_HOME`.

Stop closes the listener and attempts to remove the file. The next real startup
clears stale session data after taking the lock. The UI keeps up to 30 activity
summaries in memory after Stop. No second runtime or manager window is needed.
See [agent access](../docs/agent-access.md) for permissions and failure handling.

## Apply model

Apply compares placed entries with the requested profile's id/version pairs and
store generations. It leaves unchanged entries, BepInEx logs, cache, config and
unknown entries alone. Profile-owned config transitions remain a separate snapshot
operation when the player explicitly switches config ownership/profile.

Each changed entry is copied into staging, then promoted by rename through its own
journal. Final swap staging is a hidden sibling of BepInEx, outside plugin scanning.
Portable path lengths are checked against the actual game destination. Removing
an entry renames it out first. Other entries can proceed if one entry fails.
`AppState.applyProblems` supplies mod problem messages and notices explain failures.
A missing wanted payload leaves its current placement intact. Add-ons wait for a
placed parent. Child files are captured before parents move, and NNOMM tracks and
removes empty ancestor folders it created.

Before removal/replacement, player-created and edited files are compared with the
stored payload hashes and saved under `player-files/<profile>/<mod>`. The saved set
mirrors the most recent removal: deleted extras are not reintroduced. Saved extra
files return with their profile. Each placed entry records its profile owner, so
partial applies cannot misattribute player files on the next retry. Profile changes
are entry changes even when both profiles use the same version. Edited shipped
files also return with the same stored generation, including after switching to
another version and back. `player-edits/<profile>/<mod>/<version>/<generation-hash>`
keeps these edits separate from the current extra-file set. Explicit Repair uses shipped files again, while
keeping edited files aside with a notice giving their location. Unchanged shipped
files do not get copied to normal apply recovery.

## Recovery and startup

Home journals live in `transactions/`; entry swaps use `game-transactions/`.
Preparation is journaled before copying, including partial staging copies. Recovery
persists its direction before restoring targets or deleting staging. Repeated
recovery cannot mistake its own rollback for promotion. IO failure recovers only
the initiating call's journal. A recovered commit counts as committed, even if the
original operation encountered a cleanup error. Unfinished game journals prevent
publication of stale aggregate ownership.
Home-only journals recover during startup. Journals with game targets wait for the
game to close. `inspect()` reads only. `AppState.gameIoPending` exposes deferred
startup work, with a notice. A completed but empty library can open during play;
adoption waits until exit. First-start confirmation still controls initial takeover.

A promoted target rolls forward. Recovery never deletes an existing target to put
an older copy back: a conflicting target moves to recovery first. Previous copies
from interrupted promotions are also retained. Legacy multi-target batches can
recover to a mixture of promoted and unpromoted targets; this is not a global
all-or-nothing game transaction. Fault tests simulate process interruption, not
physical power loss or Windows locks.

Recovery indexes record target, time and reason. Normal player-file recovery paths
identify profile and mod. Game recovery copies live in `.nnomm/recovery` in the game root, on the same drive
as the files they protect. Home indexes list these paths. External-store recovery
also stays on its target drive. Recovery failure becomes a notice and pending
state; each other journal is still considered. Recovery copies are never pruned
merely to meet a storage cap. Beyond 100 copies or 256 MiB a notice directs the
player to Clear in Settings. Current kept
player files are separate from those historical copies. Storage usage includes
recovery and player files. Clear deletes unreferenced payloads and recovery copies
whose bytes also exist elsewhere; it retains unique recovery files. This can leave
Clear with less space to free than total recovery usage.

Takeover copies existing mods without changing game files. Placement names,
including loose files, are retained. Private adoption records are scoped to the
canonical game folder, with the full canonical path checked inside the private
record. Older adoption files without that path require takeover again. A game ownership record without this home's adoption
record cannot authorize removal. Adoption merges versions and preserves existing
profile associations. Missing ownership after a previous apply requires explicit takeover; the notice
has a Take over action. Automatic takeover requires both no game record and no
private adoption. Repeated takeover skips entries this home owns. Disabled NOMM
mods retain placement-name hints but are not recorded as placed. Explicit takeover
creates a new ownership epoch, superseding a foreign home's identities; entry
commits carry that epoch, including across a crash before adoption publication.
Game exit alone does not force an apply. Play with mods on can install a missing loader.

## Store, packs and transfers

AppStore registers Undo protection before removing references. Clear runs in the
disk queue and rechecks retention under the store mutex. Recent puts protect even
unreferenced versions of installed ids. Undo checks that saved versions exist
before publishing restored records. Active queued downloads also protect their versions until publication. Recent
put protection is renewed when put finishes. AppStore renews replacement protection
at toast publication; nine seconds cover the entire eight-second Undo toast.

Pack IO uses the runtime's store and HTTP client. Bundled local payload identities
come from a content hash; a selected pack cannot overwrite the id/version supplied
by its author. Existing installed associations are kept. Pack settings use an
allow-list; paths, sources and launch arguments do not travel with packs. Config export uses the selected mods' BepInPlugin GUIDs and the existing conservative
name mapping to find generated `.cfg` files. Unmatched files are omitted. Matching config files travel without redaction;
the allow-list covers NNOMM settings, not the contents of those files. Imported
settings are opt-in and go into a new profile's private snapshot before it is selected;
the normal config ownership transition places them in the game. Existing-profile
imports do not offer settings replacement. Following uses the same bounded ZIP/JSON
reader as file previews and removes its staging files after reading. At startup
`checkPackUpdates()` fetches followed packs independently of the registry schedule.

Preview `problemReport` before copying. It includes the game path, active profile
name, installed mods, versions and problems, and up to 16 KiB of NNOMM logs and
64 KiB of BepInEx logs. Redact personal information before sharing.

Portable names reject traversal, drive paths, reserved Windows names, trailing
spaces/dots, invalid characters, case aliases and symlinks below managed roots.
ZIP, 7z and gzip TAR are supported with extraction limits. Loose DLL imports need
a DOS header and a PE signature at its declared offset. This checks the container,
not whether its code can run. Unsupported RAR
artifacts remain unavailable with a reason.

Downloads trim manifest filenames and clean failed staging, including cancellation at
the return to the caller. Unknown response sizes report indeterminate progress. Transfers retry up to
three times, except HTTP 4xx. HTTPS is required for external addresses; loopback
HTTP is permitted for offline fixtures. Redirect destinations are checked before
following them. Text responses are bounded to 16 MiB. Successful official registry
reads have a separate cache and take precedence over third-party entries if the
official source later fails. Failed HEAD metadata is retried after five minutes.

## Launch and platform limits

Steam discovery checks the Windows registry or Linux Steam roots (native,
Flatpak and Snap), plus library paths. On Linux, `NuclearOption.x86_64` means
native and `NuclearOption.exe` means Proton. If both exist, NNOMM prefers the
newer file, then the host platform on a tie. Play normally opens a Steam URI,
not the selected executable. See [sandbox setup](../docs/development.md#never-use-your-real-game-folder).

Play can apply mods, install the loader and set the BepInEx console preference.
Play without mods temporarily disables the loader in `run_bepinex.sh` (native)
or `doorstop_config.ini` (Windows and Proton). The launcher records original
bytes for restoration on observed exit or recovery. See [Linux setup](../docs/linux.md)
for Steam launch options and removal of the native script.

### Doorstop settings

Doorstop 4 reads `enabled` (default true) and `target_assembly` (default
`Doorstop.dll`) from the first case-insensitive `[General]` section. Sectionless
keys do not count. Headers with inner spaces or a trailing comment count; the
section name ends at the last `]`. A line starting with `[` without a closing
`]` is a key line, not a section boundary. Trimming follows Wine PROFILE_isspaceW:
U+0009–U+000D, U+001A and space.
A missing target DLL disables Doorstop itself. A present enabled value is on only
when it equals `true` (case-insensitive, after trimming that whitespace and removing
matched quotes). Other present values, including empty and numeric values, are off;
a missing key or a key without `=` defaults to true.
These rules were checked read-only against UnityDoorstop v4.0.0/v4.3.0
`src/windows/config.c`, v4.3.0 `entrypoint.c`, and Wine's `dlls/kernel32/profile.c`.
Native Windows behaviour remains a platform check.

The line editor splits only CRLF, LF and CR, preserving individual line endings.
Byte 0x85 in a comment is ordinary data. UTF-16 LE/BE files with a BOM are decoded
and re-encoded with the same BOM and byte order. Malformed UTF-16 (odd length or
unpaired surrogates) is refused before editing or replacing loader files; the
message asks the player to restore a valid copy. Other files use ISO-8859-1 as a
byte-preserving mapping, including UTF-8 and its optional BOM.

Play without mods changes the first `[General]` and, if present, the first
`[UnityDoorstop]` section to `enabled = false`. The first matching key, including a
bare key without `=`, is replaced. A missing key is added directly after its header.
With neither section, `[General]` is inserted at the top after any BOM. Other sections
and duplicate later sections stay unchanged. Decoding and construction of the
disabled bytes finish before any restore record is written. The original bytes are saved durably as base64 in
one record under `doorstop-restores/`, keyed by canonical game folder, before mutation.
Legacy single `doorstop-restore.json` byte/text records migrate once their recorded
folder exists and can be canonicalised. Until then the legacy path stays intact;
lookups compare the records' current canonical paths, including symlink aliases;
several folders can have pending restores without replacing each other.
Restoration waits for observed exit; startup while the game runs defers it. Startup
with the game closed, a failed edit, or a failed launch restores the exact bytes.
Legacy records containing only `text` still restore using the previous byte mapping.
Restore failure never stops startup or leaves the launcher marked running after
exit. The durable record stays pending; NNOMM retries every three seconds while
the game is closed, at startup and before the next Play. Play refuses to continue
if that retry fails for the selected game folder. A locked restore in another
folder does not block Play. One notice per unresolved failure with evidence that
the INI changed names the affected folder(s) and asks the player to close programs
using them. A missing game folder is never recreated: its
restore record stays pending,
without a write, until the folder returns. This also covers unmounted Steam
libraries. Play in another folder retains the missing folder's record. Restore
writes never create parent directories. If the current INI already equals the
saved bytes, the record is cleared without rewriting the INI. Thus a refused
write that left the original intact does not block normal Play.
If a refused edit also prevents reading the INI, retain the record silently until
a comparison is possible. Never claim that mods were turned off without evidence
of changed bytes. An edit failure retains its original cause and attaches any failed rollback as a
suppressed exception; Play uses loader access, lock or free-space guidance.

Loader Repair accepts only detected BepInEx 5.4.23.4. Unknown/different versions
are refused. A config is healthy if its first `[General]` has a nonempty `target_assembly`;
missing `enabled` is healthy and left alone. A present enabled value other than true in a healthy
file is set true unless a without-mods restore is pending for this game folder.
Without a pending restore, an unhealthy file is replaced with the shipped default,
with the exact current INI kept in transaction recovery under `.nnomm/recovery`
in the game folder and a result notice explaining that. Without a pending restore, a currently unreadable
file fails before any replacement, with instructions to close programs using it.
When Repair needs to change the INI, it places that replacement first in the
loader batch: a refused INI move fails before any loader file is promoted.
Before the batch, Install and Repair durably write a pending ownership record under
`loader-pending/` in this home's private storage. Its key is the SHA-256 of the
canonical game path; the record also checks that full path. It lists only selected
replacement targets and each staged source's SHA-256. Existing files that are not
selected for replacement are never claimed, even when their bytes match the archive.
Ownership requires durable promotion evidence as well as matching bytes. Loader batches
ask `replaceTrees` to write a promotion report; its path is journaled and recovery
replays it before deleting the journal. Other callers retain their existing commit
and rollback behaviour. A prepared/refused batch claims nothing, even if the player
later installs identical official files. A thrown loader call settles only its
promoted entries. Journal failures touching this game folder block loader actions;
unrelated home/store journals do not.

After the batch, ownership publication keeps existing ownership and adds only promoted
targets whose current bytes match their pending hash. Skipping a target during the
batch does not relinquish existing ownership: matching bytes stay owned, and a
failed read keeps ownership and the pending record until verification can finish.
Readable different bytes are relinquished. A confirmed hand replacement after a
crash is still relinquished, even if the player used identical official bytes.
Skipped eligibility checks are journaled as unmoved, separately from those
recovery conflicts. The same verification rule applies to
skipped removals. Repair claims an INI only when
it creates a missing file, or keeps its existing ownership. Rewriting a player's
existing INI never claims it. Changed or missing targets add no ownership and fail
the active operation before a success notice. Unreadable promoted targets stay in
the pending record, unclaimed, and expose pending game IO until a later startup or
loader action can verify them. Recovery needs neither the archive nor staging.
Legacy pending records without promotion evidence cannot authorize new ownership.
Only after the atomic ownership write succeeds is the pending record deleted.
The archive's complete file list is stored in a companion ownership metadata file,
before publishing newly owned names. `loaderComplete` checks those files independently
of DLL detection. Play and mod preparation resume an owned incomplete installation;
Install creates missing files only and preserves existing files, including edits.
An adopted loader with no owned files retains the presence guard.

Uninstall durably records its planned removals before mutation, and records promoted
removals through the same journal evidence. Once a loader file has moved out, removal
recovery commits that removal instead of restoring it over a player's reinstall.
Ownership recovery only drops promoted removal entries; it never deletes game files.
Entries whose removal never started remain owned for Retry. This distinction avoids
leaving rolled-back NNOMM files unowned after a pre-promotion crash. A completed
removal cannot later delete a player's reinstall, including after journal deletion.
Remove all mods uses this same loader removal path.

Startup with the game closed, game exit, and every loader Install, Repair and
Uninstall recover file transactions before settling pending ownership and removals.
Install does this even when BepInEx is already detected. Missing game folders or
failed relevant recovery retain their pending records. Recovery is repeatable.
The archive walk is alphabetical, with any INI replacement promoted first.
The batch has per-file recovery, not global atomicity.
While this folder has a pending restore, Repair skips the INI entirely
(even if missing, unhealthy or unreadable), repairs the other eligible loader
files, and asks the player to close programs using the folder and use Repair
again. It does not change the pending original bytes or claim to have repaired
the INI. Those original bytes remain in the private restore record until restore
succeeds; they are not a new game recovery copy. Repair and restore share a
per-canonical-game-folder lock covering the pending check through Repair's
commit, and restore's record read, INI write and record clear. An in-flight
restore finishes before Repair checks the record. Adopted binaries and other
unowned loader files remain unchanged.
The pinned archive SHA-256 is
`f881201b79da03e513bf97cdf39607ffa7f9e0d31a519b1aeeca8eb60f8309e7`.

Loader crash regression tests reopen the IO object without a downloader after all
files are promoted, both before and after journal deletion. Repeated recovery
publishes ownership from the pending record and Uninstall removes those files
while keeping player files.

Tests use temporary sandboxes and loopback HTTP only. Windows locking, Steam,
Proton process detection and actual game launches still require platform checks;
see `design/WINDOWS-CHECKS.md`.


The console switch is an explicit safe game-folder operation, serialized with other
game writes. It preserves unrelated BepInEx.cfg sections and keeps the previous file
under `console-backups/` before replacing it. Changes while the game runs wait until
Play applies the profile's selected value. Report building is read-only; the log tail
is bounded to 64 KiB and the UI shows the report before copying it.

## Third-round safety boundaries

`applySucceeded` reports full success; false means deferred, refused or partial,
with per-mod details in `applyProblems`. The applied plan starts unknown on every
AppStore open and is cached only after full success. Retry and Play repeat failed
plans. NNOMM launch and apply share AppStore's disk queue. A running-process check
runs again after staging immediately before mutations. An external game launch
can still race this final check; NNOMM cannot lock the game's own startup.

All changed entries and their descendants are checked for symbolic links and
Windows reparse/other entries or entries whose canonical target differs from their
canonical parent plus filename before capture or rename. Deletion walks without
following links. Native Windows junction detection still needs a Windows check.
A missing wanted descendant's payload blocks replacement of its parent subtree.
Missing wanted game folders are changes, even when the record says they are placed.

The home `.lock` file uses an OS lock, released by normal exit or process death.
A second runtime refuses to open the same home. A damaged home journal does not stop
startup; it is set aside with its files retained. Unknown game journals remain pending. Guided-test original switches
and session are durable before game changes and survive close or process death.

Remove all mods removes only unchanged loader files that this home owns.
It does not infer ownership of an adopted loader. Stored mod files are distinct
from Library records: after removal, add a mod again before turning it on.

## Final core safety findings

Game exit recovers authorized journals, then applies only when
`AppState.deferredModChange` is true. Mod actions refused during play or by IO set
and persist that flag; a successful apply clears it. An unknown in-memory applied
plan after restart does not authorize any game write. The next mod action or Play
resolves it. Exit never installs BepInEx. Turning on a mod, or Play with mods on,
can install it. Hidden profiles do not change this authorization rule. Explicit
takeover preserves an already completed first start.

Each stored version has durable provenance under `provenance/`: verified
registry download and artifact SHA-256, takeover, local file, pack, or unknown.
It survives uninstall and Clear. Clear compares actual payload hashes with the
recorded verified payload hashes before deleting a registry download. A takeover
can be cleared only if its entire payload matches a previously verified registry
payload recorded under `registry-payloads/`. Identity and a download URL alone
never authorize deletion. Legacy payloads without provenance stay. Local files
and pack payloads stay even when their IDs match the registry. An interrupted
replacement leaves conservative unknown provenance until put finishes.
Loose takeover files are not automatically re-identified after the registry loads;
they retain their local identity.

A saved official registry fallback carries its original read time through
`RegistrySnapshot`. If every source fails, the app reports offline and does not
rewrite the cache with the current time. A live source can still serve a merged
list if another source fails.

A refused link at one mod root is reported for that entry; independent safe
entries continue. Under the runtime home lock, startup removes abandoned
`staging/player-*`, `staging/edits-*`, and `staging/config-*` preparation copies
before recovery. Committed player files and journal-owned staging remain separate.

## Fifth IO review

Takeover snapshots are not proof that a file shipped with a mod. For TAKEOVER
payloads, only recorded verified registry payload hashes classify shipped files;
all other files are captured as player extras at the first removal/replacement.
Takeover checks both ownership epochs before trusting an applied record. A moved
game folder or lost record can recover stored identities by matching tree hashes;
a stale record disambiguates identical stored versions only when its bytes match.
Ambiguous matches are left unchanged. Duplicate wanted placement names, including
case aliases, are refused with entry problems instead of silently dropping a mod.
Takeover recovers pending game journals before reading ownership.

Saved extras record their source version as well as generation. If a newer
payload ships the same filename, its player copy is also saved in player-edits
for the original version/generation before promotion. Returning to that version
restores it, even after the current extra-file set changes.

Pending recovery is checked against entry paths and their private payload/player
file paths. A journal that touches shared ownership metadata can still block all
entries using that metadata. Malformed home journals are set aside in
`transactions/damaged-records`, with one notice. Malformed game journals
conservatively block game changes because their targets are unknown. No recovery copy is discarded to unblock an apply. Recovery messages distinguish
unavailable storage from merely running the game.

Play failures show entry-specific reasons with working Retry and Turn off toast
actions. Turn off disables the failed entries; the next Play uses the remaining
mods. Loader repair uses AppStore's serialized disk queue. Unknown placement
errors no longer claim another program necessarily holds a file open.

## Last core review

Takeover builds one operation-local store index, filters by file size and hashes
matching candidates once. Identical copies under one mod id prefer the recorded
version, otherwise the newest version. Different mod identities remain ambiguous.
For registry takeovers, the real runtime downloads the original verified artifact
once in its background scope to learn shipped file hashes without replacing the
player's snapshot. Offline or unknown takeovers restore unproven files only with
the same version. On a version change, those files are set aside under
`player-edits` with one notice. NOMM metadata is not carried to another version.
Legacy extras without a `.version` record use their saved generation to identify
the source version. If no unique version matches, they are copied to identified
unknown-version recovery storage before applying the requested version.

Malformed home journals are moved to `transactions/damaged-records` with one plain
notice. Malformed game journals continue to block game mutation because their
unknown targets cannot be safely ignored. Folder-name collisions report a problem
for both mods and leave those entries alone; unrelated entries still apply.
Remove all mods applies the proposed game plan before changing Library records.
A failed apply leaves Library records available for retry.

Routine disk operations refresh file sizes only. The hash-based Clear estimate is
computed only by `refreshStoreUsage` or Clear. The estimate remains the last explicit scan;
`storeUnusedMb = null` means no successful estimate is available. Clear still verifies duplicate bytes before
removing recoverable files.
Unproven takeover snapshots themselves supply the baseline for detecting later
player edits. An unchanged switch-off does not duplicate the whole mod as edits.
Those edits return with the original version and generation; a version change
keeps an identified recovery snapshot of the unproven original files.

## Closing fixes

Removal without a selected game folder updates only the Library. With a folder,
mod apply must succeed before publishing and saving the Library change. Loader
removal is a separate step: failure leaves the completed mod removal visible and
provides a loader-only Retry. Every mod leaves the Library and every profile,
including local, taken-over and unknown-origin mods. Profiles and settings stay.
`RealModStore.remove` leaves payloads on disk. Clear is a separate operation
with its own retention checks.

Unproven takeover recovery parks only captured player differences, never another
copy of the stored payload. Identical parks are reused. An empty capture produces
no recovery notice. Version-specific edited files still restore only to their
original version. Existing recovery files from older builds remain recoverable.

Visible metadata requests have a separate slot from the serial catalog scan.
Shipped-file learning is serial, waits for foreground downloads before starting,
and announces its background check once per takeover. An already running check
is not interrupted by a newly requested foreground download. Startup removes
abandoned `staging/learn-shipped-*` preparation only while holding the home lock.

Storage exposes `storeScanStatus` (IDLE, LOADING, READY, FAILED) and retains the
last successful estimate across refreshes and failures. `storeUsedBytes` supplies
KB formatting below one MB. Player search uses computed setting help, not demo
storage estimates. Play refuses missing folders before launch and keeps loader
installation failures distinct from mod placement and launch failures. Technical
exception messages remain in logs, not Play toasts.

## Final loader and metadata fixes

Repair changes existing loader files only when this home recorded ownership and
the current bytes still match the recorded hash.
For detected BepInEx 5.4.23.4, it also repairs Doorstop as described above:
a missing enabled key alone is healthy, an empty or ineffective target configuration is
replaced with the shipped default and retained in recovery, and unreadable files
are left alone. Adopted loader binaries and other unowned files stay unchanged.
Other loader versions require their original installer; Repair offers
instructions without Retry. Loader removal reports actual removed files and
remaining loader files; an empty ownership record cannot claim removal.

Download-phase loader failures carry a distinct exception. Full-disk IO failures
point to free space on game and storage drives; connection/TLS failures point to
the connection. First-mod installation uses the same guidance as Play.
Visible metadata consumers register independently and dispose their registrations
when leaving composition. Multiple consumers of one mod share a counted identity;
queued requests for departed consumers are skipped, while in-flight work finishes.

## Loader ownership v2

Loader ownership is byte-specific. The private `.hashes` ownership record stores
its canonical game root, SHA-256 per owned file, and relinquished names; the legacy
name list is only an index. Legacy names without hashes grant no removal or repair
authority. Before mutation and at recovery, missing or changed owned files lose
ownership. Changed files stay in place, including on Retry and Remove all mods.
Relinquished INIs are not rewritten by a later Repair. Creating a missing file can
establish new ownership again. Unreadable files are retained for verification;
read failure does not authorize replacement or removal.

Each loader batch has a unique operation ID in its pending/removal record,
transaction journal and promotion report. Only matching reports count. Old reports
are removed before writing a new intent; completion writes ownership, removes the
report, then removes the intent. Crashes between those steps are repeatable.
Removal intent also records targets already absent. Recovery drops those names,
and promoted removals, without deleting any game target. Unstarted removals keep
ownership only while their bytes still match. Uninstall stages only existing,
verified files, so it does not recreate removed directories.

For every journal caller, a prepared/copying entry with no previous copy was never
moved. A missing target is accepted as a player deletion, rather than unavailable
storage. Loader rollback also preserves a target hand-installed after interruption:
the previous copy goes to recovery instead of replacing the player's target.
Other callers retain their existing rollback and commit rules.

An incomplete installation resumes only for detected BepInEx 5.4.23.4 with matching
surviving owned binaries. A different or changed present loader binary keeps the presence
guard; Play does not mix the pinned archive into it or announce an installation.
Startup reports ownership recovery only when an intent remains pending, without
technical exception paths. Loader recovery failures use dedicated Retry guidance.

Regression probes cover orphan reports, absent removal targets, hand replacements,
version guards, directory preservation, pending notices and unreadable verification.
The crash/hand-change matrix covers Install, Repair, retries and Remove all mods through AppStore, all exposed commit boundaries, four hand-change
modes, and an optional second interruption during recovery. All archives are local
fixtures; the matrix does not download or launch the game. Hash equality cannot
distinguish an identical hand replacement from the bytes NNOMM placed.

## Loader ownership v3

Loader Install, Repair and Uninstall recheck each target immediately before its
own rename. A new placement requires absence; an owned replacement or removal
requires the recorded hash. Repair's existing unowned INI exception requires its
exact preparation bytes, remains unowned, and keeps the old copy in recovery.
An ineligible or unreadable target is skipped with a notice; other eligible targets
continue. A partial Install or Repair fails its final completeness check and can
be retried. A skipped removal retains ownership only if its bytes still match.
There is a residual race: another program can change a file in the instant between
this check and the rename. No file system check can exclude that concurrent change.
Hash equality also cannot identify an identical hand replacement.

Loader rollback rechecks preservation on every recovery run and before each entry:
a present player target stays in place and the previous NNOMM copy goes to recovery.
Rollback completion is durably recorded per entry before staging cleanup. A player
deletion after completion does not leave recovery permanently pending. This
completion marker also applies to other journal callers; their commit direction
and replacement rules are unchanged. Per-target eligibility defaults to allowing
mutation for other callers, which keep their existing checks.

Present changed or relinquished loader binaries (`winhttp.dll` and files under
`BepInEx/core`) keep the presence guard across startup and Retry. When the detection
DLL is absent, those binaries block Install, mod actions that need installation,
and Play before launch. Unowned binaries use the same block, with a notice naming
another loader's files rather than claiming the player changed them. Install never
mixes the pinned archive into a foreign loader. Pending loader placement names are
known during inspection, but grant no ownership or permission to change files.
While this folder has pending loader recovery, Play, mod actions and Retry let
Install recover first, before applying changed/foreign binary guards. Failed
recovery keeps its recovery guidance; after recovery the guards apply normally.
Recovery in another game folder does not bypass these guards.
With the detection DLL present,
a loader that cannot resume is used as-is: mods apply and Play launches. If it is
incomplete with changed binaries, preparation gives one non-blocking notice per
canonical game folder per app session naming the files and suggesting restoration
of BepInEx 5.4.23.4 if mods do not load. It does not announce an installation.
A present loader that allows resume still gets its missing files when extra
unknown core files exist. Install leaves those extra files unchanged and announces
installation only after its completeness check succeeds.
An edited or foreign INI alone does not block Install and is never overwritten.
Repair offers Install without the detection DLL only if all remaining loader files
(the INI, winhttp.dll and files under BepInEx/core) are unchanged and owned by this
home, or none remain. Otherwise it refuses the unidentified loader and leaves its
files unchanged. A complete unowned BepInEx 5.4.23.4 remains usable for takeover and Play.
A pending Play without mods restore defers INI ownership verification and removal until restoration
finishes. Startup never verifies ownership for a folder with an unfinished relevant
journal. It retains the record and existing ownership until recovery can finish.

Offline regression probes cover all six v3 findings. `:core:test` includes the
original crash/hand-change matrix and the focused v3 probes. The slower explicit
`:core:loaderRecoveryMatrix` task covers a second crash at each staging cleanup
boundary, followed by hand changes between recovery runs (2,600 cases). Neither
suite uses the network or a real game installation.

A persisted rollback with no previous copy has already moved it back. Recovery
finishes even if the player then deletes that restored target. An original
`old-moved` record with neither copy available still blocks its targets. A present
relinquished loader binary guards Install even without the BepInEx detection DLL.
