# Pulling from the server

A tree usually grows on a live server: you change something in the GUI, try it, change it again, and when it works you copy it into the tree by hand, from Studio or the raw XML editor. **`midgie pull`** does the copying in the other direction. It reads the objects your files describe from the server and changes the files to say what the server says, for the items they declare. `git diff` then shows what changed on the server, and `git add -p` takes what you want.

```bash
midgie pull config/ --url https://dev.mp.example/midpoint
git diff
```

A plain `pull` only updates: it adds nothing to a file and creates no file. A tree that declares a tenth of the system configuration stays a tenth of it. To bring in what the tree does not hold yet, add [`--import`](#bringing-in-what-the-tree-does-not-hold---import).

Every file is treated alike. There are no special folders and no generated files: a file `pull` wrote is yours from then on, to edit, move or split like one you wrote yourself.

## What pull changes in your files

Where a file and the server disagree about an item the file declares, `pull` changes the file to say what the server says — and nothing else in it. A file keeps its shape: an item it declares takes the server's value, one the server no longer holds goes, and nothing is added.

- A changed value is rewritten where it stands. For a structured value, the elements are compared with the server's one by one and only what differs is rewritten: a mapping whose script changed on the server keeps its `<expression>`, `<script>` and `<code>` elements, and only the code inside the CDATA section changes.
- A value, list entry or item the server no longer holds is removed, with its line when it stood alone on it. A container left with nothing in it goes whole.
- A list entry without a natural key, paired with the server's by container id alone, is written whole where the old one stood, indented the way the file indents.

Everything else stays as it was: comments, blank lines, attribute order, namespace prefixes, CDATA sections, line endings and a byte-order mark. A rewritten element is written with the file's own namespace prefixes where the file binds the namespace (`type="RoleType"`, not `type="c:RoleType"`, in a file whose default namespace is midPoint's); a prefix the file has no binding for brings its own declaration. A comment inside a value that is rewritten is lost, and `pull` says so.

```diff
     <org oid="…">
         <name>Sales East</name>
         <!-- moved in spring -->
-        <locality>Berlin</locality>
+        <locality>Leipzig</locality>
         <costCenter>4711</costCenter>
```

