# Temporary agent access

**Available on `master`, planned for 0.2.0.** The published 0.1.2-beta.1 does not have Agent access.

Let a local agent use the open copy of NNOMM for a limited time. You choose the profiles and actions. The agent runs NNOMM's command line on the same computer, under your account. It does not need an MCP server or a second manager.

## Before you start

- **Any local program running as you can use the grant.** It is not tied to one chat or one agent. The permissions limit only NNOMM's interface, not file or shell access a program already has.
- **Every grant reveals** the names, IDs and active status of the profiles in scope. **Read profiles and installed mods** also reveals the entire shared Library, installed versions and game state, even for one profile. The switches and selected versions describe the requested profile.
- Mods can run code when the game starts. Only allow files and sources you trust. A matching hash checks the file, not its safety. Installing or importing adds to the shared Library.
- **Stop game** can lose unsaved progress. With one profile, NNOMM must have observed the process during a normal launch with that profile. With **All profiles**, the agent can stop a single recognised game process even if it started outside NNOMM. After ten seconds NNOMM can force it to close.

For development, [isolate both the game folder and the launcher](development.md#never-use-your-real-game-folder) before granting access. A separate settings folder does not isolate Steam or limit which processes NNOMM can see.

## Give access

1. Finish first start. Open **Settings > Agent access**. If you are viewing settings for one profile, switch to **All profiles** first. That changes the settings view, not the grant. Access is unavailable in demo mode.
2. Choose **One profile** and select the profile, or choose **All profiles**. For mod changes, make the intended profile active first.
3. Select only the permissions the task needs. Presets change the checkboxes, not the scope. **Read only** includes reading settings. **Test local mods** allows inspection, local DLL imports, switches and version changes, but not registry installs, uninstall or game controls.
4. Choose a duration (custom: 1 to 1440 minutes). Select **Start temporary access**. The banner shows the scope and time left. **Permissions** returns here.
5. Select **Copy agent instructions**. Review the text before pasting it into a trusted agent chat. It includes the launcher path and expiry, not the session credential. A development build can include the Java classpath. Give the agent its task separately and leave NNOMM open.

The agent must use the same settings folder as the running manager. If you set `NNOMM_HOME`, set it to the same path in the agent's environment. The copied commands do not set it. **Never send the `.agent-session` file** or paste its contents into a chat.

Select **Stop access** to revoke access or change the grant. Expiry, closing NNOMM or removing the only authorised profile also ends access. This does not undo changes or stop the game. A deployment already in progress can finish. **Recent activity** keeps up to 30 request summaries in memory after you stop access.

## Commands

Use the launcher from the copied instructions. Start with `agent help --json` for the commands and examples allowed now, then `agent status --json` for the scope, permissions, expiry and profile IDs. Use IDs, not display names. For arguments, send one UTF-8 JSON object to `agent <command> --json --stdin`. Without `--stdin`, NNOMM uses `{}`.

For example, with read permission, replace `PROFILE_ID` with an ID from `status` and use the actual path to NNOMM:

```powershell
'{"profile":"PROFILE_ID"}' | & 'C:\path\to\NNOMM.exe' agent inspect --json --stdin | Out-String
```

```sh
printf '%s\n' '{"profile":"PROFILE_ID"}' | /path/to/NNOMM agent inspect --json --stdin
```

In a one-profile session, you can omit `profile`. With **All profiles**, supply it for profile actions. For `settings` and `set`, omitting it with **All profiles** targets general settings.

| Command | Permission and effect |
| --- | --- |
| `help`, `status` | Available in every active session. |
| `inspect`, `catalog` | Read profiles and installed mods. Inspect the Library and game state, or search registry names and IDs with `query` to find versions and dependencies. |
| `batch` | Active profile only. Each field needs its own permission. See below. |
| `switch` | Switch active profile. Can apply the target profile to the game folder. Show profiles in NNOMM before switching away from Default. |
| `create`, `rename`, `delete` | Separate permissions. Create requires **All profiles** and makes an empty, inactive profile. Delete works only on inactive profiles other than Default. |
| `uninstall` | Uninstall mods globally. Requires **All profiles**. Removes the mod from the Library and every profile. |
| `settings`, `set` | Read or change settings, separately. Only listed toggles and selections, not paths, launch arguments or update policies. Use the keys, scopes and values in `help` for `set`. |
| `launch`, `stop-game` | Separate permissions. Both require the active profile. A successful launch request does not prove the game started. If the profile closes NNOMM on launch, access ends too. |

### Change mods together

Use one `batch` request for related changes. For example, with permission to change versions and switches, select an installed version and turn it on:

```json
{
  "profile": "PROFILE_ID",
  "versions": [{"id": "MOD_ID", "version": "EXACT_VERSION"}],
  "enable": ["MOD_ID"]
}
```

- `installs` takes `id` and `version` pairs. NNOMM checks each download against the registry’s SHA-256 hash. New mods start off. Adding a version to an existing mod does not select it. Use `versions` to select an installed or newly requested version.
- `enable` and `disable` take mod IDs. Include needed dependencies and their switches explicitly. NNOMM checks the resulting set for missing dependencies, files and conflicts. Agent operations do not install the loader. Before deploying or launching with enabled mods, install or repair the loader in NNOMM.
- `imports` takes objects with an absolute local DLL `path` and a 64-digit hexadecimal `sha256`. Use a regular file, not a link or network share. Imports start off unless you include `"on": true`, which also requires switch permission. Use the returned `imported` IDs for later changes.

## If a command fails

Check the JSON reply (`ok`, and `error` on failure). Exit codes: `0` success, `1` unsuccessful reply, `2` invalid invocation or input, `3` connection or communication failure.

- **No active session:** check the banner, account and settings folder. If access will not start, check that the settings folder is writable and supports private files.
- **Permission required or profile unavailable:** check `status` and `help`. Ask the player to change access only if the task needs it.
- **Game or manager busy:** close the game before edits. Finish setup or the broken-mod test, wait for downloads and pending changes, and resolve recovery or placement problems in NNOMM. Do not edit the manager's files directly.
- **No complete reply, or verification or save failed:** do not repeat a change blindly. Check the Library, active profile and deployed files first. Use `inspect` if permitted. A lost reply does not mean the operation failed.
