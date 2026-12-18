# NNOMM mock

A click-through draft of the NNOMM user interface. All data is invented. It touches nothing: no game, no registry, no Steam.

- Open `nnomm-mock.html` in a browser. Add `#fill=1` to the address for the full window size.
- `shots/` has pictures of every screen and state.
- `src/` is the source. `build.ps1` joins it into `nnomm-mock.html`; `build.ps1 -Shots` also takes the pictures and `test.ps1` runs `src/selftest.js`, both with headless Chrome. The scripts were written for Windows PowerShell and a Chrome in `C:\Program Files`.
- `../DESIGN.md` describes the design and lists the address keys that select a screen.

The typeface is Archivo, under the SIL Open Font License (`Archivo-OFL.txt`).

## Library draft

Use these addresses after opening the mock. The sizes are sample data. The draft uses one installed copy per mod and excludes missing files.

- `#page=library&overlay=storage` opens a treemap. Each rectangle shows a mod's share of the displayed bytes. Choose a mod for details, or open the grey group to compare smaller mods. Back returns to the previous level.
- `#page=library&panel=mod:harrier-kai&tab=needs` shows the aircraft's dependency. Expand to see other aircraft that use Blueprinter. Choose a mod to follow its links. Back retraces your steps.
- `#page=library&panel=mod:spectator&tab=needs` shows a conflict. The Needs count includes only required mods.
