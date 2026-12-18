# When Claude stops: getting it back from your phone

Claude Code can stop for a lot of reasons: a crash, the out-of-memory killer,
the desktop app quitting, a reboot. Helm keeps a way back that doesn't depend
on any of those:

- **Claude RC** (`claude-rc` service) is a Claude Remote Control server that
  runs on its own, outside the Claude desktop app. It starts at boot, comes back
  10–15 seconds after it's killed, and serves the `~/Helm` folder.
- **Helm** starts at boot, not at login, and restarts itself if it stops.
- **A watchdog** checks every 2 minutes. If Helm is down or not answering, it
  restarts Helm. It starts Claude RC if it's stopped and restarts it if it's stuck
  (at most once every 30 minutes, and never while extra sessions are open). It
  also starts the va-server tunnel again if it stopped.
- The out-of-memory killer and systemd-oomd pick other programs before Helm,
  Claude RC and the watchdog.

## On your phone

1. **Usually there's nothing to do.** Open the Claude app → **Code**. The
   environment **Helm · main** on this PC is there, with a ready session called
   **fedora rescue**. Type into it or start a new one.
2. **If it isn't there:** open Helm → **Apps** → **Claude RC: restart**. After
   5–30 seconds it shows `connected`. Go back to the Claude app.
3. **PC + Claude status** shows everything at once: Claude RC, Helm, the tunnel,
   the desktop app, memory, and the watchdog's recent fixes.
4. **Start Claude desktop app** brings the desktop app back if it quit. It only
   works while you're logged in at the PC. Then turn Remote Control back on for
   the desktop session you want.
5. **Is a question waiting on its screen?** **Claude RC: status + screen** shows it,
   and **Claude RC: press Enter** answers it with the default.

Tip: put **Claude RC: restart** and **PC + Claude status** on the **PC: my
buttons** widget (long-press the home screen → Widgets → Helm). The widget works
with the Helm app closed.

### Picking up a conversation that died

When the desktop app dies, its sessions go with it, but their transcripts stay
in `~/.claude/projects/`. Start a session through Claude RC and ask Claude to
read the last transcript of that project and carry on. Afterglow's transcripts,
for example, are in `~/.claude/projects/-home-admin-afterglow/`.

## If even that fails

1. **The Helm app can't connect at all, at home or away.**
   - Wait 3 minutes and try again. After a crash or a reboot, everything comes
     back by itself within about 2 minutes, with no login needed. The screen
     view is the exception: it needs someone logged in at the PC.
   - At home, tap **Wake** in Helm in case the PC is asleep or off.
   - Try the Claude app directly: Claude RC doesn't need Helm. If **Helm · main**
     is online, start a session and ask Claude to run
     `systemctl --user restart helm`.
2. **Neither Helm nor the Claude app's PC environment answer for 5 minutes.**
   Then the PC is frozen, off, or offline. To check from va-server, run
   `ssh va-server`, then `curl -s 127.0.0.1:18765`. If that prints `Helm ... is
   running`, the PC and the tunnel are fine and the problem is on the phone's
   side. If nothing comes back, the PC or its internet is down. Then someone at
   home has to restart it (hold the power button 5 seconds, then press it once).
   After it boots, everything starts again without anyone logging in.
3. **At the PC:**
   ```bash
   ~/.local/share/helm/helm-rescue status       # everything at a glance
   ~/.local/share/helm/helm-rescue rc-restart   # restart Claude RC
   systemctl --user restart helm                # restart Helm
   tmux -L claude-rc attach                     # see Claude RC's screen (Ctrl-b d to leave)
   ```
   Logs: `~/.local/state/helm/rescue.log` (every fix and every time Claude RC
   exited, with its last screen), and
   `journalctl --user -u claude-rc -u helm -u helm-watchdog`.

## Settings

The settings live in `~/.config/helm/claude-rc.env`, one `KEY=value` per line:

| Setting | What it does |
|---|---|
| `RC_DIR` | The folder Claude RC serves (default `~/Helm`). It must be a folder Claude already trusts. After changing it, tap **Claude RC: restart**. |
| `KEEP_UNITS` | Other services the watchdog starts again if they stop (here: `jellyfin-tunnel.service`). |
| `RC_NAME` | The name of the ready session (default `fedora rescue`). |
| `RC_ARGS` | Extra `claude remote-control` options, for example `--permission-mode acceptEdits`. |

- To pause the watchdog, run `touch ~/.local/state/helm/watchdog-off`. Delete the
  file to resume it.
- To turn Claude RC off, run `systemctl --user disable --now claude-rc`. The
  watchdog then leaves it alone. Tapping **Claude RC: restart** turns it back on.
- Only one Claude RC can serve a folder. If you start `claude remote-control`
  by hand in `~/Helm`, the service waits for it to exit (status shows "another
  claude remote-control serves Helm"). **Claude RC: restart** replaces your
  manual one.

## Limits

- Restarting Claude RC ends the sessions running in it. The watchdog restarts it
  only when it's clearly broken, and not while extra sessions are open.
- A user service can't lower its out-of-memory score below 100; other programs
  are at 200, ComfyUI at 1000. If memory runs out so badly that the kernel kills
  the user session itself, nothing survives: the PC needs a restart.
- Away from home, everything goes through the tunnel to va-server and the PC's
  internet connection. **Wake** works only on home Wi-Fi.
- If Claude RC ever says it needs a login, run `claude` at the PC and then
  `/login`.

## The pieces

| File (in `pc/`) | Installed to | What it does |
|---|---|---|
| `helm.service` | `~/.config/systemd/user/` | Helm. Starts at boot, `Restart=always`, OOM score 100, oomd avoids it. |
| `helm-login.service` | same | Restarts Helm when you log in, so it has the desktop for the screen view, clipboard and apps. |
| `claude-rc.service` | same | Claude RC in tmux (socket `claude-rc`). Starts at boot, `Restart=always`. |
| `helm-watchdog.timer` / `.service` | same | Runs `helm-rescue watchdog` every 2 minutes. |
| `helm-rescue` | `~/.local/share/helm/` | Everything above and the phone buttons. Run it without arguments for a status. |
| `install-rescue.sh` | (run it) | Installs or updates all of this and the phone buttons. Safe to run again. `update.sh` and `install.sh` run it. |
