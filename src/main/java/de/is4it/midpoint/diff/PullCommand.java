/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.evolveum.midpoint.prism.Objectable;
import com.evolveum.midpoint.prism.PrismContext;
import com.evolveum.midpoint.prism.PrismObject;
import com.evolveum.midpoint.prism.PrismObjectDefinition;
import com.evolveum.midpoint.schema.constants.ObjectTypes;

import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/**
 * {@code midgie pull}: bring the tree's files in line with the server.
 *
 * <p>Every file given says something about an object; pull makes it say what the server says about the same
 * items ({@link ManagedProjection}, {@link ManagedFileEditor}): a changed value is changed, one the server no
 * longer holds is removed, and nothing else in the file moves. Nothing is added and no file is created, so a
 * tree that declares a tenth of an object stays a tenth of it. Git is the review: {@code git diff} shows what
 * changed on the server, and a file with changes not yet committed is left alone.
 *
 * <p>{@code --import} also brings in what no file of the tree declares. What is missing of an object the run
 * holds goes to that object's file in the import folder ({@link ImportLayout}), added to it when it exists; for
 * that, every file the tree has of the object counts, the ones outside the run included. And when the run is
 * the whole tree, the objects no file describes are written there too, for the types the policy marks
 * {@code import=yes}. The folder is only where new files land: from then on they are tree files like any other.
 *
 * <p>{@code --purge} deletes the files of objects that are gone from the server — on a whole-tree run with
 * nothing uncommitted, and only where the server's tracking table records that this tree deployed the object
 * there, which is what tells a deleted object from one not deployed yet.
 */
@Command(
        name = "pull",
        mixinStandardHelpOptions = true,
        versionProvider = VersionProvider.class,
        description = "Bring the tree's files in line with the server; with --import, also bring in what the "
                + "tree does not hold yet."
)
public class PullCommand implements Callable<Integer> {

    private static final Logger LOG = LoggerFactory.getLogger(PullCommand.class);

    private static final int EXIT_CHANGES = 1;
    private static final int EXIT_ERROR = 2;

    /** The folder under the tree root that new files go to when nothing names another. */
    static final String DEFAULT_IMPORT_DIR = "imported";

    /**
     * The key prefix of the {@code midgie-state} row saying a tree is pulled from that server — which makes a
     * deploy there refuse to undo an edit the tree has not taken in yet.
     */
    static final String MARKER_PREFIX = "pull:";

    @Parameters(index = "0..*", arity = "0..*", paramLabel = "PATH",
            description = "The tree's files or folders to bring in line with the server.")
    List<File> paths;

    @Mixin
    SchemaOptions schemaOptions;

    @Mixin
    ConnectionOptions connectionOptions;

    @Option(names = "--import",
            description = "Also bring in what no file of the tree declares: the missing items of the objects in "
                    + "this run and, when the run is the whole tree, the objects the tree has no file for.")
    boolean importNew;

    @Option(names = "--import-dir", paramLabel = "DIR",
            description = "The folder --import writes new files to, as <Type>/<name>.<oid>.xml. Default: 'imported' "
                    + "in the tree's root; usually set as 'import-dir' in the tree's .midgie.properties.")
    File importDir;

    @Option(names = "--purge",
            description = "Delete the files of objects that are gone from the server. Only on a run over the "
                    + "whole tree, with nothing uncommitted, and only for objects this tree is recorded as having "
                    + "deployed to that server ('midgie init --create-state').")
    boolean purge;

    @Option(names = "--policy", paramLabel = "FILE",
            description = "Policy file: items it marks apply=never are not pulled, and its 'import' rules say "
                    + "which objects --import brings in.")
    File policyFile;

    @Option(names = "--app", paramLabel = "NAME",
            description = "The deployment's name on the server, as deploy takes it, when it is not the git "
                    + "repository's own.")
    String app;

    @Option(names = "--dry-run",
            description = "Show what would change in the files, as a diff, without writing. Exits 1 if anything "
                    + "would change.")
    boolean dryRun;

    @Option(names = {"--quiet", "-q"},
            description = "Print errors and warnings only.")
    boolean quiet;

    @Option(names = {"--debug", "-v"},
            description = "Log what pull decides per object.")
    boolean debug;

    @Option(names = "--trace", description = "Log everything, HTTP included.")
    boolean trace;

    /** One object pull looked at: what the server holds, and the run's files of it, if any. */
    private static final class Candidate {
        final String typeName;
        final String restType;
        final PrismObject<? extends Objectable> live;
        DeployObject managed;
        /** Why an object the tree has no file for is brought in. */
        String why = "not in the tree yet";

        Candidate(String typeName, String restType, PrismObject<? extends Objectable> live) {
            this.typeName = typeName;
            this.restType = restType;
            this.live = live;
        }

        String oid() {
            return live.getOid();
        }

        String name() {
            return LiveLookup.nameOf(live);
        }

        String label() {
            return typeName + "/" + name();
        }
    }

    /** A change to one file: written anew ({@code before == null}), rewritten, or deleted ({@code text == null}). */
    private record Change(File file, String before, String text, String reason) {
    }

    private Policy policy;
    private boolean failed;
    private int skipped;

    /** Objects of the run the server holds more of than the tree's files declare, on a run without --import. */
    private int withMore;

    /** The objects of the run that the server does not hold. */
    private final List<DeployObject> gone = new ArrayList<>();

    /** The tree's object files, or {@code null} when nothing says where the tree ends. */
    private TreeIndex index;
    private TreeIndex.Run run;

    /** Which folders the config files' profiles work on, and the profile this run was given. */
    private ConfigDefaults.Layout profiles = ConfigDefaults.Layout.NONE;

