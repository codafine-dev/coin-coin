# Coin-coin — rubber-duck review in PyCharm

Gerrit-style review comments in PyCharm, answered by Claude Code.

The idea is rubber-duck debugging, except the duck answers. You talk to Claude the way you would talk to a
rubber duck on your desk: small questions, right where they come up in the code. (*Coin-coin* is what a duck
says in French. The project started as 碎碎念, "muttering to yourself".)

You read code and ask questions where they come up. Claude answers under each one
while you keep reading.

## Use

1. Select lines → right-click → **Add Review Comment…** (`Ctrl+Alt+Shift+C`).
   End with `?` for a question, `!` to ask for a change.
   This also works in the diff of the **Commit** tool window (`Alt+0`): right-click on the right side
   (the current version). The left side is the old version, so its line numbers don't match the file and the action is greyed out.
   Lines you only want Claude to *see* (a similar function, a rule): right-click → **Add Reference (No Reply)…**.
   They show as 📌 and go with every Submit as context. Claude never replies to them.
2. Press **Submit** (`Ctrl+Alt+Shift+S`). Claude reads the repo (read-only) and answers every ⚪ thread.
3. Handle each thread, then clean up.

### Colors = who moves next

| | status | next |
|---|---|---|
| ⚪ | waiting for AI | AI (press Submit) |
| 🟣 | AI explained | you read it |
| 🟠 | AI proposes a change | you **Approve** / **Reject** (**Preview** opens PyCharm's diff) |
| 🟢 | changed | you look at it (**History for selection**) |
| ⚫ | resolved (`[DONE]` / `[ACK]`) | nobody, waits for cleanup |
| 📌 | reference (taupe) | nobody, context for the AI |

Replying always goes back to ⚪. Rejecting goes back to 🟣. Approving applies the edits **and writes Claude's summary
`# [DONE] 决定：…` above the code** (one Ctrl+Z for both) → 🟢.
Look at the change, then **✔ Resolved** → ⚫. Replying on 🟢 takes that [DONE] out again.
**Choose card by card, then Submit once.** A click on a card only records your choice (⏳ on the card, **undo** to take it
back). **Submit** then does everything: your choices first, then Claude answers every ⚪ thread.
- On the first Submit, Claude **only answers** (🟣). If a change would fix it, it says exactly what it would change.
- One Approve = the whole change Claude described (the same fix in other places included). When there are real
  alternatives, Claude lists them and you get one **✔ 1. …**, **✔ 2. …** button per option.
- 🟣 **✔ Approve** → on Submit, Claude writes the code and `# [DONE] 决定：…` above it (🟢). Your click is the approval.
  If the patch can't be applied (the code moved), it stays 🟠 for you.
- 🟣 **Acknowledge** → on Submit, Claude writes `# [ACK] 决定：…` (shown on the card before you click), no change → ⚫.
- 🟠 (fallback) **✔ Approve** → the patch is applied + Claude's `[DONE]` → 🟢. **✗ Reject** and **reply** work as before.
- 🟢 **✔ Resolved** → ⚫ right away (no Submit needed: the code and [DONE] are already written). **✔ Resolve all** at the top
  of the dock (and in its toolbar) does it for every 🟢 thread. **reopen** on a ⚫ card brings it back.

The [DONE] / [ACK] text is always Claude's one-line summary (shown on the card before you click), never typed by you.

Marks on top: ❓ choose an option · ✋ AI disagrees · ⭐ worth writing in CLAUDE.md · 💤 the code changed since
(checked each time the file opens; threads follow their code when lines move).

Authors have their own colors (name + dot): **you** blue, **AI** cyan (Claude, GPT, …), **Gerrit reviewers** pink.

### Where things show
- **Gutter**: the line numbers of commented lines in the status color; hover = the conversation, click = the dock.
- **Scrollbar**: a mark per thread in its status color.
- **Coin-coin Files** (left): files with comments → click = code + conversations side by side.
- **Coin-coin** (dock, right): the whole history.

### HTML and Markdown preview: comment on the page, not the tags

On an `.html` or `.md` file, press **Coin-coin Preview** (editor bar at the top right, right-click menu, or **Tools → Coin-coin**).
The page opens in a browser panel on the right. Relative CSS and images load as in a real browser, and the page
reloads shortly after each save.

- Select text in the page → a **🦆 Coin-coin** button appears under it (or press `Ctrl+Alt+Shift+C`).
  The thread goes on the source lines of the blocks you selected (a paragraph, a list item, a table cell…), and keeps the selected text,
  so Claude knows which words you mean. The same text twice on the page is not a problem: each block knows its own lines.
- Commented passages are highlighted in the status color, with a dot in the margin. A click on the dot jumps to the code
  and shows the thread.
- Claude follows the same rule as for code: it answers first, and changes the document (colors, bold, tables, rewording)
  only after you Approve. `[DONE]` / `[ACK]` go in the file as `<!-- [DONE] 决定：… -->`
  (`{# … #}` in Django / Jinja templates, so they never reach the browser).

PyCharm's own Markdown preview belongs to the Markdown plugin, so comments only work in Coin-coin Preview.
The preview needs PyCharm's built-in browser (JCEF). Without it, the rest of the plugin works the same.

### Give the AI another name

Settings → Tools → **Coin-coin** → *AI name* (for example "Woody"). The name shows in threads, notifications and the
Submit button, on old threads too, and the AI is told it goes by that name. Claude Code still does the work.

### Threads follow the commit (Gerrit Change-Id)
A rebase or amend changes the commit hash, but not the `Change-Id: I…` line, and Gerrit uses that line to find the change.
So each thread keeps the Change-Id of the commit that wrote its lines (`git blame`; lines not committed yet → HEAD's change).
Only the threads of the changes in your branch (`upstream..HEAD`) are shown. Check out another change and they hide;
come back, even after a rebase, and they're back, re-anchored by their code (💤 if the code really changed).
The dock says which change you're on; **Show All Changes** shows the others too. No thread id goes in the
commit message: the Change-Id already ties threads and commit together.
Threads with no Change-Id (older ones, repos without Gerrit) always show.

### Finish and clean up
- Claude writes the decisions (`# [DONE] 决定：…` on Approve, `# [ACK] 决定：…` when you click Agree). Longer ones continue on
  lines like `#   more text` (prefix + 2 spaces).
- **Clean Up [DONE] / [ACK]…**: deletes those blocks only (never normal comments), current file or whole project,
  in one command (one Ctrl+Z). Git stays yours: commit with the decisions first, then the cleaned version.

### ⭐ to CLAUDE.md
**Export ⭐ to CLAUDE.md…**: one note per starred thread (the decision, else the AI's answer, with `file:line`).
You edit the text, then it goes under `## Notes from Coin-coin reviews` (one Ctrl+Z). Exported threads show ★.

### Import comments (Gerrit or another AI)
**Import Comments…** → paste, optional reviewer name, preview ("N comments in M files"), Import.
- Gerrit: open `https://<gerrit>/changes/<n>/revisions/current/comments?enable-context=true` in your logged-in
  browser, copy all. Replies join their thread (`in_reply_to`); `unresolved: false` → ⚫. Name empty → Gerrit authors.
- Another AI: one comment per line, `path:start-end | ? or ! | text`. Name = the AI (default Claude).

### Review prompt for another AI
**Copy Review Prompt**: the branch diff (`git diff origin/master...HEAD`), `CLAUDE.md`, the decisions already taken,
and the exact output format above, so the answer imports straight back.
Put your own base template (e.g. Gerrit's review prompt) in `.suisuinian/review-template.md`.

All actions are also in **Tools → Coin-coin**. Threads are saved in `.suisuinian/threads.json`.

## How it works

`claude -p --output-format json --json-schema … --allowedTools "Read Grep Glob Bash(git diff:*) …"` runs in the project
folder. Claude can only read. For changes it returns exact edits (`old_string` → `new_string`); the plugin applies them
only after Approve, and refuses if the old text is gone or appears twice.

Claude CLI is found at `~/.local/bin/claude` (or similar). Override with `SUISUINIAN_CLAUDE=/path/to/claude`.

## Build & install

```bash
export JAVA_HOME=/snap/pycharm-community/current/jbr   # any JDK 21+ works
./gradlew buildPlugin                                  # → build/distributions/coin-coin-0.2.0.zip
./gradlew runIde                                       # try it in a sandbox PyCharm
```

Install: PyCharm → Settings → Plugins → ⚙ → **Install Plugin from Disk…** → pick the zip.

On another computer, point the build at that machine's PyCharm:
`./gradlew buildPlugin -PlocalIde="/Applications/PyCharm.app"` (Mac) or
`-PlocalIde="C:\Program Files\JetBrains\PyCharm 2026.2"` (Windows).

## Later
- [DONE] also answers "Done" on Gerrit and resolves the comment there.

## License

MIT, see [LICENSE](LICENSE).
