# Using midgie with midPoint Studio

[midPoint Studio](https://github.com/Evolveum/midpoint-studio) is an IntelliJ IDEA plugin that knows midPoint: completion and validation from the midPoint schema, Groovy and Axiom query support inside scripts and filters, references by OID, the server log, traces, test resource. midgie moves configuration between files and a server, item by item, and only what the files declare. Used together, a tree is the one copy of the configuration: edited in Studio, deployed to a development server and pulled back from it by midgie, and taken on to test and production by the same files.

## Who does what

| | Studio | midgie |
|---|---|---|
| Editing objects | completion, validation, Groovy, Axiom, OID references | — |
| Files to server | — (its Upload sends whole objects, see [below](#what-to-leave-alone)) | `deploy`: the items the files declare, nothing else |
| Server to files | — (its Refresh and Download write whole objects) | `pull`: the items the files declare; `pull --import` for the rest |
| Looking at the server | server log, traces, test resource, recompute, bulk actions | `diff`, `deploy --dry-run` |
| Test and production | — | the same tree, another [profile](configuration.md#profiles) |

## Setting up a project

The project IntelliJ opens holds the tree in a folder of its own, `objects/` as in Studio's own projects, and beside it a `pom.xml`, IntelliJ's `.idea` folder and Studio's credentials file. Keeping the tree apart keeps what midgie deploys apart from what the editor needs, and `init --write-idea` sets that layout up.

```
my-project/                ← the folder opened in IntelliJ
  pom.xml                  ← written by init --write-idea
  .gitignore               ← keeps credentials.kdbx out
  credentials.kdbx         ← Studio's accounts, encrypted
  .idea/                   ← IntelliJ's, and Studio's environments
  objects/                 ← the tree
    .midgie.properties     ← profiles = dev, test, prod
    …
```

**1. Let midgie set the project up.** From inside the tree, or from the project folder:

```bash
cd objects
midgie init --write-idea ..          # the project folder; without a value, the working directory
```

First the layout. It asks before it changes it (`--yes` answers for you; without a terminal and without `--yes`, it leaves the layout as it is and says so):

- **A tree at the project folder's root**, its `.midgie.properties` beside where the pom goes, is moved into `objects/`: the `.midgie.properties`, every midPoint XML and XSD file at the top, every folder holding one, and what the tree's config names by a relative path, a policy file say. The project's own files stay: `.git`, `.idea`, a README, folders without midPoint XML. A relative path in the config that points outside the project would mean something else from `objects/`, so a tree with one is not moved, and the run says which. Commit the move before the next pull or deploy. midgie tracks the moved files as moved, not as removed; only the rollback plans of deploys made before the move stay with the old paths.
- **A project folder without a tree** gets an `objects/` with a tree-local `.midgie.properties`, ready for its `profiles = …`. An `objects/` already there, as in a project Studio created, gets just the file.

Then it writes three things into the project folder:

- **`pom.xml`**, depending on midPoint's `model-impl` in the version midgie bundles. Studio does not carry midPoint's schema itself: it finds the XSDs among the project's libraries, and without them every midPoint namespace in a file is marked "URI is not registered". The same dependency gives Groovy completion for `midpoint.` and `basic.`.
- **Studio's environments**, in `.idea/midpoint.xml`: one per profile the tree's `.midgie.properties` declares, named like the profile, going to the server your config gives it (`prod.url` in `~/.midgie.properties`), with `insecure` as Studio's *Ignore SSL errors*. Profiles that only your own file declares, those of other trees, stay out, and so does a profile without a server, with a note. No account or password goes there: Studio keeps those in its own encrypted store and asks for them.

- **`/credentials.kdbx` in `.gitignore`.** Studio keeps the accounts of its environments in that file in the project folder, encrypted with its master password; in the repository, anyone with a clone could try that password offline.

It also adds `/midpoint.xml` to `.idea/.gitignore`: the environments name servers from your own config, and committed, every clone would get them. If the file is committed already, the run says how to stop that.

**Run it again whenever the profiles change.** An existing `pom.xml` only has its `midpoint.version` brought to the version midgie bundles; everything else in it is yours, a connector dependency added for completion in scripts, say. Only environments named like a profile are changed, and they keep their identity; others you added in Studio, and which one is selected, stay as they are.

**2. Open the project folder in IntelliJ.** It loads `pom.xml` as a Maven project and downloads the dependencies, which takes a while the first time. Studio then offers its MidPoint facet ("Frameworks detected"); accept it, or add it under Project Structure → Facets. Running `init --write-idea` while the project is open, let IntelliJ reload what changed.

**3. Pick an environment and sign in.** Select one in Studio's environment list in the toolbar, enter the account in its settings, and run Test Connection. midgie leaves the account to you on purpose: Studio stores it in its encrypted `credentials.kdbx`, not beside the environment, and Studio does not ask for a password it has not got, so a Test Connection before this fails to sign in. The account stays with the environment when `init --write-idea` runs again. Studio reads the extension schemas and connector schemas from that server, so completion inside `<extension>` and a resource's connector configuration works from then on.

**4. Install the tools** (see [below](#the-tools)), so pull, deploy, diff and rollback are a right-click away.

## Working day to day

1. **Edit in Studio.** Completion and validation come from the schema; a red mark is worth reading before a deploy.
2. **Look, then deploy.** Right-click the file or folder → midgie → **Deploy: dry run**, read the plan, then **Deploy**. Only the items your files declare are sent.
3. **Test with Studio** against the same server: the server log, traces, Test Resource, recompute.
4. **Changed something in the GUI?** Commit or shelve what you are editing, then **Pull** the file or folder. The Commit tool window (⌘0) shows what the server changed, file by file; take what you want, line by line, and discard the rest. See [Pulling from the server](pull.md).
5. **Created something in the GUI?** **Pull with import** on the tree's root folder writes it to `imported/`. Move the file where it belongs; midgie finds an object by what a file declares, not by where it lies.
6. **Changed an extension schema?** Deploy it, then run Test Connection in Studio: that reloads Studio's caches, which otherwise refresh after their time to live (Settings → midPoint → Cache TTL, ten minutes).
7. **Went wrong?** **Rollback** on the same file or folder you deployed puts the server back.
8. **On to test and production.** The same tree, deployed with another profile: `midgie deploy --profile prod --dry-run`, then without `--dry-run`. A pipeline is the better place for that than a right-click; see [Staging across environments](staging.md).

## The tools

The tools are one file, [`ide/intellij/midgie.xml`](../ide/intellij/midgie.xml), of IntelliJ's External Tools. IntelliJ reads them from its settings folder, one file per group, at start-up. Close IntelliJ, copy the file there, start it again:

```bash
# macOS; the folder name carries the IDE's version
cp ide/intellij/midgie.xml ~/Library/Application\ Support/JetBrains/IntelliJIdea2026.3/tools/
```

On Linux the folder is `~/.config/JetBrains/<IDE version>/tools/`, on Windows `%APPDATA%\JetBrains\<IDE version>\tools\`. A file of the same name already there is replaced, so look at it first if you defined midgie tools of your own. External Tools belong to the IDE, not to one project: the same tools serve every tree you open.

The tools then sit under **midgie** in the right-click menu of the editor and the project tree, and in the Tools menu. Each can take a keyboard shortcut under Settings → Keymap → External Tools.

| Tool | Runs | Writes |
|---|---|---|
| Diff with server | `midgie diff FILE --profile P --format summary` | nothing |
| Deploy: dry run | `midgie deploy PATH --profile P --dry-run` | nothing |
| Deploy | `midgie deploy PATH --profile P --yes` | the server |
| Pull | `midgie pull PATH --profile P` | the tree's files |
| Pull with import | `midgie pull PATH --profile P --import` | the tree's files, and new files in the import folder |
| Rollback: dry run | `midgie rollback PATH --profile P --dry-run` | nothing |
| Rollback | `midgie rollback PATH --profile P --yes` | the server |

`FILE` and `PATH` are what you right-clicked; `Diff with server` takes a single file, the others a file or a folder. On a folder, `Deploy: dry run` shows what the diff would for each file in it. Right-click the tree's root folder, the one holding `.midgie.properties`, to work on the whole tree, which is what `Pull with import` needs to bring in objects the tree has no file for yet (see [`--import`](pull.md#bringing-in-what-the-tree-does-not-hold---import)).

Every tool runs `midgie` from the `PATH`, in the folder you right-clicked or the folder of the file, so midgie finds the tree's `.midgie.properties` from there as it does in a terminal. Where `midgie` is not on IntelliJ's `PATH`, put the launcher's full path into each tool's Program field in Settings → Tools → External Tools.

**Every tool asks for the profile first,** with `dev` filled in. midgie has no default profile on purpose, so the server a run goes to is always named, and the dialog is where you name it. Cancel stops the tool before it runs. To fill in another profile, change the text after the last `:` in each `$Prompt:…:dev$` of the file, before you copy it, or in the tool's Arguments field afterwards.

**Deploy and Rollback write without a second question.** midgie asks before it writes only in a terminal, and IntelliJ's Run window is not one, so these two tools pass `--yes`. The profile dialog is their confirmation, and it names the profile in capitals for that reason. It shows no changes: run **Deploy: dry run** first and read the plan. The [rollback plan](commands.md#the-rollback-plan-always-on) every deploy leaves behind is what Rollback replays. A deploy belongs to the path it was given, so Rollback undoes the last deploy of the file or folder you right-click: the same one you deployed, not the folder around it.

**The password must come without a prompt**, for the same reason: `MIDPOINT_PASSWORD` in the environment IntelliJ was started with, or `password-file` for the profile in your own `~/.midgie.properties` (`dev.password-file = …`). On macOS, IntelliJ takes over the environment of your login shell when it starts.

In the output of the two deploy tools, the file named in each plan line is a link. IntelliJ only recognises absolute paths made of ASCII letters, digits, spaces, `-`, `_` and `.`; a file whose name holds anything else, an umlaut say, shows as plain text. The paths `pull` prints are relative and are not linked.

## Pull and IntelliJ's saving

IntelliJ saves what you type as you go, so a file you are editing has uncommitted changes almost all the time, and `pull` leaves a file with uncommitted changes alone: it says what would change and exits 2 (see [What pull changes in your files](pull.md#what-pull-changes-in-your-files)). Commit or shelve (Git → Uncommitted Changes → Shelve Changes) before you pull.

After a pull, the Commit tool window is the review. By default it works with IntelliJ's changelists: tick the files, or the lines in a file's diff, that you want to commit. To work with git's staging area instead, tick Settings → Version Control → Git → *Enable staging area*; the window then shows Staged and Unstaged, and a file's diff has a Stage button per change, as `git add -p` does.

## What to leave alone

Three of Studio's actions treat a file as the whole object, and on a tree, whose files declare only what is managed, and may hold one object in several files, they do damage. Do not use them in a midgie tree:

- **Upload** sends the file as the whole object. The object on the server is replaced by what the file declares, and anything another file of the tree, or no file at all, holds of it is gone. Studio's *Update on upload* setting does not help: it diffs the file against the whole server object and removes what the file does not hold.
- **Refresh** writes the whole server object into the file, over what it declared.
- **Download** writes a complete second file for an object the tree already holds. **Pull with import** is the way to bring something in.

Studio's `$(…)` placeholders do not belong in a tree's files either: midgie sends them as they are, and a pull replaces one with the value the server holds. [Staging across environments](staging.md) describes midPoint constants, which do the same job inside midPoint.

Everything else Studio does against a server stays as useful as it was: the server log, traces, Test Resource, recompute, bulk actions from scratch files.