    /** Where --import writes, and the files already there by OID; {@code null} without --import. */
    private ImportLayout layout;
    private Map<String, File> imported = Map.of();

    @Override
    public Integer call() {
        if (trace) {
            Logging.enableTrace();
        } else if (debug) {
            Logging.enableDebug();
        }
        if (!connectionOptions.isLive()) {
            System.err.println("midgie: pull reads from a server; set --url (or MIDPOINT_URL).");
            return EXIT_ERROR;
        }
        if (connectionOptions.oid != null) {
            System.err.println("midgie: pull reads every object the given files describe; --oid does not apply.");
            return EXIT_ERROR;
        }
        try {
            profiles = connectionOptions.layout();
            paths = profiles.pathsFor(paths);
        } catch (IllegalArgumentException e) {
            System.err.println("midgie: " + e.getMessage());
            return EXIT_ERROR;
        }
        if (paths == null || paths.isEmpty()) {
            System.err.println("midgie: provide at least one PATH: the files or folders to bring in line with "
                    + "the server ('.' for everything here), or a --profile that lists its sources.");
            return EXIT_ERROR;
        }
        try {
            return run();
        } catch (Exception e) {
            String message = (e.getMessage() != null) ? e.getMessage() : e.toString();
            System.err.println("midgie: " + message);
            LOG.trace("pull failed", e);
            return EXIT_ERROR;
        }
    }

    private Integer run() throws Exception {
        PrismContext prismContext = SchemaOptions.newBaseContext();
        policy = Policy.effective(policyFile);

        Discovery.ScanResult scan = Discovery.scan(prismContext, paths);
        if (!scan.unreadable().isEmpty()) {
            scan.unreadable().forEach(this::warn);
            return EXIT_ERROR;
        }
        Map<String, org.w3c.dom.Element> schemaMap = new LinkedHashMap<>();
        Set<String> schemaOids = new HashSet<>();
        List<File> schemaFiles = new ArrayList<>();
        for (SchemaFile schema : scan.schemas()) {
            schemaMap.put(schema.description(), schema.schemaElement());
            schemaFiles.add(schema.sourceFile());
            if (schema.deployable() && schema.fragment().oid() != null) {
                schemaOids.add(schema.fragment().oid());
            }
        }
        schemaMap.putAll(schemaOptions.collectSchemas(prismContext, null));

        MidpointRestClient client = connectionOptions.newClient();
        if (client == null) {
            return EXIT_ERROR;
        }
        if (!quiet) {
            VersionSupport.warnIfMismatch(prismContext, client);
        }
        schemaMap.putAll(schemaOptions.collectLiveSchemas(prismContext, client));
        SchemaSupport.register(prismContext, schemaMap);

        List<String> warnings = new ArrayList<>(scan.warnings());
        List<String> unreadable = new ArrayList<>();
        List<DeployObject> units = DeployObject.group(
                DeployCommand.parseObjects(prismContext, scan, warnings, unreadable));
        if (!unreadable.isEmpty()) {
            unreadable.forEach(this::warn);
            return EXIT_ERROR;
        }
        if (!quiet) {
            warnings.forEach(warning -> note("note: " + warning));
        }

        File root = TreeIndex.rootFor(paths);
        boolean wholeTree = true;
        if (root != null) {
            index = TreeIndex.build(prismContext, root, profiles, List.of());
            run = index.run(units, paths);
            wholeTree = index.covers(run, schemaFiles);
        }
        FileTracking deployed = null;
        if (purge) {
            deployed = deployedFiles(prismContext, client, root, wholeTree);
            if (deployed == null) {
                return EXIT_ERROR;
            }
        }
        if (importNew) {
            if (importDir == null && root == null) {
                System.err.println("midgie: --import needs a folder for new files: nothing says where this tree's "
                        + "root is (no .midgie.properties, no git repository), so pass --import-dir DIR.");
                return EXIT_ERROR;
            }
            layout = new ImportLayout((importDir != null) ? importDir : new File(root, DEFAULT_IMPORT_DIR));
            imported = layout.existing();
        }

        // Everything is read before anything is written: a server that stops answering half way leaves the
        // files as they were, not half of them rewritten.
        Map<String, Candidate> candidates = new LinkedHashMap<>();
        // Type/name of files the server has no object for under their OID, or several under their name: an
        // object of that name is not a new one to import beside them.
        Map<String, DeployObject> unplaced = new LinkedHashMap<>();
        for (DeployObject unit : units) {
            Candidate candidate = findOnServer(prismContext, client, unit, unplaced);
            if (candidate != null) {
                candidates.put(candidate.oid(), candidate);
            }
        }
        if (importNew && !wholeTree) {
            note("note: this run is part of the tree in " + shown(root) + ", so --import brings in what is missing "
                    + "of its objects only; objects the tree has no file for are looked for when the whole tree "
                    + "is pulled.");
        } else if (importNew) {
            for (String typeName : policy.importTypes(typeNames(prismContext))) {
                ObjectTypes type = objectTypeNamed(typeName);
                List<PrismObject<? extends Objectable>> objects;
                try {
                    objects = LiveLookup.all(prismContext, client, type.getClassDefinition(), type.getRestType());
                } catch (MidpointRestClient.RestException e) {
                    if (e.statusCode() != 400 && e.statusCode() != 404) {
                        throw e;
                    }
                    // The bundled schema knows types an older server does not serve (PolicyType is new in 4.11).
                    LOG.debug("pull: the server does not serve {} (HTTP {} on {}/search); skipped", typeName,
                            e.statusCode(), type.getRestType());
                    continue;
                }
                for (PrismObject<? extends Objectable> live : objects) {
                    if (candidates.containsKey(live.getOid()) || schemaOids.contains(live.getOid())) {
                        continue;
                    }
                    Candidate candidate = new Candidate(typeName, type.getRestType(), live);
                    if (!Boolean.TRUE.equals(policy.importFor(typeName, candidate.name(), live.getOid()))) {
                        continue;
                    }
                    DeployObject sameName = unplaced.get(typeName + "/" + candidate.name());
                    if (sameName != null) {
                        warn(candidate.label() + " (" + live.getOid() + ") is on the server, and "
                                + sameName.objectPath() + " describes an object of that name the server does not "
                                + "hold under its OID. It is not imported: give the file the server's OID, or "
                                + "rename one of the two.");
                        continue;
                    }
                    candidates.put(live.getOid(), candidate);
                }
            }
            importReferenced(prismContext, client, candidates, schemaOids, unplaced);
        }
        LOG.debug("pull: {} object(s) in the run, {} candidate(s), whole tree: {}", units.size(), candidates.size(),
                wholeTree);

        ImportWriter writer = new ImportWriter(prismContext);
        ManagedFileEditor editor = new ManagedFileEditor(prismContext);
        // Only the apply rules of the policy matter here, for the items it marks never; the rest is deploy's.
        StrategyOptions.Resolved baseline = new StrategyOptions.Resolved(DiffEngine.Scope.PRESENT,
                DiffEngine.EquivalencePlan.auto(), DiffEngine.MultiValueStrategy.replaceAll(), false);
        List<Change> changes = new ArrayList<>();
        List<Candidate> ordered = new ArrayList<>(candidates.values());
        ordered.sort(Comparator.comparing((Candidate c) -> c.typeName).thenComparing(Candidate::name)
                .thenComparing(Candidate::oid));
        int unchanged = 0;
        for (Candidate candidate : ordered) {
            if (candidate.managed == null && schemaOids.contains(candidate.oid())) {
                continue;
            }
            List<Change> objectChanges = changesOf(prismContext, writer, editor, baseline, candidate);
            if (objectChanges == null) {
                continue;
            }
            if (objectChanges.isEmpty()) {
                unchanged++;
            }
            changes.addAll(objectChanges);
        }
        if (purge) {
            changes.addAll(purged(prismContext, client, deployed));
        }
        Integer exit = finish(client, changes, unchanged);
        if (!dryRun) {
            markPulled(prismContext, client);
        }
        return exit;
    }

