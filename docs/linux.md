# NNOMM on Linux

The [public v0.1.2-beta.1 download](https://github.com/scramd/NNOMM/releases/tag/v0.1.2-beta.1) runs on Linux, but it manages only the **Windows game under Proton**. The planned 0.2.0 release adds the **native Linux game** and keeps Proton support. Linux support will still be in beta. You will not need to enable **Get test versions of NNOMM** for 0.2.0.

## Find your game folder

In your Steam Library, right-click **Nuclear Option** and select **Manage > Browse local files**. Look for the game executable in that folder:

| File | Game build | NNOMM version |
| --- | --- | --- |
| `NuclearOption.exe` | Windows under Proton | v0.1.2-beta.1 or planned 0.2.0 |
| `NuclearOption.x86_64` | Native Linux | Planned 0.2.0 |

If you have only the native game, the current beta cannot manage it. To use Proton instead, select a Proton version in **Properties > Compatibility** for Nuclear Option. Let Steam finish downloading the Windows build. Start the game once without mods, then close it.

- **v0.1.2-beta.1:** Select **Choose folder** in NNOMM and choose the folder containing `NuclearOption.exe`, not the executable itself.
- **0.2.0 (planned):** NNOMM checks the saved folder first, then searches standard Steam, Flatpak Steam and Snap Steam locations and the libraries listed in `libraryfolders.vdf`. If both executables are present, NNOMM uses the newer file. On Linux it prefers the native game if the dates match. Check that the detected build matches the one Steam starts.

To change the folder later, use **Settings > Game > Game folder > Choose folder**. A common location is `~/.local/share/Steam/steamapps/common/Nuclear Option`.

## Steam launch options

With the game closed, turn on a mod in NNOMM. If the mod loader is missing, NNOMM installs BepInEx. Wait for installation to finish before changing Steam's launch options.

In Steam, right-click **Nuclear Option** and open **Properties > General > Launch Options**. Save a copy of any existing options. Enter **one** of the lines below in Steam, not in NNOMM's **Start options**. Each line assumes an empty field. Include `%command%` exactly once.

### Proton

Check that the Windows version of BepInEx is installed and that `winhttp.dll` is next to `NuclearOption.exe`. Use:

```text
WINEDLLOVERRIDES="winhttp.dll=n,b" %command%
```

### Native Linux (planned 0.2.0)

Use this only after installing the Linux version of BepInEx. Check that `run_bepinex.sh` is next to `NuclearOption.x86_64` and has permission to run as a program. **Steam cannot start the game through a missing or non-executable script.**

```text
./run_bepinex.sh %command%
```

## Remove the loader or recover a failed launch

- **Steam will not start the game:** Restore your previous launch options, or clear the field if it was empty. Try starting Nuclear Option directly from Steam. If that works, check the game build and loader files above before adding the matching option again.
- **The game starts without mods:** Check the active profile in **Library**. For a damaged BepInEx 5.4.23.4 installation, use **Settings > Game > Mod loader > Repair**. For another version, use its original installer. See [Troubleshooting](troubleshooting.md) for other causes.
- **You want one session without mods:** Use **Play without mods** in the **Play** menu if NNOMM detects the running game. If it does not, as can happen with [Flatpak](#flatpak-limitations), temporarily restore your Steam launch options from before BepInEx and start the game from Steam.
- **You want to remove all mods:** Close the game and back up any mods you cannot download again. **Settings > Danger zone > Remove all mods** clears the Library and removes mods from all profiles. It keeps stored copies. Only unchanged loader files recorded as NNOMM's own in the current settings folder are eligible for removal. Check the result. Restore your original Steam launch options, keeping unrelated arguments. Remove the Proton override if you added it for BepInEx. On native Linux, remove `./run_bepinex.sh %command%` if the script is gone.

## Flatpak limitations

The NNOMM Flatpak has access to your home folder, Steam's data folder and the Flatpak Steam folder at `~/.var/app/com.valvesoftware.Steam`. A library on another drive may need separate read and write permission for NNOMM. If the folder is missing or not writable, grant access to that library or use a non-Flatpak build of NNOMM.

The sandbox can prevent NNOMM from seeing the running game. Close Nuclear Option yourself before changing mods. If NNOMM cannot detect the game, do not rely on **Play without mods** to keep the loader off for the whole session.

[Back to the user guide](user-guide.md)
