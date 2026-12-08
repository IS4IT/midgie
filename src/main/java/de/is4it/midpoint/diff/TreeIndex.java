/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.xml.namespace.QName;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import com.evolveum.midpoint.prism.PrismContext;
import com.evolveum.midpoint.prism.PrismObjectDefinition;

/**
 * Which objects of the whole tree are described by files a run leaves out.
 *
 * <p>{@code --scope full} reads every item the desired object does not declare as one to delete. That is right
 * when the run holds all of the object's files, and wrong when it holds only some: deploying one fragment of a
 * system configuration whose other fragments sit in another folder would delete everything those other files
 * declare. Tracking knows only the files deployed before, and only on a tracked run, so the question is answered
 * here from the working tree itself: every object file under the tree root is read for its identity (type, OID,
 * name) — without prism, since only the root element and its {@code name} are needed — and matched against the
 * run's objects the way {@link DeployObject#group} groups fragments.
 *
 * <p>A tree may hold folders that only some runs take: one stage's part of the objects, for what constants
 * cannot reach. The config files' profiles say which ({@link ConfigDefaults.Layout#variants}: folders some
 * profiles work on and others do not). Such a folder outside the run is not a part of the object left out — it
 * belongs to another profile's run — so its files are not counted as missing. Which of them do count: those the
 * selected profile works on, or without a profile those the run takes a file from.
 */
final class TreeIndex {

    private static final Logger LOG = LoggerFactory.getLogger(TreeIndex.class);

    private static final String COMMON_3_NAMESPACE = "http://midpoint.evolveum.com/xml/ns/public/common/common-3";

    /** One object file of the tree, as far as its identity goes. */
    record Entry(File file, String typeName, String oid, String name) {
    }

    private final Path root;
    private final List<Entry> entries;
    private final List<Path> variants;
    /** The variant folders that count whatever the run holds: the selected profile's. {@code null} without one. */
    private final Set<String> ofProfile;

    private TreeIndex(Path root, List<Entry> entries, List<Path> variants, Set<String> ofProfile) {
        this.root = root;
        this.entries = List.copyOf(entries);
        this.variants = List.copyOf(variants);
        this.ofProfile = ofProfile;
    }

    /**
     * Read the identity of every object file under {@code root}, skipping {@code excludedDirs} (a plan
     * directory inside the tree) and dot-directories as discovery does.
     *
     * @param layout the folders only some profiles work on, and the profile in effect
     * @throws IOException when a folder of the tree cannot be read — completeness cannot be shown then
     */
    static TreeIndex build(PrismContext prismContext, File root, ConfigDefaults.Layout layout,
            List<File> excludedDirs) throws IOException {
        List<Entry> entries = new ArrayList<>();
        for (File file : Discovery.consideredFiles(List.of(root), excludedDirs)) {
            Entry entry = identityOf(prismContext, file);
            if (entry != null) {
                entries.add(entry);
            }
        }
        List<Path> variants = new ArrayList<>();
        for (File folder : layout.variants()) {
            variants.add(canonical(folder).toPath());
        }
        Set<String> ofProfile = null;
        if (layout.selected() != null && !layout.sources().isEmpty()) {
            ofProfile = new HashSet<>();
            for (File source : layout.sources()) {
                ofProfile.add(canonical(source).getPath());
            }
        }
        LOG.debug("tree index of {}: {} object file(s), variant folders {}, profile {}", root, entries.size(),
                variants, layout.selected());
        return new TreeIndex(canonical(root).toPath(), entries, variants, ofProfile);
    }

    /**
     * For each of {@code units} that the tree describes with more files than the run holds, those other files
     * — minus the files of variant folders that are not this run's.
     *
     * @param runPaths the paths given to the run, whose variant folders count as taken even when every file
     *                 of the object in them is among {@code runFiles} already
     */
    Map<DeployObject, List<File>> outsideRun(List<DeployObject> units, List<File> runPaths) {
        Run run = run(units, runPaths);
        Map<DeployObject, List<File>> outside = new LinkedHashMap<>();
        for (DeployObject unit : units) {
            List<File> others = outside(run, unit.typeName(), unit.oid(), unit.name());
            if (!others.isEmpty()) {
                outside.put(unit, others);
            }
        }
        return outside;
    }

    /** What a run holds of the tree: its files, and the variant folders that are its own. */
    record Run(Set<String> files, Set<String> variants) {
    }

    /** The files and variant folders of a run of {@code units}, given {@code runPaths}. */
    Run run(List<DeployObject> units, List<File> runPaths) {
        Set<String> inRun = new HashSet<>();
        Set<String> active = new HashSet<>();
        if (ofProfile != null) {
            // The profile says which variant folders are this run's, even when the run was narrowed to less.
            active.addAll(ofProfile);
        } else {
            for (File path : runPaths) {
                String variant = variantOf(path);
                if (variant != null) {
                    active.add(variant);
                }
            }
        }
        for (DeployObject unit : units) {
            for (File file : unit.sourceFiles()) {
                inRun.add(canonical(file).getPath());
                String variant = variantOf(file);
                if (variant != null && ofProfile == null) {
                    active.add(variant);
                }
            }
        }
        return new Run(inRun, active);
    }

    /**
     * Whether {@code run} holds the whole tree: every object file of it is among the run's, or among
     * {@code alsoHeld} (files the run read that are not objects of its own, such as extension schemas), or
     * lies in a variant folder that is not this run's.
     */
    boolean covers(Run run, List<File> alsoHeld) {
        Set<String> held = new HashSet<>(run.files());
        for (File file : alsoHeld) {
            held.add(canonical(file).getPath());
        }
        for (Entry entry : entries) {
            if (held.contains(canonical(entry.file()).getPath())) {
                continue;
            }
            String variant = variantOf(entry.file());
            if (variant != null && !run.variants().contains(variant)) {
                continue;
            }
            LOG.debug("tree index: {} is not part of this run", entry.file());
            return false;
        }
        return true;
    }