    /**
     * Follow the references of the objects pull holds to objects it does not, and take in those the policy
     * imports when referenced ({@code import=if-referenced}, or {@code yes}) — and then theirs, until nothing
     * new turns up. That is how a tree gets what its objects need and nothing else of a type: the roles its
     * archetypes induce, the function library a mapping calls.
     *
     * <p>What an OID is, is asked of the server over every object, since a reference often does not name its
     * target's type; an object to keep is then read again from its own collection, as deploy reads it. A
     * referenced object the policy does not import is only logged: a task's owner and a resource's connector
     * are referenced by every tree and belong in none.
     */
    private void importReferenced(PrismContext prismContext, MidpointRestClient client,
            Map<String, Candidate> candidates, Set<String> schemaOids, Map<String, DeployObject> unplaced)
            throws Exception {
        Set<String> asked = new HashSet<>();
        Map<String, Integer> leftOut = new java.util.TreeMap<>();
        List<Candidate> frontier = new ArrayList<>(candidates.values());
        while (!frontier.isEmpty()) {
            Map<String, String> wanted = new LinkedHashMap<>(); // oid -> who refers to it
            for (Candidate candidate : frontier) {
                for (ReferenceCollector.Reference reference : ReferenceCollector.typedReferences(candidate.live)) {
                    if (!candidates.containsKey(reference.oid()) && !schemaOids.contains(reference.oid())
                            && asked.add(reference.oid())) {
                        wanted.put(reference.oid(), candidate.label());
                    }
                }
            }
            frontier = new ArrayList<>();
            if (wanted.isEmpty()) {
                break;
            }
            List<PrismObject<? extends Objectable>> found;
            try {
                found = LiveLookup.ofAnyType(prismContext, client, wanted.keySet());
            } catch (MidpointRestClient.RestException e) {
                note("note: the server could not be asked what the tree's objects refer to (" + e.getMessage()
                        + "), so no object is brought in for being referenced.");
                return;
            }
            for (PrismObject<? extends Objectable> object : found) {
                String typeName = (object.getCompileTimeClass() != null)
                        ? object.getCompileTimeClass().getSimpleName() : null;
                ObjectTypes type = (typeName != null)
                        ? ObjectTypes.getObjectTypeIfKnown(object.getCompileTimeClass()) : null;
                String name = LiveLookup.nameOf(object);
                if (type == null || type.getRestType() == null
                        || !policy.importWhenReferenced(typeName, name, object.getOid())
                        || unplaced.containsKey(typeName + "/" + name)) {
                    LOG.debug("pull: {}/{} ({}) is referenced by {} and not imported", typeName, name,
                            object.getOid(), wanted.get(object.getOid()));
                    leftOut.merge(String.valueOf(typeName), 1, Integer::sum);
                    continue;
                }
                PrismObject<? extends Objectable> whole = LiveLookup.byOid(prismContext, client,
                        type.getClassDefinition(), type.getRestType(), object.getOid());
                if (whole == null) {
                    continue;
                }
                Candidate candidate = new Candidate(typeName, type.getRestType(), whole);
                candidate.why = "referenced by " + wanted.get(object.getOid());
                candidates.put(object.getOid(), candidate);
                frontier.add(candidate);
            }
        }
        if (!leftOut.isEmpty()) {
            LOG.debug("pull: referenced by the tree and not imported, by type: {}", leftOut);
        }
    }

