# Coin-coin — rubber-duck review in PyCharm

Gerrit-style review comments in PyCharm, answered by Claude Code.

The idea is rubber-duck debugging, except the duck answers. You talk to Claude the way you would talk to a
rubber duck on your desk: small questions, right where they come up in the code. (*Coin-coin* is what a duck
says in French. The project started as 碎碎念, "muttering to yourself".)

You read code and ask questions where they come up. Claude answers under each one
while you keep reading.

## Use

1. Select lines with the mouse → a picture pops up under the selection (the Coin-coin duck, or your own picture).
   **Click it** = **Add Review Comment…**, **right-click it** = **Add Reference**. Typing, scrolling or clicking elsewhere hides it.
   Right-click → **Add Review Comment…** and `Ctrl+Alt+Shift+C` still work.
   End with `?` for a question, `!` to ask for a change.
   This also works in the diff of the **Commit** tool window (`Alt+0`): right-click on the right side
   (the current version). The left side is the old version, so its line numbers don't match the file and the action is greyed out.
   Lines you only want Claude to *see* (a similar function, a rule): right-click → **Add Reference (No Reply)…**.
   They show as 📌 and go with every Submit as context. Claude never replies to them.
2. Press **Submit** (`Ctrl+Alt+Shift+S`). Claude reads the repo (read-only) and answers every 🟡 thread.
   Claude also checks **the code you wrote since the last Submit** (the first time: since the review branch, see
   *Review against*). Code that's fine → nothing. Code that should change → a new 🟣 thread on your lines, with the
   patch shown: Approve / Acknowledge as usual. Submit works even with no thread waiting, just to check your code.
   (Coin-coin keeps a git snapshot of your files for this; your index and your files are never touched.)
3. Handle each thread, then clean up.

### Colors = who moves next

| | status | next |
|---|---|---|
| 🟡 | waiting for AI (yellow ring) | AI (press Submit) |
| 🟣 | AI explained | you read it |
| 🟠 | AI proposes a change | you **Approve** / **Reject** (**Preview** opens PyCharm's diff) |
| 🟢 | changed by Claude (older threads) | you: **✔ Approve** or **Acknowledge**, one click closes it |
| ⚫ | resolved (`[DONE]` / `[ACK]`) | nobody, waits for cleanup |
| 📌 | reference (taupe) | nobody, context for the AI |

Gray is only for resolved. Replying always goes back to 🟡. Rejecting goes back to 🟣. Approving applies the edits
**and writes `# [DONE] 决定：…` above the code** (one Ctrl+Z for both) → ⚫ right away: no **Resolved** click.
**Choose card by card, then Submit once.** A click on a card only records your choice (⏳ on the card, **undo** to take it
back). **Submit** then does everything: your choices first, then Claude answers every 🟡 thread.
- On the first Submit, Claude **only answers** (🟣). If a change would fix it, it says what it would change **and the
  card shows the exact patch** under the reply: lines taken out on red, lines put in on green, with the file's line
  numbers (one block per option when there are options). Nothing is applied yet. **Preview change** opens it in PyCharm's diff.
- One Approve = the whole change Claude described (the same fix in other places included). When there are real
  alternatives, Claude lists them and you get one **✔ 1. …**, **✔ 2. …** button per option.
- 🟣 **✔ Approve** → on Submit, **the patch you saw** is applied as it is, with `# [DONE] 决定：…` above it → ⚫. No new
  round with Claude. If the code moved since and the patch no longer fits, Claude writes a fresh one in the same Submit.
  Your click is the approval.
  If Claude answers that it's already done (another thread's patch), the thread closes with your [DONE].
  If the patch can't be applied (the code moved), it stays 🟠 for you.