Some disagreements stay as they are, and `pull` names them: items the policy marks `apply=on-create` or `apply=if-absent` (the file holds the value the object is created or filled in with, not the one it has now), and references the file writes as a [search filter](safety.md), which only a deploy can judge against the OID the server holds. Items the server owns are never pulled: operational items and value metadata, protected values (passwords and other encrypted strings), items the server did not send, and items the policy marks [`apply=never`](policy.md#applynever).

An empty element in a file, such as `<activation/>` or `<capabilities/>`, says the same as the server when the server's value holds only such items, for example nothing but `effectiveStatus`. `pull` leaves the element in the file, and the list entry around it with its container id, as deploy sees no difference there either. It never writes such an element itself. An empty element still counts where the server holds the value empty too, such as `<cleanup/>` in a task's `work`, and where the server holds nothing there at all: in that case `pull` removes it.

**Git is the safety net, so it is required.** `pull` edits only a file that is committed as it stands: a file outside a git repository, or one with changes of its own not yet committed, is left alone — with a warning naming what would change — and so is the rest of that object. Commit or stash first; then `git diff` shows exactly what the pull did, and `git checkout` undoes it.

**Verify, or refuse.** Every edited file must read back as the file with the server's values put in. If it does not — or an edit cannot be placed, or the file is in an encoding other than UTF-8 — `pull` writes nothing for that object, says which file and what would have changed, and exits 2.

**Conflicts.** One disagreement has no right answer: a list where the tree holds entries the server does not, **and** the server holds entries the tree does not, with nothing to pair them — typically a list entry without a natural key that someone edited on the server. Taking the server's entry into the file would be a guess at which one it replaces. `pull` leaves that object's files as they were, says which list it is, and exits 2. Deploy the tree (the file's version wins) or bring the file in line with the server by hand, then pull again.

**An object the server does not hold** is named in a note, and its files stay: on its own, `pull` cannot tell an object deleted on the server from one that has not been deployed yet. [`--purge`](#deleting-the-files-of-deleted-objects---purge) can, on a server that tracks the tree.

## Bringing in what the tree does not hold: `--import`

```bash
midgie pull . --import --url https://dev.mp.example/midpoint
```

`--import` does everything a plain pull does, and then adds what no file of the tree declares. That is two different things:

**What is missing of an object you have.** The server's role holds a description, three inducements and an approval policy; your file declares the description. The rest goes into a file of its own for that object, in the import folder:

```
config/
  roles/sales-manager.xml                                  ← yours: the description
imported/
  RoleType/Sales Manager.4f0c…91d2.xml                     ← written by --import: everything else
```

The two files together are the whole role, and they deploy as one object, as [fragments](commands.md#apply-order-and-fragments) always do. When that file is already there, what is new on the server is **added to it**: after the last element of the same name, else where the schema orders it, indented the way the file indents — and nothing else in the file changes.

**Objects the tree has no file for.** A role someone created in the GUI is written to the same folder, whole. This happens only when the run is the **whole tree**: a run over part of it names its objects, and a new one is not among them. Which types are looked through is the policy's [`import`](#which-objects-are-imported) knob; by default, the configuration types.

What is brought in is the object as the server holds it, minus what deploy never writes anyway: operational items and value metadata (`_metadata`, `metadata`), the object's `version` and every container id, protected values, items the server did not send (`incomplete`), and items the policy marks [`apply=never`](policy.md#applynever).

### The import folder

New files land in `imported/` in the tree's root, as `<Type>/<name>.<oid>.xml`: the type as the schema names it (`RoleType`), the name as the GUI shows it with characters a file system refuses replaced by `_`, and the OID to make it unique. Another place is `import-dir` in the tree's `.midgie.properties` (read relative to that file), or `--import-dir DIR`:

```properties
# .midgie.properties at the repository root
import-dir = config/unsorted
```

The tree's root is the folder of its `.midgie.properties`, else the git repository's top folder. Where neither exists, `--import` needs `--import-dir`.

**The folder is only where new files land.** midgie attaches no meaning to it afterwards. Move a file to where it belongs, rename it, cut it into three: `pull` finds an object by what a file declares, never by where the file lies or what it is called. Once you have moved an object's file out of the folder, the next thing that is new on the server for that object goes into a fresh file there, holding only what is new.

To take over one item, move its element from the imported file into a file of your own. To take over nothing and still see when the server changes, leave the imported files where they are and pull.

### Which objects are imported

The policy's `import` knob decides, per object:

| | without a rule | `import=yes` | `import=if-referenced` | `import=no` |
|---|---|---|---|---|
| an object in the run | what is missing of it is brought in | the same | the same | left the part of it the tree declares |
| an object the tree has no file for | not imported | imported | imported when an object of the tree refers to it | not imported |

Objects the tree has no file for are only looked for on a run over the whole tree.

```
# roles are curated by hand here: nothing is added to them, and no new ones come in
RoleType/*  import=no
# but this one is taken whole
RoleType/Sales Manager  import=yes
# users are data, but this service account is configuration
UserType/svc-reporting  import=yes
```

An `import=yes` rule makes `pull --import` list every object of the types its selector names. midgie ships `import=yes` for the types that hold configuration — system configuration, security and value policies, archetypes, roles, services, object templates and collections, dashboards, reports, function libraries, resources, connector hosts, lookup tables, marks, policies, message templates, forms, certification definitions, schemas, tasks and sequences — and for none of the types that hold data or belong to one server (users, shadows, cases, nodes, connectors, orgs, …). A line of your own with the same selector overrides one of them (`TaskType/*  import=no`), and the [whole list](policy.md#built-in-rules) is in the policy `init --write-policy` writes. A type the server does not serve, such as one that is new in a later midPoint line, is skipped. A rule naming an object by OID decides for that object but never makes `pull` list a type. midgie's own [state](removal-detection.md) is never imported.

**`if-referenced` brings in what the tree needs and nothing else of a type.** `pull --import` follows the references of the objects it holds — an inducement's target, a resource an archetype constructs, the function library a mapping calls — and takes in a target the policy imports when referenced; then that object's references, until nothing new turns up. So a tree can hold the roles its archetypes induce without every role of the server:

```
RoleType/*  import=if-referenced
OrgType/*   import=if-referenced
```

A reference to something the policy does not import — a task's owner, a resource's connector — is left as it is; `-v` lists them. A reference inside a script, by a name or an OID in its code, is not followed.

`import=no` is how an object stays partial on purpose. Without it, `--import` fills up every object in the run: pull a folder holding one fragment of the system configuration with `--import`, and the other 95% arrives in `imported/`. Either leave `--import` off for such a run, or say `SystemConfigurationType/*  import=no`.

Some items change on their own: a sequence counts up, a resource caches what its connector can do. midgie's built-in rules cover the ones it knows: `apply=never` items are neither pulled nor deployed, and an `apply=on-create` item such as a sequence's `counter` comes in once with `--import` — as the number a new server would start at — and is not touched again. Where an object of yours shows a change on every pull, keep the item out the same way (`TaskType/*/activityState  apply=never`), or the object with `import=no`.

### What a plain pull tells you

Without `--import`, `pull` counts the objects of the run that hold more on the server than the tree declares, and says so in one line; `-v` names the items. Nothing is written for them. Objects the tree has no file for are not looked for at all, so a plain pull reads only the objects it was given.

## Deleting the files of deleted objects: `--purge`

```bash
midgie pull . --purge --dry-run      # which files would go
midgie pull . --purge
```

`--purge` deletes the files of objects that are gone from the server. Deleting files is the one thing `pull` does that loses work if it is wrong, so it runs only when all of this holds, and says which part does not:

- **The run is the whole tree** (another [profile](configuration.md#profiles)'s folders aside). Every file of a deleted object is then in the run, and none is left behind to create half an object on the next deploy.
- **Nothing is uncommitted** in the tree. `git status` after the pull shows exactly what was deleted, and `git checkout` brings it back.
- **The server tracks the tree** (`midgie init --create-state`). An object deleted on the server and one you have not deployed yet look the same from here: neither is on the server. The record of what this tree deployed there tells them apart, and **only an object with such a record has its files deleted**. A file you wrote yesterday for a role that does not exist yet stays, with a note. So does everything when you pull from the wrong server by mistake: nothing in the tree was deployed there.

A file without an OID is looked up by name, and a rename on the server looks like a deletion. The record holds the OID the object was deployed as, so `pull` checks by that: a renamed object keeps its file, with a warning naming the new name. Where the record holds no OID — the file was last deployed by an earlier midgie — the file stays too, until one more deploy has recorded it.

Files of the same object in another profile's folder — another stage's part of it — are not in the run and are not touched: that an object is gone from dev says nothing about prod.

**Deleting travels.** Once the files are gone and committed, the next deploy to another tracked server finds the object [dropped from the tree](removal-detection.md) and removes it there too. That is the point, and the reason to read the commit before pushing it. `--purge` works on the command line only: no config file or profile may set it.

## Pulling part of a tree, and stages

A pull over part of a tree does for those files exactly what a pull over all of it would: each file is brought in line with the server on its own.

With `--import`, what is *missing* of an object depends on every file the tree has of it, so the object's files outside the run are read too — read, never edited — and what they declare is not brought in a second time. The object's file in the import folder is the one exception: `--import` adds to it wherever the run's paths point. New objects are only looked for when the run covers the whole tree.

As with deploy, a folder that belongs to another [profile](configuration.md#profiles) — another [stage](staging.md)'s part of the tree — is not part of this run's tree: its files are neither read nor missed, and a run over the profile's own folders is a run over the whole tree.

```bash
# pull from dev: what dev's stage files declare is updated in stages/dev and nowhere else
midgie pull --profile dev --import
```

## Two ways to work with it

midgie does not decide what the imported files are for. What you deploy, and under which [scope](strategy.md), does.

**Deploy what you curate; watch the rest.** Keep your own files in one folder and deploy only that. An object whose other files are not in the run is [not complete](strategy.md#full-scope-needs-the-whole-object), so it runs under `--scope present` whatever is asked for, and nothing outside your files is touched. The imported files are your view of the server: `pull --import` and `git diff` show what changed there, and you move into your own files what you decide to own.

```bash
midgie deploy config/ --url https://prod.mp.example/midpoint
```

Mind a pipeline that deploys the repository root: it deploys the imported files with everything else. Point it at your own folder, or put the import folder outside what it deploys.

**The tree is the whole truth.** Deploy everything, and say for which objects the tree is complete with the policy knobs that exist for that:

```
SystemConfigurationType/*  scope=full  multivalue=replace
RoleType/*                 scope=full  multivalue=replace
```

Then an item or a list entry the tree lacks was added on the server since the last pull, and the deploy removes it. Items marked `apply=never` are never touched either way.

Both can live in one tree, per type or per object.

## Deploying back to the server you pull from

Deploying a tree overwrites the server with what the tree says. On a test or production server that is the point. On the server you pull from, it can lose work: you pull from dev, a colleague goes on changing things in the GUI, and your next deploy to dev would quietly undo all of it.

So for every change a deploy would make, midgie asks **whose change it is**. It compares three states of the item: what the **server** holds now, what the **last deploy** wrote, and what the **tree** says.

| server | last deployed | tree | what happened | deploy |
|---|---|---|---|---|
| Berlin | Berlin | Hamburg | you changed the file | sends your change |
| Leipzig | Berlin | Berlin | someone changed the server since the last deploy | would undo their change |
| Leipzig | Berlin | Hamburg | both changed it | would overwrite their change with yours |

More precisely, a change is **yours** when the server holds a value your tree has had since the last deploy: the value that deploy wrote, or the value a commit since then had — the pulled value you then edited, say. Anything else was done outside your tree: in the GUI, or by a deploy from a version your tree does not contain, such as a colleague's commit you have not merged. Only the history since the last deploy counts. A yes/no item, or a phone number that has gone back and forth, has held every value somewhere in a long history, and "ever" would excuse every edit.

The plan shows each change with its states, a list entry named by its key (`logging/classLogger[package=org.example.mail]/level`) where it has one. `--dry-run` and `--plan` list them all; a real run lists only those that are not yours:

```
  error         users/jdoe.xml  UserType/jdoe
                would undo a change made on the server at locality that your tree has not taken in; 'midgie pull' takes it into your files, or deploy with --revert-server-changes to put the tree's version back
                warning: locality: undoes a change made on the server — server "Leipzig", last deployed "Berlin" → tree "Berlin"
                telephoneNumber: your change — server "+49 30 1234", last deployed "+49 30 1234" → tree "+49 30 9876"
```

**On a server the tree is pulled from, such an object is refused**, with exit 2, and nothing of it is sent. `midgie pull` takes the server's change into your files, where `git diff` shows it; or deploy with **`--revert-server-changes`** to put the tree's version back on purpose. That flag works on the command line only: a config file may not set it. A server counts as pulled from once `pull` has recorded itself there, in `midgie-state`. Every other server is only told: the changes are labelled the same way, and deployed.

It compares values, not text or commits. A change your colleague made, copied into your file by hand, is yours as soon as it says the same; formatting does not matter. A copy that differs, by one character, is caught.

What it needs, and what it cannot see:

- **A tracked server** (`midgie init --create-state`) **and a tree in git.** The last deploy is known from the file contents `midgie-state` recorded, looked up in your repository; without either, nothing is checked, and `pull` says so when it cannot record itself.
- **The last deploy must be in your history.** When it was made from a version your tree does not contain, or more than 200 commits ago, only your latest commit counts: anything else on the server is reported as not in your tree's history.
- **A deploy from uncommitted files** is recorded as their committed version, so the check after it is only as exact as that.
- **An edit that sets an item back to a value your own commits had since the last deploy** looks like the tree moving on, and is not caught. Every deploy shortens that window again.
- **An edit made in the seconds between deploy reading an object and writing it** is not caught: midPoint's REST interface has no way to make a write depend on the object being unchanged.
- **`--apply-plan`** replays what `--plan` checked; it does not check again.

## Reviewing with git

Everything `pull` writes is an ordinary file, so git is the review tool:

```bash
midgie pull . --import
git status --short                  # new files: objects and items the tree did not hold
git diff --stat                     # which files changed on the server's account
git add -p                          # take what you want
git checkout . && git clean -fd imported/   # throw the rest away
```

In a new file, items keep the schema's order and list entries the server's. `git config diff.colorMoved dimmed-zebra` shows a block that only moved in dimmed colours, so it is not mistaken for an edit.

## Options and exit codes

`pull PATH… --url URL` (or `pull --profile NAME`) takes the [connection](reference.md#connection-live-modes) and [schema](reference.md#schema-extension-items) options, plus:

| flag | meaning |
|---|---|
| `--import` | also bring in what no file of the tree declares |
| `--import-dir DIR` | where `--import` writes new files; `import-dir` in the tree's `.midgie.properties`; default `imported/` in the tree's root |
| `--purge` | delete the files of objects gone from the server; whole-tree runs on a tracked server only, command line only |
| `--policy FILE` | its `import` rules choose what `--import` brings in, its `apply=never` items are not pulled |
| `--profile NAME` | take the folders, the server and every other setting from a [profile](configuration.md#profiles) |
| `--app NAME` | the deployment's name on the server when it is not the repository's own, as deploy takes it |
| `--dry-run` | print what would change as a diff on stdout; write nothing |
| `-q`, `-v`, `--trace` | quieter, or more detail |

Everything is read before anything is written, so a server that stops answering leaves the files as they were. Exit `0` when the files were written or already in step, `1` under `--dry-run` when something would change, `2` on an error, a file that could not be edited, or a [conflict](#what-pull-changes-in-your-files).