    /**
     * The server's copy of an object of the run, by its OID or else by type and name; {@code null}, with a note,
     * when the server does not hold it or holds more than one of that name — then the unit is added to
     * {@code unplaced} under its type and name.
     */
    private Candidate findOnServer(PrismContext prismContext, MidpointRestClient client, DeployObject unit,
            Map<String, DeployObject> unplaced) throws Exception {
        PrismObject<? extends Objectable> desired = unit.object();
        Class<?> clazz = desired.getCompileTimeClass();
        ObjectTypes type = ObjectTypes.getObjectTypeIfKnown(clazz);
        if (type == null || type.getRestType() == null) {
            note("note: " + unit.objectPath() + " has no REST collection to read it from; skipped.");
            return null;
        }
        PrismObject<? extends Objectable> live;
        if (unit.oid() != null && !unit.oid().isBlank()) {
            live = LiveLookup.byOid(prismContext, client, clazz, type.getRestType(), unit.oid());
        } else {
            List<PrismObject<? extends Objectable>> byName =
                    LiveLookup.byName(prismContext, client, clazz, type.getRestType(), unit.name());
            if (byName.size() > 1) {
                warn(unit.objectPath() + " has no OID and the server holds " + byName.size() + " objects of that "
                        + "name; give the file the OID of the one it describes.");
                failed = true;
                unplaced.put(clazz.getSimpleName() + "/" + unit.name(), unit);
                return null;
            }
            live = byName.isEmpty() ? null : byName.get(0);
        }
        if (live == null) {
            if (!purge) {
                note("note: " + unit.objectPath() + " is not on the server (deleted there, or not deployed yet); "
                        + "its file(s) stay as they are.");
            }
            gone.add(unit);
            unplaced.put(clazz.getSimpleName() + "/" + unit.name(), unit);
            return null;
        }
        Candidate candidate = new Candidate(clazz.getSimpleName(), type.getRestType(), live);
        candidate.managed = unit;
        return candidate;
    }

    /**
     * What {@code --purge} goes by: the record of which files this tree deployed to the server. {@code null},
     * with the reason said, when the run is not one that may delete files — it must hold the whole tree, so that
     * no file of a deleted object is left behind; nothing may be uncommitted, so that git shows and undoes the
     * deletions; and the server must track the tree, which is the only thing that tells an object deleted there
     * from one that was never deployed there.
     */
    private FileTracking deployedFiles(PrismContext prismContext, MidpointRestClient client, File root,
            boolean wholeTree) throws Exception {
        String refusal = null;
        DeploymentIdentity identity = DeploymentIdentity.of(paths.get(0), app);
        if (root == null) {
            refusal = "nothing says where this tree's root is (no .midgie.properties, no git repository)";
        } else if (!wholeTree) {
            refusal = "this run is part of the tree in " + shown(root) + "; pull the whole tree, or a profile "
                    + "that lists all of its folders";
        } else if (!identity.isAvailable()) {
            refusal = identity.unavailableReason();
        } else if (GitRevision.of(root).isDirty()) {
            refusal = "the tree has uncommitted changes; commit or stash them first, so that git shows exactly "
                    + "which files pull deleted";
        }
        PrismObject<? extends Objectable> table = null;
        if (refusal == null) {
            table = SyncState.find(prismContext, client);
            if (table == null || !SyncState.isEnabled(table)) {
                refusal = "the server does not track this tree ('midgie init --create-state'), so nothing tells "
                        + "an object deleted there from one that was never deployed there";
            }
        }
        if (refusal != null) {
            System.err.println("midgie: --purge deletes nothing here: " + refusal + ".");
            return null;
        }
        GitRevision git = identity.git();
        List<String> scopes = new ArrayList<>();
        for (File path : paths) {
            String scope = git.scopeOf(path);
            if (scope != null) {
                scopes.add(scope);
            }
        }
        return new FileTracking(git, identity.namespace(), scopes, SyncState.rows(table));
    }

    /**
     * The deletions {@code --purge} makes: every file of an object the server no longer holds, when the tree is
     * recorded as having deployed that object there. An object with no such record was never deployed to this
     * server — new work, or another server's — and stays, with a note.
     */
    private List<Change> purged(PrismContext prismContext, MidpointRestClient client, FileTracking deployed)
            throws Exception {
        List<Change> deletions = new ArrayList<>();
        for (DeployObject unit : gone) {
            String recordedOid = null;
            boolean recorded = false;
            for (File file : unit.sourceFiles()) {
                String path = deployed.pathOf(file);
                if (path != null && deployed.deployedBlob(path) != null) {
                    recorded = true;
                    if (recordedOid == null) {
                        recordedOid = deployed.deployedOid(path);
                    }
                }
            }
            if (!recorded) {
                note("note: " + unit.objectPath() + " is not on the server, and this tree is not recorded as "
                        + "having deployed it there (not deployed yet, or deployed from elsewhere); its file(s) "
                        + "stay.");
                continue;
            }
            boolean named = unit.oid() == null || unit.oid().isBlank();
            if (named && recordedOid == null) {
                note("note: " + unit.objectPath() + " has no OID, and the record of its deploy holds none either, "
                        + "so nothing shows that the object is gone rather than renamed; its file(s) stay.");
                continue;
            }
            if (named) {
                // Looked up by name and not found: gone, or renamed. The OID it was deployed as says which.
                ObjectTypes type = ObjectTypes.getObjectTypeIfKnown(unit.object().getCompileTimeClass());
                PrismObject<? extends Objectable> renamed = LiveLookup.byOid(prismContext, client,
                        unit.object().getCompileTimeClass(), type.getRestType(), recordedOid);
                if (renamed != null) {
                    warn(unit.objectPath() + " is on the server under another name, " + LiveLookup.nameOf(renamed)
                            + " (" + recordedOid + "); its file(s) stay. Give the file that OID, and pull "
                            + "takes the new name in.");
                    continue;
                }
            }
            for (File file : unit.sourceFiles()) {
                deletions.add(new Change(file, read(file), null, "gone from the server"));
            }
        }
        return deletions;
    }

