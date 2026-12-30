# NNOMM troubleshooting

This page covers the planned **0.2.0** release. Check your version in **Settings > About and updates**. The public **0.1.2-beta.1** handles failed requirements differently. It lacks version pins, Library grouping and storage maps, expandable dependencies, resumed downloads, agent access and native Linux game support.

- [Game not found](#nnomm-does-not-find-the-game) | [Game will not start](#the-game-will-not-start) | [Mods do not load](#the-mods-do-not-load-in-the-game)
- [Crashes](#the-game-crashes-or-something-is-wrong) | [Missing changes](#my-changes-are-not-in-the-game) | [Missing updates](#a-mod-does-not-update)
- [Download failure](#a-download-fails) | [Failed requirement](#a-required-mod-failed) | [Cannot install](#i-cannot-install-a-mod) | [Modpack problems](#a-modpack-will-not-import)
- [File changes and recovery](#a-mod-change-failed) | [Storage](#storage-and-removed-mods) | [Problem report](#make-a-problem-report)

## NNOMM does not find the game

1. In Steam, right-click Nuclear Option and select **Manage > Browse local files**.
2. In NNOMM, open **Settings > Game > Game folder**. If the saved folder is missing or no longer contains the game, try **Find again**. To replace a wrong folder, use **Choose folder**. Choose the folder itself, not the executable or the `BepInEx` subfolder.
3. Check for `NuclearOption.exe` on Windows or Proton, or `NuclearOption.x86_64` on native Linux. If both are present or a Steam library is missing, see [Linux setup](linux.md). In 0.1.2-beta.1 on Linux, select the Windows game folder manually.

**Game version is unknown** means NNOMM could not read the installed game's version. It uses the newest game version named in the registry for comparisons. Treat compatibility badges as hints.

## The game will not start

Try starting Nuclear Option from Steam. If Steam works, check that NNOMM points to the same folder and remove any extra arguments you added in **Settings > Game > Start options**. Selecting a different folder does not redirect Steam.

On Linux, restore your previous Steam launch options and try again. A missing or non-executable `run_bepinex.sh` prevents Steam from launching the native game through that script. If you removed BepInEx, remove the script command or the Proton override you added for it. To play with mods again, [check the game build and loader first](linux.md#steam-launch-options).

## The mods do not load in the game

1. Check the profile in the Play box and the mod's switch in **Library**. Open **Problems** and resolve any **Needs** or **File missing** badges.
2. Close the game. If BepInEx is absent, turn on a mod to install it. For a damaged BepInEx 5.4.23.4 installation, use **Settings > Game > Mod loader > Repair**. If NNOMM reports no loader, choose **Install** when offered.
3. If NNOMM finds a different or unidentified version, it refuses Repair. Use the original installer for that loader. If NNOMM reports changed files or another loader, check which installer put them there before replacing anything.
4. On Linux, set the matching line in **Steam > Nuclear Option > Properties > General > Launch Options**, not in NNOMM. These examples assume an empty field:
   - Native Linux: `./run_bepinex.sh %command%`
   - Proton: `WINEDLLOVERRIDES="winhttp.dll=n,b" %command%`
5. Start with **Play**. After exiting the game, right-click **Play** and choose **Open the mod log** to inspect `BepInEx/LogOutput.log`. To show messages during play, enable **Settings > Game > Show the mod log window while the game runs**.

**After Play without mods:** Close the game, reconnect any missing drive and close programs using `doorstop_config.ini` or `run_bepinex.sh`. Keep NNOMM open or reopen it so it can retry restoring the original file. Do not edit the file while restoration is pending.

## The game crashes or something is wrong

Try **Play > Play without mods**. If the problem persists, try the same action from Steam with the normal game launch options. If the problem occurs only with mods:

1. In **Library > Problems**, turn off one mod in each **Conflicts with** pair. Check **Made for** badges, especially after a game update.
2. If a recent update is the likely cause, [roll back and keep the previous version](user-guide.md#keep-a-version-or-roll-back).
3. Otherwise run [Find the mod that breaks the game](user-guide.md#find-the-mod-that-breaks-the-game). If the result is inconclusive, test combinations in a copy of the profile. **Remove it** affects every profile, including the original.

## My changes are not in the game

Exit Nuclear Option and wait for NNOMM to finish updating the game folder. Check the active profile and use **Play** again. If the game was running when you made changes, they cannot affect that session. If the game folder has changed, [check which installation Steam uses](user-guide.md#change-the-game-folder).

If mod settings look wrong, right-click the profile and choose **Settings for this profile**. A profile with its own mod settings swaps the game's `BepInEx/config` folder when you switch profiles. Right-click a mod and choose **Open its settings file** to inspect it.

## A mod does not update

Choose **Library > … > Look for updates**, then check the mod in the affected profile.

- **Keep this version** is on: the mod is pinned. Choosing an older version does this automatically. Right-click it and select **Allow updates again** or **Update to** the offered version.
- **Set by the modpack**: check the profile's pack update. To manage versions independently, use **Make a copy** or **Stop following this pack**. Clearing the update address alone does not release the versions.
- **Local file** or **From game folder**: NNOMM has no registry update for an unidentified file. Keep a backup. **Replace the file** changes it in every profile. To switch to a registry release, back up the original and note which profiles use it before uninstalling it and installing from Browse.
- **Only a newer test version exists**: check **Settings > Mods and updates > Offer test versions of mods**. The NNOMM test channel is a separate setting.

## A download fails

Use **Try again** beside **Failed** in the sidebar. If NNOMM is offline, Browse may show a saved list, but registry installs and pack imports need a connection. Check **Settings > Registry** and choose **Read now**. Missing dates or sizes alone may mean the host asked NNOMM to wait before checking again.

If the same file repeatedly fails, check the author's release page through **About**. An old file may no longer be available. If a checksum mismatch persists, do not bypass the check by adding the failed download as a local mod.

## A required mod failed

With automatic requirements enabled, one install or update depends on all its required downloads. If one fails, the requested mod is not installed or stays on its previous version. Other requests in **Update all** or a pack can still succeed.

1. Open the requested mod's **Needs** tab. Check the named requirement in the same profile.
2. If it needs a newer version, release its pin or check for a pack update. To preserve the pack, test in an independent profile copy. If the required version is unavailable, choose a compatible version of the requesting mod or wait for the missing release.
3. [Restore missing files](#i-cannot-install-a-mod). If a requirement was already installed but off, an update can leave it off. Turn it on.
4. Choose **Try again** on the failed requirement to retry the original request. If you cancelled the download, start the install or update again. Cancelling one shared requirement can cancel several requests.

## I cannot install a mod

- **Unavailable**: point to the button for the reason. NNOMM cannot install some formats, such as `.rar`. For [files you add yourself](user-guide.md#add-a-mod-from-a-file), use `.dll`, `.zip` or `.7z`.
- **File missing**: click the badge. Choose **Download it again** for a registry mod or **Choose the file again** for a local mod. Choosing a replacement affects every profile.
- **Not in Browse**: clear the search and hidden tags. Check enabled registries and **Settings > Registry > Hide mods that are only for servers**.

## A modpack will not import

Wait for the registry to load. If offline, reconnect and choose **Try again** in the preview. Check the file size: at most 256 MiB for a pack or 16 MiB for a plain list. For an oversized pack, ask the sender to leave out bundled files.

Check warnings for skipped versions and unchecked local files. A new profile needs a name. If no mods can be added, only a new profile with an update address can proceed. To import settings, [make a new profile](user-guide.md#import-a-modpack) with profiles visible. Adding to an existing profile cannot import settings.

## A mod change failed

A successful download does not guarantee that NNOMM could put the files in the game. Other mods may already have changed. Read the message or click the affected mod's badge.

1. Close the game, other mod managers and any program using the named file. Check free space and write access in the game folder and [NNOMM storage](user-guide.md#where-nnomm-keeps-its-files).
2. If two enabled mods use the same folder name, turn one off. If a required mod could not be placed, fix that mod first.
3. Choose **Retry**. If the game path is too long, move the game to a shorter library path through Steam and select that folder again in NNOMM.

### An interrupted change needs recovery

Restore access to the original game and storage folders, including any external drive. Close the game and reopen NNOMM, then use **Retry** if offered. Leave recovery copies, transaction records and `.nnomm-state.json` in place. Do not use **Clear** or reset settings as a recovery step.

- If NNOMM saved edits for a previous mod version, check the original profile and version before copying any files back. A repaired loader configuration may have a previous copy in the game's `.nnomm/recovery` folder.
- If NNOMM cannot read a saved file, it tries its `.bak` copy. If both fail, close NNOMM and preserve both files. Restore the named file from a known good backup. If none exists, keep the files and record the exact error.
- If **Remove all mods** says mod removal finished but loader removal failed, the mods are already gone from the Library. Fix the access problem and choose **Retry** for the loader.

## Storage and removed mods

**Move did not free space.** Move leaves the original store intact. **Clear** only cleans eligible files in the active store and redundant recovery copies. [Check both locations](user-guide.md#move-or-clear-stored-files) before deleting old files.

**I removed a mod by mistake.** Use **Undo** within eight seconds. After that, reinstall from Browse or add your original file. Check each profile's switches and versions. Do not clear storage if the only copy might still be there.

## Make a problem report

Go to **Settings > About and updates > Problem report > Copy report**. Review the preview and choose **Copy**. NNOMM does not send it for you.

The report includes the game path, current profile, mod list, versions, problems, recent NNOMM errors and up to 64 KiB from the end of the BepInEx log. Remove private details from the copy before sharing. Add the action that failed and the exact message. **Open log folder** opens the game's `BepInEx` folder. NNOMM's own `nnomm.log` is in its [settings folder](user-guide.md#where-nnomm-keeps-its-files).

For a failed agent command, see [Temporary agent access](agent-access.md#if-a-command-fails). For normal mod management, see the [user guide](user-guide.md).