- 🟣 **Acknowledge** → on Submit, `# [ACK] 决定：…` goes above the code, no change → ⚫.
- 🟠 (fallback) **✔ Approve** → the patch is applied + `[DONE]` → ⚫. If every edit is already in the file (old text
  gone **and** new text there: another patch did it), it closes with [DONE] and asks you to check. If the old text is
  just not found (copied wrong, ’ for '), it stays 🟠 with a warning: never a [DONE] for a change that isn't there. **✗ Reject** and **reply** work as before.
  Once applied, the thread keeps the Before / After of each edit.
- 🟢 **✔ Approve** → you agree with the change: your `[DONE]` → ⚫ (no Resolved click). **Acknowledge** → seen, not yours:
  `[ACK] Seen.` → ⚫.
- **■ Resolved** (any card) → ⚫ now: nothing sent to the AI, nothing written. **🗑 delete** removes the thread.
  **reopen** on a ⚫ card brings it back.

Your choice ends the thread: it shows as **your** last line, `Lin · [DONE] 决定：…` or `Lin · [ACK] 决定：…`, and Claude adds
nothing after it. The 决定 text is Claude's one-line summary (shown on the card before you click), never typed by you.

The dock lists, top to bottom: your turn (🟣 🟠) → your answer is in, AI's turn (🟡, and ⏳ choices not submitted yet)
→ 📌 references → ⚫ resolved. After an Approve and after Submit it scrolls back to the top.
A comment you write belongs to the commit you're on, so it never hides from the dock.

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
reloads shortly after each save, of the page or of one of its own CSS, scripts or pictures (never an old copy from
the cache). **Reload** in the preview bar draws it again if needed. A built site's root paths (`href="/styles.css"`) work too: Coin-coin finds the
folder above the page that holds the file (for example `dist/`). It doesn't need PyCharm Pro.

Reviewing a built site (a `dist/` page made by a generator)? Comment on the **source** file (`.md`) instead when you
can: a change Claude makes in the built page is lost at the next build.

- Select text in the page → the same pop-up picture appears under it (or press `Ctrl+Alt+Shift+C`).
  The thread goes on the source lines of the blocks you selected (a paragraph, a list item, a table cell…), and keeps the selected text,
  so Claude knows which words you mean. The same text twice on the page is not a problem: each block knows its own lines.
- Commented passages are highlighted in the status color, with a dot in the margin. A click on the dot jumps to the code
  and shows the thread.
- Claude follows the same rule as for code: it answers first, and changes the document (colors, bold, tables, rewording)
  only after you Approve. `[DONE]` / `[ACK]` go in the file as `<!-- [DONE] 决定：… -->`
  (`{# … #}` in Django / Jinja templates, so they never reach the browser). Inside a Kwyk `<context>` it is `# [DONE] …`
  (Python), in `<script>` `// …`, in `<style>` `/* … */`: an HTML comment there would break the code.

PyCharm's own Markdown preview belongs to the Markdown plugin, so comments only work in Coin-coin Preview.
The preview needs PyCharm's built-in browser (JCEF). Without it, the rest of the plugin works the same.

### Project skills (the project's conventions)

**Settings → Tools → Coin-coin → Skills**: one or more files (`;` between them) the AI gets on every Submit, e.g.
`.claude/skills/patch-review/SKILL.md`. A relative path starts from the project folder, so one setting serves every
project; a project without that file just skips it. The plugin reads the files itself and adds them to the rules:
the AI applies their conventions to its answers and proposed edits (a "review only" skill still only gives its rules).
Without any skill, the AI still has to follow the project's patterns: it looks for 1-2 places in the repo that do the
same kind of thing, does it their way, and names the example.

### Your own pop-up picture

**Settings → Tools → Coin-coin → Picture**: pick a PNG, JPG or GIF (Woody today, Buzz tomorrow). You see it before you
press Apply. **Size** sets its height; **Back to the duck** empties the field. Untick **Pop up when I select lines**
to turn the pop-up off. The picture is used in the editor and in Coin-coin Preview.

### Give the AI another name

Settings → Tools → **Coin-coin** → *AI name* (for example "Woody"). The name shows in threads, notifications and the
Submit button, on old threads too, and the AI is told it goes by that name. Claude Code still does the work.

### Threads follow the commit (Gerrit Change-Id)
A rebase or amend changes the commit hash, but not the `Change-Id: I…` line, and Gerrit uses that line to find the change.
So each thread keeps the Change-Id of the commit that wrote its lines (`git blame`; lines not committed yet → HEAD's change).
A commit without a Change-Id is known by its hash.

**The threads of your whole branch (`upstream..HEAD`) are shown.** Coin-coin commits after each approved change (see below),
so your threads end up on several commits: they all stay in view. Check out or rebase onto another branch → you see
its threads (often none). The others stay saved in `threads.json` and come back when you come back to their commit,
even after it was rebased or amended (same Change-Id).
- **New commit on top**: comments written before `git commit` move to the new commit when it wrote their lines, so they stay.
- **Push**: nothing is lost. HEAD is still the current commit, even when it equals upstream.
- **Reset / pull another commit to review**: you see only its threads (often none). The old change's threads wait in
  `threads.json`, even once it is merged or on no branch anymore. Only commits without a Change-Id (known by their
  hash, which an amend changes) keep their threads visible once merged or rewritten, so they don't get lost.

The dock says which commit you're on and how many threads are hidden. It updates by itself on checkout, commit, amend
and rebase, and when you come back to PyCharm from a terminal. No thread id goes in the commit
message: the Change-Id already ties threads and commit together.

### A commit after each approved change
Every patch you approve is committed, so each batch is an undo point. One Submit that applies several patches = one commit.
- **Only the files the patches changed** are committed. Your other work, staged or not, stays as it is.
  (Your own unsaved edits *in those same files* go in with the patch.)
- **GitHub repo** (no Change-Id): a new commit `coin-coin: <decision>`. Push when you're done: every commit is kept.
- **Gerrit change** (HEAD has a Change-Id and isn't on the remote yet): the commit is **amended**. It stays one change
  with one Change-Id, and the threads stay attached. Push to Gerrit yourself when it's finished.
  A commit already on the remote is never rewritten: Coin-coin makes a new commit instead.
- Each file goes to **its own repo**: a project folder inside a bigger folder (a vault) is committed in the project's repo.
- Nothing is ever pushed. Nothing happens during a rebase or merge, or on a detached HEAD (a notification says so).
- Turn it off in **Settings → Tools → Coin-coin → Commit after each approved change**.

### Finish and clean up
- Claude writes the decisions (`# [DONE] 决定：…` on Approve, `# [ACK] 决定：…` when you click Acknowledge). Longer ones continue on
  lines like `#   more text` (prefix + 2 spaces).
- An approved patch gets the same `[DONE]` above **every block it changed**, in every file, not only above the
  thread's code. So any changed line tells you which decision made it. Edits on lines next to each other share one
  `[DONE]`. When you reply to the thread again, all its `[DONE]`s come out of the code.
- A `[DONE]` written by another thread doesn't block a proposal any more: the edit skips it and keeps it in place.
- `[DONE]` / `[ACK]` lines are never reviewed as your new code: adding, reformatting or deleting them opens no thread.
- **Clean Up [DONE] / [ACK]…**: deletes those blocks only (never normal comments), current file or whole project,
  in one command (one Ctrl+Z). A comment that a code formatter broke (`< !-- [DONE]`, one word per line) is found too.
  When a block can't be deleted safely (no end found, code on the same line), it stays and the message says where. Git stays yours: commit with the decisions first, then the cleaned version.

### ⭐ to CLAUDE.md
**Export ⭐ to CLAUDE.md…**: one note per starred thread (the decision, else the AI's answer, with `file:line`).
You edit the text, then it goes under `## Notes from Coin-coin reviews` (one Ctrl+Z). Exported threads show ★.

### Import comments (Gerrit or another AI)
**Import Comments…** → paste, optional reviewer name, preview ("N comments in M files"), Import.
- Gerrit: open `https://<gerrit>/changes/<n>/revisions/current/comments?enable-context=true` in your logged-in
  browser, copy all. Replies join their thread (`in_reply_to`); `unresolved: false` → ⚫. Name empty → Gerrit authors.
- Another AI: one comment per line, `path:start-end | ? or ! | text`. Name = the AI (default Claude).

### Review prompt for another AI
**Copy Review Prompt**: your work, `CLAUDE.md`, the decisions already taken, and the exact output format above,
so the answer imports straight back. "Your work" = your commits since the review branch + what isn't committed yet
(new files too). The review branch is set in **Settings → Tools → Coin-coin → Review against**
(default `origin/recette; origin/refonte; origin/master; origin/main`): the one closest to your commit wins, the
first listed on a tie, and a branch the project doesn't have is skipped. Never the whole history since master.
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
./gradlew buildPlugin                                  # → build/distributions/coin-coin-0.3.0.zip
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