    /**
     * The changes pull makes for {@code candidate}: the run's files of it brought in line with the server, and
     * with {@code --import} what no file of the tree declares added to its import file. Empty when everything is
     * as it should be; {@code null} when the object is left as it is — a conflict, or a file that cannot be
     * edited — which fails the run.
     */
    private List<Change> changesOf(PrismContext prismContext, ImportWriter writer, ManagedFileEditor editor,
            StrategyOptions.Resolved baseline, Candidate candidate) throws IOException {
        String oid = candidate.oid();
        ApplyRules apply = policy.resolveFor(candidate.typeName, candidate.name(), oid, baseline).apply;
        Exclusions.Stripped stripped = Exclusions.strip(candidate.live, apply);
        if (!stripped.incompletePaths().isEmpty()) {
            note("note: " + candidate.label() + ": the server did not send " + String.join(", ",
                    stripped.incompletePaths()) + ", so pull leaves it out.");
        }
        List<Change> changes = new ArrayList<>();
        try {
            List<Fragment> inRun = (candidate.managed != null) ? candidate.managed.fragments() : List.of();
            List<Fragment> outside = outsideFragments(prismContext, candidate, inRun);
            if (outside == null) {
                return refused();
            }
            if (inRun.isEmpty() && outside.isEmpty()) {
                // An object the tree has no file for: written whole.
                PrismObject<? extends Objectable> whole = ObjectSplitter.split(stripped.object(), null).remainder();
                changes.add(new Change(layout.fileFor(candidate.typeName, candidate.name(), oid), null,
                        writer.text(whole), candidate.why));
                return changes;
            }
            List<Fragment> all = new ArrayList<>(inRun);
            all.addAll(outside);
            ObjectSplitter.Split before = ObjectSplitter.split(stripped.object(),
                    FragmentUnion.of(compared(all, stripped)));
            if (!before.conflicts().isEmpty()) {
                for (String conflict : before.conflicts()) {
                    warn(candidate.label() + ": " + conflict + ". Its files are left as they are; deploy the "
                            + "tree or bring the file in line with the server, then pull again.");
                }
                return refused();
            }
            ManagedProjection.Skip skip = new ManagedProjection.Skip(apply, Set.copyOf(stripped.incompletePaths()));
            List<Fragment> current = new ArrayList<>();
            for (Fragment fragment : inRun) {
                Fragment result = edit(prismContext, editor, candidate, fragment, stripped, skip, changes);
                if (result == null) {
                    return refused();
                }
                current.add(result);
            }
            current.addAll(outside);
            ObjectSplitter.Split split = ObjectSplitter.split(stripped.object(),
                    FragmentUnion.of(compared(current, stripped)));
            if (!split.drift().isEmpty()) {
                note("note: " + candidate.label() + ": the tree's files differ from the server at "
                        + String.join(", ", split.drift()) + ", which pull leaves as they are (a policy apply rule, "
                        + "a reference written as a filter" + (outside.isEmpty() ? "" : ", or a file outside this run")
                        + ").");
            }
            if (!split.hasContent()
                    || Boolean.FALSE.equals(policy.importFor(candidate.typeName, candidate.name(), oid))) {
                return changes;
            }
            if (!importNew) {
                if (LOG.isDebugEnabled()) {
                    List<String> leaves = new ArrayList<>();
                    leafPaths(split.remainder().getValue(), "", leaves);
                    LOG.debug("pull: {} holds {} on the server, which no file declares", candidate.label(),
                            String.join(", ", leaves));
                }
                withMore++;
                return changes;
            }
            return addMissing(prismContext, writer, editor, candidate, current, split.remainder(), changes)
                    ? changes : refused();
        } catch (com.evolveum.midpoint.util.exception.SchemaException e) {
            warn(candidate.label() + ": " + e.getMessage());
            return refused();
        }
    }

    /**
     * {@code fragments} as they are compared with the server: without an empty element where the server's value
     * holds only what pull leaves out ({@link Exclusions#withoutHollow}). The files themselves keep it.
     */
    private static List<Fragment> compared(List<Fragment> fragments, Exclusions.Stripped stripped) {
        List<Fragment> compared = new ArrayList<>();
        for (Fragment fragment : fragments) {
            compared.add(Fragment.of(Exclusions.withoutHollow(fragment.object(), stripped), fragment.sourceFile()));
        }
        return compared;
    }

