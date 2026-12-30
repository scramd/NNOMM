# NNOMM user guide

This guide covers the planned **0.2.0** release: stable on Windows, beta support on Linux. Both platforms use the same version. Leave **Get test versions of NNOMM** off unless you want prereleases. The public **0.1.2-beta.1** lacks some features below and supports only the Proton game on Linux.

[Get NNOMM](../README.md) | [Guide for 0.1.2-beta.1](https://github.com/scramd/NNOMM/blob/v0.1.2-beta.1/docs/user-guide.md) | [Linux setup](linux.md) | [Troubleshooting](troubleshooting.md)

The screenshots show example profiles and mods. Use the versions and dates in your own Library when checking for updates.

- [Start with your Steam installation](#the-first-start) or [change game folders](#change-the-game-folder)
- [Install from Browse](#browse-find-and-install-mods) or [add a file](#add-a-mod-from-a-file)
- [Manage your Library](#library-your-mods), [check requirements](#the-mod-panel) or [keep a version](#updates)
- [Switch profiles](#profiles) or [share and import modpacks](#modpacks)
- [Play](#play) or [find a broken mod](#find-the-mod-that-breaks-the-game)
- [Manage downloads](#downloads), [undo a change](#undo) or [adjust settings](#settings)
- [Keyboard shortcuts](#keyboard) | [Files and storage](#where-nnomm-keeps-its-files) | [Remove mods or NNOMM](#stop-using-nnomm)

## The first start

Close Nuclear Option and any other mod manager for this game folder. You can keep NOMM installed. NNOMM uses separate settings, but both managers can change the same game files.

![Check your game](images/first-start.png)

1. On **Check your game**, check the folder NNOMM found in your Steam libraries. To find the right one, right-click Nuclear Option in Steam and choose **Manage > Browse local files**.
2. If necessary, click **Choose folder** or **Choose another folder**. Select the folder containing `NuclearOption.exe` (Windows or Proton) or `NuclearOption.x86_64` (native Linux).
3. Review the existing mods and the mod loader, BepInEx. Choose **Open my Library** to manage these mods or **Look for mods first** to browse the registry.
4. On Linux, if BepInEx is missing, [install your first mod](#browse-find-and-install-mods) and let NNOMM install the loader. Then [set the Steam launch option for your game build](linux.md#steam-launch-options).

NNOMM takes over existing mods without changing their files in the game folder. It puts mods from `BepInEx/plugins` in the original **Default** profile as on, and mods from `BepInEx/disabledPlugins` as off. If it finds duplicates, the enabled copy takes priority. Check any notices about files left out.

NNOMM can install BepInEx 5.4.23.4 when a mod needs it. Checking the folder does not replace an existing loader. Applying a profile, launching the game, repairing the loader and recovering interrupted changes can all [write to the game folder](#where-nnomm-keeps-its-files).

### Change the game folder

Go to **Settings > Game > Game folder**. Use **Choose folder** to switch to the installation Steam actually starts. **Find again** searches Steam only if the saved folder no longer contains the game. **Play** asks Steam to launch Nuclear Option, not the executable you selected.

Changing the folder does **not** move your game, clean up the previous folder or create a separate Library. Both installations share your NNOMM profiles and mods. If you need to [remove mods](#stop-using-nnomm) from the old installation, plan that before switching. **Remove all mods** clears the shared Library.

If NNOMM offers **Take over** after you choose a folder, the offer lasts 30 seconds. New mods go into the original Default profile. Existing profile choices take priority for mods you already manage.

## The window

Press **Ctrl K** to find a mod, profile, page, setting or command. Use the arrow keys and Enter to choose a result. Right-click a mod, profile or **Play** for related actions.

Drag the inner edge of the sidebar, filters, mod panel or Settings list to resize it. Double-click the edge to reset it. In a narrow window the sidebar shows icons and the mod panel covers part of the list.

## Browse: find and install mods

![Browse the mod registry](images/browse.png)

1. Open **Browse**. NNOMM reads the [NOMNOM registry](https://github.com/KopterBuzz/NOMNOM) by default. Server-only mods are hidden unless you change **Settings > Registry**.
2. Search by name, author, tag or description. Search ranks matches instead of using the selected sort. Clear the search and filters and use the default sort to see featured rows.
3. Filter by installation status, kind, tags or game version. Choose **Any** or **All** for tags. To exclude a tag, point to it and choose **Hide**, or focus it and press minus. Hidden tags always win. Remove a tag under **Hide mods with** to see those mods again.
4. Open a mod to read its instructions and check **Needs**. Mods can run code on your computer. Install only from sources you trust.
5. Choose **Install** to add it to the Library and turn it on in the current profile. If it is already installed, choose **Turn on**. **On** means the mod is enabled in this profile.

An add-on needs its main mod. By default, NNOMM turns on requirements during installation, installs missing mods, upgrades versions that are too old and repairs missing registry files. To manage requirements yourself, turn off **Settings > Mods and updates > Install mods that a mod needs**. If a required download fails, the requested mod stays uninstalled or on its previous version. [Fix the failed requirement](troubleshooting.md#a-required-mod-failed) before retrying.

## Library: your mods

![Manage installed mods in the Library](images/library.png)

**Library** lists the mods NNOMM manages across profiles. Switch a mod off to stop using it in **this profile**. **Uninstall** removes it from **all profiles** and the Library. It also removes the managed files from the game when NNOMM applies the change. Stored copies stay on disk. [Clear unused downloads](#move-or-clear-stored-files) to reclaim space.

- Use **All**, **On**, **Off**, **Updates**, **Local files** or **Problems** and **Filter by name** to narrow the list. Click a column heading to sort.
- Choose **No groups**, **By game version**, **By category** or **By author**. Category uses the first tag, with local files in their own group. Author uses the first author. Click a heading to collapse or expand the group.
- Check rows or Ctrl-click to select several mods. Shift-click selects a range. Ctrl A selects visible rows. Collapsing a group removes its hidden rows from the selection. Use the selection bar to turn mods on or off, update or uninstall them.
- Click a problem badge for fixes. **Needs** means a required mod is missing or off. **Conflicts with** means you should use one of the two mods at a time. **Made for** flags a different game version, not a confirmed failure. For **File missing**, [restore the right kind of file](troubleshooting.md#i-cannot-install-a-mod).
- Select **Library storage** to see which mods take up space. Larger rectangles mean more storage. Select a mod for details, **more mods** for smaller items or **Back** to return. [Settings counts more files](#move-or-clear-stored-files).

### The mod panel

Click a mod in Browse or Library. Press Esc to return to the list.

- **About** shows the description and, when available, the author's GitHub page. For installed mods, use **On this computer** to change switches, choose a version or open files.
- **Readme** shows the author's instructions from GitHub. **What's new** shows release notes when available.
- **Needs** shows requirements, conflicts and installed mods that depend on this one. The count is for direct requirements. Use **Expand** to follow a connection, **Back** to retrace it or **Open details** to inspect a mod.

## Updates

![Check mod updates in the Library](images/updates.png)

Choose **Library > … > Look for updates** to check the registry and followed modpacks. NNOMM normally checks the registry at startup. Change the schedule or enable automatic mod updates in **Settings > Mods and updates**.

**Update all** updates eligible registry mods in the current profile, including mods that are off. It skips local files, versions you keep and versions controlled by a pack. Each requested update can succeed or fail separately. An update does not turn an already installed requirement back on if you turned it off. Check **Needs** before playing.

### Keep a version or roll back

1. Select the profile you want to change. Right-click the mod and choose **Keep this version**, or use the switch in **About**. This pins the version in that profile only. NNOMM excludes it from update counts, **Update all** and automatic updates.
2. To roll back, open **About > Version** and choose an available version. Choosing one older than the version NNOMM offers pins it automatically.
3. To resume updates, right-click the mod and choose **Allow updates again**. To install a newer version now and clear the pin, choose **Update to** followed by its version.

Local files and mods marked **set by the modpack** have no pin switch. [Replace a local file](#add-a-mod-from-a-file) or [manage the pack](#pack-updates) instead.

**Offer test versions of mods** lets NNOMM prefer a newer prerelease over a stable release. Even with it off, a mod with only prereleases can be installed. The manual version list can also include prereleases.

## Profiles

A profile remembers which mods are on and which versions to use. The Library stores a version once, even if several profiles use it. The Play box shows the active profile.

- Choose **+** beside **Profiles** to start with all mods off, copy the current setup or import a pack. Select a profile in the sidebar to apply it.
- Right-click a profile and choose **Make a copy** to activate an independent copy with the same switches, versions, pins and NNOMM setting overrides. The copy does not follow the original modpack. It still shares the Library.
- Double-click a name to rename it. Drag profiles to reorder them. You cannot delete the original Default profile, even after renaming or moving it.
- To use separate in-game settings, right-click the profile, choose **Settings for this profile** and enable **This profile keeps its own mod settings**. Otherwise profiles normally share `BepInEx/config`. **New profiles keep their own mod settings** sets the default for new profiles.
- Turn off **Settings > Profiles > Show profiles in the sidebar** to use only the original Default profile. Imports then add mods to that profile.

## Modpacks

A modpack records the enabled mods and their versions. It is not a full backup. Registry mods normally download separately.

### Share a profile

Right-click the profile and choose **Share as a modpack**. Enter a name and version. Optionally add **Made by** and an update address. Use a new version when you replace the pack at that address.

**Check what you share.** Local files and mod settings start off. Including local files puts the actual mod files in the pack. Including settings can copy matching `.cfg` files in full, plus preferences such as automatic dependencies and test versions. NNOMM excludes its own game path, registry addresses and start options, but it does not redact the contents of mod files. Review them for private information or leave these options off.

Choose **Save the modpack file**. If you overwrite a pack, NNOMM keeps a timestamped previous copy beside it. Check the size before sending it: a pack can save successfully but exceed the import limit. For a list without files, choose **Copy the mod list as text**.

### Import a modpack

![Review a modpack before importing](images/import-modpack.png)

1. Drag a `.nommpack` onto NNOMM or choose **Library > … > Import a modpack**. NNOMM also reads legacy NOMM packs and `.nomm.json` lists. Import limits are 256 MiB for a pack and 16 MiB for a plain list. Wait for the registry to connect.
2. Review warnings. If a version is missing, unspecified or unsupported, NNOMM may skip that mod or keep an installed version. Bundled local mods start unchecked. Select only files you trust. Selected files turn on in the destination profile.
3. Choose a destination:
   - **Make a new profile** creates and activates a profile. Edit its name if needed. The pack controls its registry mod versions. **Include the pack's mod settings in the new profile** starts off. Turn it on only if you want the pack's settings in a private profile.
   - **Add the mods to a profile you have** turns them on in the profile you choose. With one profile, the option names it directly. Other mods stay as they are. For newer installed versions, choose **Keep** or **Use** the pack's version. Adding does not import settings or make the profile follow this pack.
4. Choose **Import** and check the completion message for failed downloads. Successful mods can remain installed even if others fail.

If nothing can be installed, NNOMM allows a new profile only if it can follow an update address for a later version.

### Pack updates

Right-click a profile and choose **Follow a modpack address** or **Change the update address**. When an update appears, choose **See what changes** to review it. A pack update turns removed mods off instead of uninstalling them, keeps newer versions and does not replace bundled local files.

Clearing the address stops checks, but the pack can still control versions. Choose **Stop following this pack** to manage them yourself. The profile keeps its mods and versions.

## Add a mod from a file

Choose **Library > Add from a file** or drag a trusted `.dll`, `.zip` or `.7z` onto NNOMM. A new mod turns on in the current profile. If the file's checksum matches a registry version, NNOMM can offer updates. Otherwise it is a local file. Keep the original.

**Replace the file** changes **every profile**, even a copy you made for testing. Each profile keeps its on/off switch. Right-click the local mod and choose **Replace the file**. To revert, use **Undo** within eight seconds.

## Play

Select your profile and click **Play** or press **Ctrl Enter**. NNOMM applies the profile and asks Steam to start Nuclear Option. Sign in to Steam as usual. NNOMM does not sign in or run a Steam helper.

- On Windows, no special Steam launch option is needed. On Linux, use the [native or Proton launch option](linux.md#steam-launch-options) in Steam, not in NNOMM.
- Use **Settings > Game > Start options** for extra game arguments. **When the game starts** controls whether NNOMM stays open, minimises or closes.
- Right-click **Play** or use its arrow for **Open the game folder**, **Open the mod log** or **Play without mods**. The last option temporarily disables the loader without changing your profile. Keep NNOMM open until the game exits so it can restore the loader.
- While NNOMM shows **Game is running**, it saves mod changes for after the game exits. Wait for the game folder update to finish before restarting. If NNOMM cannot detect the game, close the game yourself before changing mods. See [Flatpak limitations](linux.md#flatpak-limitations).
- Exit the game normally to save progress. If necessary, right-click **Game is running** and choose **Stop the game**. You can lose unsaved progress.

## Find the mod that breaks the game

![Test a profile for a broken mod](images/find-broken-mod.png)

The first round turns off the profile's managed mods, **not BepInEx**. If the problem persists, the loader itself could still be involved. Try [Play without mods](#play) separately.

1. Close the game. Choose **Library > … > Find the mod that breaks the game > Start**.
2. NNOMM first turns off all mods in the profile. Click **Play**, repeat the action that caused the problem, then exit the game.
3. Choose **The problem is gone** or **Still there**. Repeat as NNOMM tests smaller groups. It keeps mods with their requirements.
4. If NNOMM finds a suspect, choose **Keep it on** or **Leave it off**. Closing the result leaves it off. **Remove it** uninstalls it from all profiles.

During testing, **Stop and turn my mods back on** restores the original switches. The test looks for one cause. It can be inconclusive if mods cannot be separated, and it may miss a problem that occurs only when two mods run together.

## Downloads

Use the sidebar queue to cancel a download, **Try again** after a failure or **Remove from the list** to dismiss a failed entry. Cancelling a requirement can also cancel requests that need it. Retrying a failed requirement retries the original request.

NNOMM retries interrupted transfers. After cancelling or closing NNOMM, request the download again. NNOMM can resume if the registry supplied a checksum and the server confirms the file is unchanged. Otherwise it starts over. It checks the completed file against the checksum when one is available. At startup, it removes partial downloads older than seven days.

Adding or replacing local files and updating the game folder show separate progress messages. Wait for queued changes to finish before moving files.

## Undo

Click **Undo** while the message is visible. Outside a text field, **Ctrl Z** uses the most recent visible Undo action. Uninstall and local replacement offer eight seconds. Undoing an install can leave requirements that other mods, profiles or downloads still need. Ordinary updates offer **What's new**, not Undo. [Roll back from the mod panel](#keep-a-version-or-roll-back).

## Settings

Press **Ctrl ,** and search for a setting. **All profiles** shows general settings. Select a profile to see what can differ. Use **Change for this profile** to override a value and **Use the general setting** to revert.

- **Registry** lets you add, disable or remove extra mod sources. Use only registries you trust.
- **Appearance** controls the theme, row height, text size, animations, mod initials and opening page. **Servers** can hide the unfinished Servers page.
- **About and updates > Update NNOMM** defaults to **Tell me**. Choose **By itself** to install updates automatically where supported, or **Never** to stop startup checks. **Look now** checks without installing. For Windows portable and ZIP builds, or when automatic updates are unavailable, download the new package from [Releases](https://github.com/scramd/NNOMM/releases).
- **Get test versions of NNOMM** opts into prereleases of the manager. It does not change which mod versions you see.
- **Agent access** is optional. Read [Temporary agent access](agent-access.md) before granting permissions.
- **Danger zone > Reset all NNOMM settings** keeps mods, profiles, the game folder and the mod store location. It clears added registries and each profile's NNOMM setting overrides. To empty the Library instead, see [Remove mods or NNOMM](#stop-using-nnomm).

## Keyboard

| Keys | Action |
| --- | --- |
| Ctrl K / slash (`/`) | Search commands / search the current page |
| Ctrl 1, Ctrl 2, Ctrl 3 | Browse, Library, Servers (if shown) |
| Ctrl , / Ctrl Enter | Settings / Play outside a dialog |
| Up, Down, Home, End | Move the focus in the Library |
| Space / Enter | Toggle selected or focused mods / open the focused mod |
| Ctrl A | Select visible Library rows |
| Delete | Uninstall selected mods from all profiles, or the focused mod if none are checked |
| Ctrl Z | Use a visible Undo action when not typing |
| Esc / Enter | Dismiss a panel or dialog / confirm a supported dialog |

## Where NNOMM keeps its files

| Location | Contents |
| --- | --- |
| Windows: `%APPDATA%\NNOMM`. Linux: `$XDG_CONFIG_HOME/NNOMM` or `~/.config/NNOMM` | NNOMM settings, profiles, `nnomm.log`, recovery files and the default `mods` store |
| Game folder: `BepInEx/plugins` | Enabled mods and NNOMM's placement record, `.nnomm-state.json` |
| Game folder: `BepInEx/config` | Active mod settings. Switching private settings swaps this folder. Play can change `BepInEx.cfg` for the log window. |
| Game folder: `doorstop_config.ini` (Windows and Proton) or `run_bepinex.sh` (native Linux) | Loader settings that **Play without mods** changes temporarily |
| Windows: `%LOCALAPPDATA%\NNOMM\cache\images`. Linux: `$XDG_CACHE_HOME/NNOMM/images` or `~/.cache/NNOMM/images` | Separate image cache, up to 128 MiB |

**Flatpak:** Look under `~/.var/app/<app ID>/` for `config/NNOMM` and `cache/NNOMM/images`. The published 0.1.2-beta.1 package uses `com.app.NNOMM`. Check your installed ID with `flatpak list --app`. The separate image cache is new in 0.2.0.

### Move or clear stored files

**Library storage** counts each installed default version and each version selected by a profile once, even when off. It excludes missing files, unused old versions, partial downloads and copies in the game folder. **Settings > Storage** can show more because it counts old versions, player files, edits and recovery copies.

- **Move** copies the mod store to an empty folder and switches to that copy. Neither folder can be inside the other. **The original remains on disk.** Use **Open** to verify the active location. Back up unique files before deciding whether to delete the old copy.
- **Clear** requires the game to be closed. It removes eligible unused registry downloads from the active store and redundant recovery copies. It protects versions still in use. **Mods and updates > Keep the version before an update** retains extra versions for installed mods only (one by default). It does not protect downloads for uninstalled mods. NNOMM checks file identity, not whether the original download still works.

## Stop using NNOMM

For one session, use **Play without mods** instead of uninstalling anything.

1. Close the game. Back up local mods, files taken over from the game folder and settings you want to keep. Check which game folder and store NNOMM uses.
2. To remove managed mods, choose **Settings > Danger zone > Remove all mods** and confirm. This clears the Library and removes managed mods from the selected game folder and every profile. Profiles, settings and stored copies remain. NNOMM then removes only unchanged loader files it recorded as its own in the current settings folder. Check the result. Modified or pre-existing loader files can remain.
3. On Linux, [restore your previous Steam launch options](linux.md#remove-the-loader-or-recover-a-failed-launch). Remove `./run_bepinex.sh %command%` if the script is gone, or Steam cannot start the native game. Remove the Proton override if you added it for BepInEx.
4. Close NNOMM. Uninstall the installed package or remove the portable application. Removing the app alone does not clean the game folder. The settings folder can contain your only copies of local mods, profile settings and recovery files. A moved store is separate. Check both before deleting anything.
