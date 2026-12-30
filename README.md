> **This project has moved to [NOMAD](https://github.com/scramd/NOMAD).** Development continues there.

# NNOMM

New Nuclear Option Mod Manager (NNOMM) lets you find, install and update mods for [Nuclear Option](https://store.steampowered.com/app/2168680/Nuclear_Option/). Keep a multiplayer profile for your squad and a separate one for trying new mods. Share either as a modpack.

## Download

[Download v0.1.2-beta.1 from GitHub Releases](https://github.com/scramd/NNOMM/releases/tag/v0.1.2-beta.1). **This release is a beta on both Windows and Linux.** Under **Assets**, choose one file:

- **Windows:** Use the `.msi` installer or the portable `.exe` to run without installing. Windows may warn you because the files are unsigned. Download only from the official release page above.
- **Linux:** Start with the AppImage, or choose `.deb`, `.rpm` or Flatpak. This beta manages only the Windows game running through Proton. See [Linux setup and Flatpak limitations](docs/linux.md) before you play.

**Planned for 0.2.0: Windows stable, Linux beta.** One release will cover both platforms, including native Linux and Proton. Neither platform will need **Get test versions of NNOMM** enabled for 0.2.0.

## Start in four steps

1. Close Nuclear Option and open NNOMM. Check the game folder. If NNOMM cannot find it, select **Choose folder** and pick the folder Steam opens under **Manage > Browse local files**.
2. Select **Open my Library** to see existing mods, or **Look for mods first** to browse.
3. In **Browse**, select **Install** on a mod you trust. Mods can run code on your computer. NNOMM installs the BepInEx mod loader if needed.
4. In **Library**, turn on the mods you want in your current profile. On Linux, [set the Steam launch option](docs/linux.md#steam-launch-options). Select **Play** to start Nuclear Option through Steam.

![The Library shows which mods are on in the current profile. The Needs tab lists aircraft that use Blueprinter.](docs/images/library.png)

*The 0.2.0 development build with example mods. The Library is shared across profiles. Switches apply to one profile, but replacing a local file or uninstalling a mod affects them all.*

## Guides and help

- [User guide](docs/user-guide.md) — manage mods, switch profiles and share modpacks.
- [Linux setup](docs/linux.md) — select the game folder, set up BepInEx and recover from launch problems.
- [Troubleshooting](docs/troubleshooting.md) — check why a mod will not load or a download failed.
- [Temporary agent access](docs/agent-access.md) — give a local agent limited access through NNOMM. Not in v0.1.2-beta.1.
- [Development](docs/development.md) — build and test NNOMM from source.

## NNOMM and NOMM

NNOMM is an independent fork of [NOMM](https://github.com/Combat787/NOMM) by Combat787. It has its own interface, settings and updates. NNOMM does not ask you to sign in to Steam or run a Steam helper process.

You can install both managers, but use only one at a time for the same game folder. Both can change the same mod files.

## Credits and licence

[KopterBuzz’s NOMNOM registry](https://github.com/KopterBuzz/NOMNOM) supplies the mod list. The mods belong to their authors. The Archivo typeface uses the SIL Open Font License.

NNOMM and the code it uses from NOMM are available under the [MIT licence](LICENSE). NNOMM is not affiliated with the developers of Nuclear Option.