    /**
     * The tree's files of {@code candidate} that the run does not hold, read but never edited: what they declare
     * is not missing from the tree. With {@code --import}, the object's file in the import folder counts even
     * when it lies outside the tree. {@code null}, with a warning, when one cannot be read.
     */
    private List<Fragment> outsideFragments(PrismContext prismContext, Candidate candidate, List<Fragment> inRun) {
        List<File> files = new ArrayList<>();
        if (index != null) {
            files.addAll(index.outside(run, candidate.typeName, candidate.oid(), candidate.name()));
        }
        File importFile = imported.get(candidate.oid());
        if (importFile != null && !holds(files, importFile)) {
            boolean ownFile = false;
            for (Fragment fragment : inRun) {
                ownFile |= sameFile(fragment.sourceFile(), importFile);
            }
            if (!ownFile) {
                files.add(importFile);
            }
        }
        List<Fragment> fragments = new ArrayList<>();
        for (File file : files) {
            try {
                PrismObject<? extends Objectable> object = prismContext.parseObject(file);
                if (object.getCompileTimeClass() == null
                        || !object.getCompileTimeClass().getSimpleName().equals(candidate.typeName)) {
                    warn(candidate.label() + ": " + shown(file) + " does not read as a " + candidate.typeName
                            + "; the object is left as it is.");
                    return null;
                }
                fragments.add(Fragment.of(object, file));
            } catch (Exception e) {
                warn(candidate.label() + ": its file " + shown(file) + ", outside this run, cannot be read ("
                        + e.getMessage() + "); the object is left as it is.");
                return null;
            }
        }
        return fragments;
    }

    /**
     * Put {@code missing} — what the server holds of {@code candidate} and no file declares — into the object's
     * import file: added to the file when the tree has it, written as a new one otherwise.
     *
     * @param current the object's files as they read now, the run's edits made
     * @return {@code false}, with a warning, when the file cannot take it
     */
    private boolean addMissing(PrismContext prismContext, ImportWriter writer, ManagedFileEditor editor,
            Candidate candidate, List<Fragment> current, PrismObject<? extends Objectable> missing,
            List<Change> changes) throws IOException, com.evolveum.midpoint.util.exception.SchemaException {
        String reason = "added " + itemNames(missing);
        File existing = imported.get(candidate.oid());
        File target = (existing != null) ? existing
                : layout.fileFor(candidate.typeName, candidate.name(), candidate.oid());
        Fragment own = null;
        for (Fragment fragment : current) {
            if (sameFile(fragment.sourceFile(), target)) {
                own = fragment;
            }
        }
        if (own == null) {
            if (target.exists()) {
                warn(candidate.label() + ": " + shown(target) + " is in the way: it is where what the tree lacks of "
                        + "the object would go, and it does not describe that object.");
                return false;
            }
            changes.add(new Change(target, null, writer.text(missing), reason));
            return true;
        }
        int at = -1;
        for (int i = 0; i < changes.size(); i++) {
            if (sameFile(changes.get(i).file(), target)) {
                at = i;
            }
        }
        if (at < 0) {
            String refusal = uncommitted(target);
            if (refusal != null) {
                warn(candidate.label() + ": " + shown(target) + " would change (" + reason + "), but " + refusal + ".");
                return false;
            }
        }
        String before = (at >= 0) ? changes.get(at).before() : read(target);
        String text = (at >= 0) ? changes.get(at).text() : before;
        PrismObject<? extends Objectable> toAdd = missing.clone();
        if (own.object().getValue().findItem(com.evolveum.midpoint.xml.ns._public.common.common_3.ObjectType.F_NAME)
                != null) {
            // The name only says which object a new file is; this one says so already, in its own words.
            toAdd.getValue().removeProperty(com.evolveum.midpoint.xml.ns._public.common.common_3.ObjectType.F_NAME);
        }
        ManagedFileEditor.Result result;
        try {
            result = editor.insert(text, own.object(), toAdd);
        } catch (ManagedFileEditor.Refused e) {
            warn(candidate.label() + ": " + shown(target) + " is left as it is: " + e.getMessage() + ". Add "
                    + itemNames(missing) + " by hand, or move the file out of " + shown(layout.root())
                    + " to have a new one written.");
            return false;
        }
        if (result.text().equals(text)) {
            return true;
        }
        Change change = new Change(target, before, result.text(),
                (at >= 0 && changes.get(at).reason() != null) ? changes.get(at).reason() + "; " + reason : reason);
        if (at >= 0) {
            changes.set(at, change);
        } else {
            changes.add(change);
        }
        return true;
    }

    /** The paths of the values under {@code value}, list entries named by their key where they fill one in. */
    private static void leafPaths(com.evolveum.midpoint.prism.PrismContainerValue<?> value, String prefix,
            List<String> out) {
        for (com.evolveum.midpoint.prism.Item<?, ?> item : value.getItems()) {
            String path = (prefix.isEmpty() ? "" : prefix + "/") + item.getElementName().getLocalPart();
            if (prefix.isEmpty() && "name".equals(item.getElementName().getLocalPart())) {
                continue;
            }
            if (item instanceof com.evolveum.midpoint.prism.PrismContainer<?> container) {
                for (com.evolveum.midpoint.prism.PrismContainerValue<?> entry : container.getValues()) {
                    String key = NaturalKeys.keyOf(container, entry);
                    leafPaths(entry, path + ((key != null) ? "[" + key + "]"
                            : (container.getValues().size() > 1) ? "[…]" : ""), out);
                }
            } else {
                out.add(path);
            }
        }
    }

    /** The top-level items of {@code object} other than its name, as one short phrase. */
    private static String itemNames(PrismObject<? extends Objectable> object) {
        List<String> names = new ArrayList<>();
        for (com.evolveum.midpoint.prism.Item<?, ?> item : object.getValue().getItems()) {
            String name = item.getElementName().getLocalPart();
            if (!"name".equals(name)) {
                names.add(name);
            }
        }
        if (names.size() > 4) {
            return String.join(", ", names.subList(0, 4)) + " and " + (names.size() - 4) + " more";
        }
        return String.join(", ", names);
    }