    /**
     * The files of the tree describing the object {@code typeName}/{@code oid}/{@code name} that {@code run} does
     * not hold, minus those in variant folders that are not its own.
     */
    List<File> outside(Run run, String typeName, String oid, String name) {
        List<File> others = new ArrayList<>();
        for (Entry entry : entries) {
            if (run.files().contains(canonical(entry.file()).getPath()) || !describes(entry, typeName, oid, name)) {
                continue;
            }
            String variant = variantOf(entry.file());
            if (variant != null && !run.variants().contains(variant)) {
                LOG.debug("{}/{}: {} lies in {}, which another profile works on", typeName, name,
                        entry.file(), variant);
                continue;
            }
            others.add(entry.file());
        }
        return others;
    }

    /**
     * The folder a run over {@code paths} looks up its objects' files in: the tree-local config file's folder when
     * every path lies inside it, else the git work tree of the paths, else {@code null} — then nothing shows
     * that an object has files elsewhere, and every run counts as complete.
     */
    static File rootFor(List<File> paths) {
        File treeFile = ConfigDefaults.locateTreeFile(new File(System.getProperty("user.dir", "."))).file();
        if (treeFile != null && containsAll(treeFile.getAbsoluteFile().getParentFile(), paths)) {
            return treeFile.getAbsoluteFile().getParentFile();
        }
        File first = paths.get(0).getAbsoluteFile();
        GitRevision git = GitRevision.of(first.isDirectory() ? first : first.getParentFile());
        File top = git.isRepository() ? git.topLevel() : null;
        return (top != null && containsAll(top, paths)) ? top : null;
    }

    private static boolean containsAll(File dir, List<File> paths) {
        try {
            Path root = dir.getCanonicalFile().toPath();
            for (File path : paths) {
                if (!path.getCanonicalFile().toPath().startsWith(root)) {
                    return false;
                }
            }
        } catch (IOException e) {
            return false;
        }
        return true;
    }

    /** A file of the tree describing the object with {@code oid}, or {@code null} when none carries that OID. */
    File fileOf(String oid) {
        for (Entry entry : entries) {
            if (oid.equals(entry.oid())) {
                return entry.file();
            }
        }
        return null;
    }

    /** {@code file} relative to the tree root, for messages; the path as given when it lies elsewhere. */
    String relative(File file) {
        Path path = canonical(file).toPath();
        return path.startsWith(root) ? root.relativize(path).toString() : file.getPath();
    }

    /**
     * Whether {@code entry} describes the object: by OID where both carry one, otherwise by type and name — the
     * same identity {@link DeployObject#group} combines fragments by.
     */
    private static boolean describes(Entry entry, String typeName, String oid, String name) {
        if (!entry.typeName().equals(typeName)) {
            return false;
        }
        if (isSet(entry.oid()) && isSet(oid)) {
            return entry.oid().equals(oid);
        }
        return isSet(entry.name()) && entry.name().equals(name);
    }

    /**
     * The variant folder {@code file} lies in (itself, for a folder given as a run path), or {@code null} when
     * it lies in none.
     */
    private String variantOf(File file) {
        if (variants.isEmpty()) {
            return null;
        }
        Path path = canonical(file).toPath();
        for (Path variant : variants) {
            if (path.startsWith(variant)) {
                return variant.toString();
            }
        }
        return null;
    }

    /**
     * The identity {@code file} declares, or {@code null} when it is not a midPoint object (another kind of
     * XML, a raw schema, a plan midgie wrote) or cannot be read. Unreadable files are discovery's to report;
     * one the run includes has already stopped it.
     */
    private static Entry identityOf(PrismContext prismContext, File file) {
        Element root;
        try {
            org.w3c.dom.Document document = Io.parseXmlFile(file);
            if (Discovery.isGenerated(document)) {
                return null;
            }
            root = document.getDocumentElement();
        } catch (RuntimeException e) {
            LOG.debug("tree index: cannot read {}: {}", file, e.getMessage());
            return null;
        }
        if (!COMMON_3_NAMESPACE.equals(root.getNamespaceURI())) {
            return null;
        }
        PrismObjectDefinition<?> definition = prismContext.getSchemaRegistry()
                .findObjectDefinitionByElementName(new QName(root.getNamespaceURI(), root.getLocalName()));
        if (definition == null || definition.getCompileTimeClass() == null) {
            return null;
        }
        String oid = root.getAttribute("oid");
        return new Entry(file, definition.getCompileTimeClass().getSimpleName(), oid.isBlank() ? null : oid.strip(),
                nameOf(root));
    }

    /** The text of the object's own {@code name} element, or {@code null} when it has none. */
    private static String nameOf(Element root) {
        for (Node child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element && "name".equals(element.getLocalName())
                    && COMMON_3_NAMESPACE.equals(element.getNamespaceURI())) {
                // A PolyString may be written plain or with <orig>; either way its orig is the text in it.
                Element orig = firstChild(element, "orig");
                String text = ((orig != null) ? orig : element).getTextContent();
                return (text != null && !text.isBlank()) ? text.strip() : null;
            }
        }
        return null;
    }

    private static Element firstChild(Element parent, String localName) {
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element && localName.equals(element.getLocalName())) {
                return element;
            }
        }
        return null;
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    private static File canonical(File file) {
        try {
            return file.getCanonicalFile();
        } catch (IOException e) {
            return file.getAbsoluteFile();
        }
    }
}