    private static boolean holds(List<File> files, File file) {
        for (File one : files) {
            if (sameFile(one, file)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Bring one file of the run in line with the server, adding its change to {@code changes}: the file as it reads
     * afterwards, or {@code null} — with a warning — when it cannot be edited.
     */
    private Fragment edit(PrismContext prismContext, ManagedFileEditor editor, Candidate candidate, Fragment fragment,
            Exclusions.Stripped live, ManagedProjection.Skip skip, List<Change> changes)
            throws IOException, com.evolveum.midpoint.util.exception.SchemaException {
        File file = fragment.sourceFile();
        List<ManagedProjection.Edit> edits;
        try {
            // Compared without what only says what the server says; the edits' paths hold for the file itself,
            // as nothing but single-valued items is left out.
            edits = ManagedProjection.edits(Exclusions.withoutHollow(fragment.object(), live), live.object(), skip);
        } catch (IllegalStateException e) {
            warn(candidate.label() + ": " + file + ": " + e.getMessage() + ".");
            return null;
        }
        if (edits.isEmpty()) {
            return fragment;
        }
        LOG.debug("pull: {}: {}", file, ManagedProjection.labels(edits));
        String refusal = uncommitted(file);
        if (refusal != null) {
            warn(candidate.label() + ": " + file + " would change (" + summary(edits) + "), but " + refusal + ".");
            return null;
        }
        String before = read(file);
        ManagedFileEditor.Result result;
        try {
            result = editor.edit(before, fragment.object(), edits);
        } catch (ManagedFileEditor.Refused e) {
            warn(candidate.label() + ": " + file + " is left as it is: " + e.getMessage() + ". Change "
                    + summary(edits) + " by hand.");
            return null;
        }
        for (String note : result.notes()) {
            note("note: " + file + ": " + note + ".");
        }
        changes.add(new Change(file, before, result.text(), summary(edits)));
        String text = result.text();
        return Fragment.of(prismContext.parseObject(text.startsWith("\uFEFF") ? text.substring(1) : text), file);
    }

    /** The items an edit touches, once each: {@code replaced description; removed subtype}. */
    private static String summary(List<ManagedProjection.Edit> edits) {
        Map<String, Set<String>> byKind = new LinkedHashMap<>();
        for (ManagedProjection.Edit edit : edits) {
            String verb = (edit.kind() == ManagedProjection.Kind.REPLACE) ? "changed" : "removed";
            byKind.computeIfAbsent(verb, key -> new java.util.LinkedHashSet<>()).add(edit.label());
        }
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Set<String>> entry : byKind.entrySet()) {
            parts.add(entry.getKey() + " " + String.join(", ", entry.getValue()));
        }
        return String.join("; ", parts);
    }

    /**
     * Why {@code file} may not be edited, or {@code null} when it may: git is what shows the edit and undoes it, so
     * a file outside a repository, or with changes of its own not yet committed, is not touched.
     */
    private static String uncommitted(File file) {
        GitRevision git = GitRevision.of(file.getAbsoluteFile().getParentFile());
        if (!git.isRepository()) {
            return "it is not in a git repository, which is what would show and undo the edit";
        }
        String relative = git.repoRelative(file);
        if (relative == null) {
            return "it is not in a git repository, which is what would show and undo the edit";
        }
        if (git.isModified(relative)) {
            return "it has changes that are not committed; commit or stash them first, so that git shows exactly "
                    + "what pull changed";
        }
        return null;
    }

    /** Count an object left as it was, and fail the run. */
    private List<Change> refused() {
        failed = true;
        skipped++;
        return null;
    }

    /**
     * Record on the server that this tree is pulled from it, so that a deploy there refuses to undo an edit made
     * on the server that the tree has not taken in. Without the state table nothing can be recorded, and a deploy
     * cannot tell the tree's changes from the server's; that is said rather than left to be found out.
     */
    private void markPulled(PrismContext prismContext, MidpointRestClient client) {
        DeploymentIdentity identity = DeploymentIdentity.of(paths.get(0), app);
        if (!identity.isAvailable()) {
            note("note: " + identity.unavailableReason() + ", so this pull is not recorded on the server; a deploy "
                    + "there cannot tell your changes from ones made on the server since.");
            return;
        }
        try {
            PrismObject<? extends Objectable> table = SyncState.find(prismContext, client);
            if (table == null || !SyncState.isEnabled(table)) {
                note("note: the server does not track this tree ('midgie init --create-state'), so a deploy there "
                        + "cannot tell your changes from ones made on the server since this pull.");
                return;
            }
            String key = MARKER_PREFIX + identity.namespace();
            for (SyncState.Row row : SyncState.rows(table)) {
                if (key.equals(row.key())) {
                    return; // recorded already: the marker says only that the tree is pulled from here
                }
            }
            SyncState.Changes changes = new SyncState.Changes();
            com.fasterxml.jackson.databind.node.ObjectNode value =
                    new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
            value.put("at", java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
            if (connectionOptions.account() != null) {
                value.put("by", connectionOptions.account());
            }
            changes.set(key, value.toString(), "pulled from here");
            SyncState.apply(prismContext, client, table, changes);
        } catch (Exception e) {
            warn("could not record the pull in " + SyncState.TABLE_NAME + " (" + e.getMessage() + "); a deploy "
                    + "to this server will not refuse to undo edits made here.");
        }
    }

    /** Write (or with {@code --dry-run}, show) the changes, and report. */
    private Integer finish(MidpointRestClient client, List<Change> changes, int unchanged) throws IOException {
        int added = 0;
        int removed = 0;
        for (Change change : changes) {
            String shown = shown(change.file());
            if (dryRun) {
                System.out.println(diffOf(shown, change));
            } else if (change.text() == null) {
                Files.deleteIfExists(change.file().toPath());
                File folder = change.file().getAbsoluteFile().getParentFile();
                String[] left = (folder != null) ? folder.list() : null;
                if (left != null && left.length == 0) {
                    Files.deleteIfExists(folder.toPath()); // git does not keep an empty folder either
                }
            } else {
                write(change.file(), change.text());
            }
            if (change.text() == null) {
                removed++;
            } else if (change.before() == null) {
                added++;
            }
            if (!quiet) {
                String verb = (change.text() == null) ? "remove" : (change.before() == null) ? "add" : "update";
                verb = dryRun ? "would " + verb : verb + (verb.endsWith("e") ? "d" : "ed");
                System.err.println("  " + String.format("%-13s", verb) + shown
                        + ((change.reason() != null) ? "  (" + change.reason() + ")" : ""));
            }
        }
        if (withMore > 0) {
            note("note: the server holds more of " + withMore + " object(s) than the tree's files declare; "
                    + "'midgie pull --import' brings it in" + (debug || trace ? "." : " (-v names the items)."));
        }
        if (!quiet) {
            int written = changes.size() - removed;
            System.err.println("midgie: pull from " + client.host() + ": " + (dryRun ? "would write " : "wrote ")
                    + written + " file(s)" + (added > 0 ? ", " + added + " of them new in "
                    + shown(layout.root()) : "") + (removed > 0 ? (dryRun ? ", would remove " : ", removed ")
                    + removed : "") + "; " + unchanged + " object(s) unchanged"
                    + (skipped > 0 ? ", " + skipped + " left as they were" : ""));
        }
        if (failed) {
            return EXIT_ERROR;
        }
        return (dryRun && !changes.isEmpty()) ? EXIT_CHANGES : 0;
    }

    private static String diffOf(String shown, Change change) {
        String before = (change.before() != null) ? change.before() : "";
        String header = "--- " + (change.before() != null ? shown : "/dev/null") + "\n+++ "
                + (change.text() != null ? shown : "/dev/null") + "\n";
        String diff = TextDiff.unified(before, (change.text() != null) ? change.text() : "", 3);
        if (diff == null) {
            return header + "  (too long to show here; pull without --dry-run and use git diff)\n";
        }
        return header + diff;
    }

    /** The concrete object types the server lists, by schema type name ({@code RoleType}). */
    static List<String> typeNames(PrismContext prismContext) {
        List<String> names = new ArrayList<>();
        for (ObjectTypes type : ObjectTypes.values()) {
            Class<?> clazz = type.getClassDefinition();
            if (clazz == null || type.getRestType() == null || Modifier.isAbstract(clazz.getModifiers())) {
                continue;
            }
            PrismObjectDefinition<?> definition =
                    prismContext.getSchemaRegistry().findObjectDefinitionByCompileTimeClass(type.getClassDefinition());
            if (definition == null || definition.isAbstract()) {
                continue;
            }
            names.add(clazz.getSimpleName());
        }
        names.sort(null);
        return names;
    }

    private static ObjectTypes objectTypeNamed(String typeName) {
        for (ObjectTypes type : ObjectTypes.values()) {
            if (type.getClassDefinition() != null && type.getClassDefinition().getSimpleName().equals(typeName)) {
                return type;
            }
        }
        throw new IllegalArgumentException("no object type " + typeName);
    }

    /**
     * {@code file} relative to the working directory when it lies beneath it, as git shows it. The working
     * directory itself is shown whole: relative to itself it is the empty string, which left a note saying
     * "part of the tree in , so" when the tree's root was where midgie ran.
     */
    static String shown(File file) {
        java.nio.file.Path cwd = new File(System.getProperty("user.dir", ".")).getAbsoluteFile().toPath().normalize();
        java.nio.file.Path path = file.getAbsoluteFile().toPath().normalize();
        if (!path.startsWith(cwd) || path.equals(cwd)) {
            return path.toString();
        }
        return cwd.relativize(path).toString();
    }

    /**
     * Write {@code text} to {@code file} in one step, keeping the permissions an existing file had — a tree file
     * is read by others, and {@link Io#writeAtomically} would leave it owner-only.
     */
    private static void write(File file, String text) throws IOException {
        java.nio.file.Path path = file.toPath();
        Files.createDirectories(path.toAbsolutePath().getParent());
        boolean posix = path.toAbsolutePath().getParent().getFileSystem().supportedFileAttributeViews().contains("posix");
        Set<java.nio.file.attribute.PosixFilePermission> permissions = !posix ? null : Files.exists(path)
                ? Files.getPosixFilePermissions(path)
                : java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--");
        Io.writeAtomically(path, text);
        if (permissions != null) {
            Files.setPosixFilePermissions(path, permissions);
        }
    }

    private static boolean sameFile(File one, File other) {
        return one.getAbsoluteFile().toPath().normalize().equals(other.getAbsoluteFile().toPath().normalize());
    }

    private static String read(File file) throws IOException {
        try {
            return Files.readString(file.toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw Io.cannotRead(file, e);
        }
    }

    private void note(String message) {
        if (!quiet) {
            String line = "midgie: " + message;
            System.err.println(NoteStyle.isNote(message) ? NoteStyle.of(line) : line);
        }
    }

    private void warn(String message) {
        System.err.println("midgie: warning: " + message);
    }
}
