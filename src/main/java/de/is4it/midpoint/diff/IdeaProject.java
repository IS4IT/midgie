/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.Transformer;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * The files {@code init --write-idea} writes so that IntelliJ IDEA with the midPoint Studio plugin works on a
 * tree: a {@code pom.xml}, whose dependency puts midPoint's XSDs on the project's classpath (Studio finds the
 * base schema there, not in itself), and Studio's environments, one per profile of the tree.
 *
 * <p>Both are written so that running the command again is safe. Of an existing pom only
 * {@code midpoint.version} is changed — a pom is edited after it is written, a connector dependency added for
 * Groovy completion, say. Of Studio's environments only the ones named like a profile are changed; the others,
 * and which one is selected, stay as they are.
 *
 * <p>No REST, no prism: this is set-up for an editor, and works before there is a server to talk to.
 */
final class IdeaProject {

    static final String POM_NAME = "pom.xml";

    /** Studio's project-level state file (its {@code EnvironmentServiceImpl} stores {@code EnvironmentManager} there). */
    static final String STUDIO_STATE = ".idea/midpoint.xml";

    private static final String EVOLVEUM_REPOSITORY = "https://nexus.evolveum.com/nexus/content/groups/public/";

    private static final Pattern MIDPOINT_VERSION =
            Pattern.compile("(<midpoint\\.version>)\\s*([^<]*?)\\s*(</midpoint\\.version>)");

    /** One Studio environment: a profile's name and the server it goes to. Credentials stay Studio's own. */
    record Environment(String name, String url, boolean ignoreSslErrors) {
    }

    /** The folder of the project that holds the tree, as Studio's own projects name theirs. */
    static final String TREE_DIR = "objects";

    /** Studio's credentials database, a KeePass file it creates in the project folder. */
    static final String STUDIO_CREDENTIALS = "credentials.kdbx";

    /** What sits at a project's root and is never the tree's, whatever it holds. */
    private static final Set<String> PROJECT_OWN = Set.of(TREE_DIR, POM_NAME, STUDIO_CREDENTIALS, "target");

    private IdeaProject() {
    }

    // --- the project's layout ---

    /** Whether a top-level {@code name} is the project's own, never the tree's. */
    static boolean isProjectOwn(String name) {
        return name.startsWith(".") || PROJECT_OWN.contains(name) || name.endsWith(".iml");
    }

    /**
     * The entries at {@code dir}'s top that belong to a tree rooted there: its {@code .midgie.properties}, every
     * midPoint XML or XSD file, and every folder holding one — what a run of the tree reads. The project's own
     * files stay: dot-files and dot-folders ({@code .git}, {@code .idea}), the pom, IntelliJ's module files,
     * Studio's credentials, and anything that holds no midPoint XML, a README say.
     */
    static List<File> treeEntries(File dir) {
        List<File> entries = new ArrayList<>();
        File[] all = dir.listFiles();
        if (all == null) {
            return entries;
        }
        java.util.Arrays.sort(all);
        for (File entry : all) {
            String name = entry.getName();
            if (name.equals(ConfigDefaults.TREE_FILE)) {
                entries.add(entry);
            } else if (name.startsWith(".") || PROJECT_OWN.contains(name) || name.endsWith(".iml")) {
                continue;
            } else if (entry.isDirectory() ? holdsTreeFiles(entry) : isTreeFile(entry)) {
                entries.add(entry);
            }
        }
        return entries;
    }

    /** Whether discovery would read {@code file}: an XSD, or XML that is not plainly another format's. */
    private static boolean isTreeFile(File file) {
        String name = file.getName().toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith(".xsd")) {
            return true;
        }
        if (!name.endsWith(".xml")) {
            return false;
        }
        try {
            return !Discovery.isForeign(Io.parseXmlFile(file).getDocumentElement());
        } catch (Exception e) {
            return true;   // broken XML in the tree is still the tree's, and discovery will say so
        }
    }

    private static boolean holdsTreeFiles(File dir) {
        File[] children = dir.listFiles();
        if (children == null) {
            return false;
        }
        for (File child : children) {
            if (child.getName().startsWith(".")) {
                continue;   // discovery does not walk dot-folders either
            }
            if (child.isDirectory() ? holdsTreeFiles(child) : isTreeFile(child)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Move {@code entries} from {@code dir} into {@code dir/objects}, which must not exist yet. All or nothing:
     * when one move fails, the ones done are moved back before the failure is reported.
     */
    static File moveTree(File dir, List<File> entries) throws IOException {
        java.nio.file.Path target = new File(dir, TREE_DIR).toPath();
        if (Files.exists(target)) {
            throw new IOException(target + " is there already; the tree is not moved into it.");
        }
        Files.createDirectory(target);
        List<java.nio.file.Path[]> done = new ArrayList<>();
        try {
            for (File entry : entries) {
                java.nio.file.Path to = target.resolve(entry.getName());
                Files.move(entry.toPath(), to);
                done.add(new java.nio.file.Path[] {entry.toPath(), to});
            }
        } catch (IOException e) {
            for (int i = done.size() - 1; i >= 0; i--) {
                try {
                    Files.move(done.get(i)[1], done.get(i)[0]);
                } catch (IOException back) {
                    e.addSuppressed(back);
                }
            }
            try {
                Files.deleteIfExists(target);
            } catch (IOException back) {
                e.addSuppressed(back);
            }
            throw new IOException("could not move the tree into " + target + ", so nothing was moved: "
                    + e.getMessage(), e);
        }
        return target.toFile();
    }

    /**
     * Make {@code dir/objects} a tree: create the folder when it is missing, and write {@code template} as its
     * {@code .midgie.properties}, which must not exist yet.
     */
    static File createTree(File dir, String template) throws IOException {
        java.nio.file.Path tree = new File(dir, TREE_DIR).toPath();
        Files.createDirectories(tree);
        java.nio.file.Path file = tree.resolve(ConfigDefaults.TREE_FILE);
        if (Files.exists(file)) {
            throw new IOException(file + " is there already.");
        }
        write(file, template);
        return file.toFile();
    }

    /**
     * Add {@code /credentials.kdbx} to {@code dir/.gitignore}, or {@code null} when it is there already.
     * Studio keeps the accounts of its environments in that file, encrypted with its master password; in the
     * repository, every clone could try that password offline.
     */
    static String ignoreStudioCredentials(File dir) throws IOException {
        return ignore(new File(dir, ".gitignore"), "/" + STUDIO_CREDENTIALS,
                "# midPoint Studio's accounts, encrypted with its master password: not for the repository", "");
    }

    /**
     * Write {@code dir/pom.xml} for {@code midpointVersion}, or bring an existing one's {@code midpoint.version}
     * to it. Returns what was done, as a sentence.
     */
    static String writePom(File dir, String midpointVersion) throws IOException {
        File pom = new File(dir, POM_NAME);
        if (!pom.exists()) {
            write(pom.toPath(), pomFor(artifactIdFor(dir), midpointVersion));
            return "Wrote " + pom + " for midPoint " + midpointVersion + ".";
        }
        if (!pom.isFile()) {
            throw new IOException(pom + " is not a regular file.");
        }
        String content = Files.readString(pom.toPath(), StandardCharsets.UTF_8);
        Matcher matcher = MIDPOINT_VERSION.matcher(content);
        if (!matcher.find()) {
            return pom + " is there and names no midpoint.version, so it was left as it is; its dependencies "
                    + "decide which midPoint schema the editor knows.";
        }
        String current = matcher.group(2);
        if (current.equals(midpointVersion)) {
            return pom + " already names midPoint " + midpointVersion + ".";
        }
        String updated = content.substring(0, matcher.start(2)) + midpointVersion + content.substring(matcher.end(2));
        write(pom.toPath(), updated);
        return "Changed midpoint.version in " + pom + " from " + current + " to " + midpointVersion + ".";
    }

    /** The artifactId for a project folder, as Studio derives one: its name without what Maven would refuse. */
    static String artifactIdFor(File dir) {
        String name = dir.getAbsoluteFile().toPath().normalize().getFileName() != null
                ? dir.getAbsoluteFile().toPath().normalize().getFileName().toString() : "";
        String cleaned = name.replaceAll("[^a-zA-Z0-9_.-]", "");
        return cleaned.isEmpty() ? "midpoint-config" : cleaned;
    }

    /** The pom for a new project. Its comment names the option without its dashes: XML forbids "--" in one. */
    static String pomFor(String artifactId, String midpointVersion) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <!--
                    Written by midgie's init command, option write-idea. It is here for IntelliJ IDEA and the
                    midPoint Studio plugin, which find midPoint's schema among the project's libraries: the
                    dependency below puts it there, and the Groovy classes for code completion in scripts with it.
                    midgie passes this file over. Running the command again changes midpoint.version and nothing
                    else in it.
                -->
                <project xmlns="http://maven.apache.org/POM/4.0.0"
                         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
                         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 http://maven.apache.org/xsd/maven-4.0.0.xsd">
                    <modelVersion>4.0.0</modelVersion>

                    <groupId>local</groupId>
                    <artifactId>%s</artifactId>
                    <version>1</version>
                    <packaging>pom</packaging>

                    <properties>
                        <midpoint.version>%s</midpoint.version>
                    </properties>

                    <repositories>
                        <repository>
                            <id>evolveum</id>
                            <url>%s</url>
                        </repository>
                    </repositories>

                    <dependencies>
                        <dependency>
                            <groupId>com.evolveum.midpoint.model</groupId>
                            <artifactId>model-impl</artifactId>
                            <version>${midpoint.version}</version>
                        </dependency>
                    </dependencies>
                </project>
                """.formatted(artifactId, midpointVersion, EVOLVEUM_REPOSITORY);
    }

    /**
     * Add or update one Studio environment per entry of {@code environments} in {@code dir/.idea/midpoint.xml},
     * matched by name, and keep that file out of git through {@code .idea/.gitignore}. Returns what was done,
     * one sentence per line; {@code treeFile} is where the profiles are defined, for those sentences to name.
     */
    static List<String> writeEnvironments(File dir, List<Environment> environments, File treeFile)
            throws IOException {
        File state = new File(dir, STUDIO_STATE);
        File ideaDir = state.getParentFile();
        if (!ideaDir.isDirectory() && !ideaDir.mkdirs()) {
            throw new IOException("cannot create " + ideaDir);
        }
        Document document = state.isFile() ? Io.parseXmlFile(state) : newDocument();
        Element list = environmentList(document);

        List<String> added = new ArrayList<>();
        List<String> updated = new ArrayList<>();
        List<String> unchanged = new ArrayList<>();
        for (Environment environment : environments) {
            Element existing = findEnvironment(list, environment.name());
            if (existing == null) {
                Element created = document.createElement("Environment");
                setOption(created, "id", UUID.randomUUID().toString());
                setOption(created, "name", environment.name());
                setOption(created, "url", environment.url());
                setOption(created, "ignoreSslErrors", environment.ignoreSslErrors() ? "true" : null);
                list.appendChild(created);
                added.add(environment.name());
                continue;
            }
            boolean changed = setOption(existing, "url", environment.url());
            changed |= setOption(existing, "ignoreSslErrors", environment.ignoreSslErrors() ? "true" : null);
            (changed ? updated : unchanged).add(environment.name());
        }
        if (!added.isEmpty() || !updated.isEmpty() || !state.isFile()) {
            write(state.toPath(), serialize(document));
        }

        List<String> said = new ArrayList<>();
        if (!added.isEmpty()) {
            said.add("Added " + environments(added) + " to " + state + ", for the "
                    + (added.size() == 1 ? "profile" : "profiles") + " defined in " + treeFile + ".");
        }
        if (!updated.isEmpty()) {
            said.add("Changed the server of " + environments(updated) + " in " + state + " to match the "
                    + (updated.size() == 1 ? "profile" : "profiles") + " defined in " + treeFile + ".");
        }
        if (!unchanged.isEmpty()) {
            said.add(capitalized(environments(unchanged)) + " in " + state + " already "
                    + (unchanged.size() == 1 ? "matches the profile" : "match the profiles") + " defined in "
                    + treeFile + ".");
        }
        String ignored = ignoreStudioState(ideaDir);
        if (ignored != null) {
            said.add(ignored);
        }
        return said;
    }

    /** "the Studio environment dev", or "the Studio environments dev, prod". */
    private static String environments(List<String> names) {
        return "the Studio environment" + (names.size() == 1 ? " " : "s ") + String.join(", ", names);
    }

    private static String capitalized(String text) {
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    private static Document newDocument() throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            Document document = factory.newDocumentBuilder().newDocument();
            Element project = document.createElement("project");
            project.setAttribute("version", "4");
            document.appendChild(project);
            return document;
        } catch (Exception e) {
            throw new IOException("cannot create Studio's state file: " + e.getMessage(), e);
        }
    }

    /**
     * The {@code <list>} of Studio's environments, created where it is missing: {@code component} named
     * {@code EnvironmentManager}, its {@code option} named {@code environments}, and the list in that.
     */
    private static Element environmentList(Document document) throws IOException {
        Element project = document.getDocumentElement();
        if (!"project".equals(project.getNodeName())) {
            throw new IOException(STUDIO_STATE + " is not an IntelliJ project file (its root is <"
                    + project.getNodeName() + ">); it was left as it is.");
        }
        Element component = childWithName(project, "component", "EnvironmentManager");
        if (component == null) {
            component = document.createElement("component");
            component.setAttribute("name", "EnvironmentManager");
            project.appendChild(component);
        }
        Element option = childWithName(component, "option", "environments");
        if (option == null) {
            option = document.createElement("option");
            option.setAttribute("name", "environments");
            component.insertBefore(option, component.getFirstChild());
        }
        Element list = firstChild(option, "list");
        if (list == null) {
            list = document.createElement("list");
            option.appendChild(list);
        }
        return list;
    }

    private static Element findEnvironment(Element list, String name) {
        for (Element environment : children(list, "Environment")) {
            Element option = childWithName(environment, "option", "name");
            if (option != null && name.equals(option.getAttribute("value"))) {
                return environment;
            }
        }
        return null;
    }

    /**
     * Set {@code <option name=… value=…/>} on {@code environment}, or remove it for a {@code null} value — the
     * way IntelliJ's serializer leaves out a setting at its default. A new option goes where IntelliJ puts it,
     * in the order of the names. Returns whether anything changed.
     */
    private static boolean setOption(Element environment, String name, String value) {
        Element option = childWithName(environment, "option", name);
        if (value == null) {
            if (option == null) {
                return false;
            }
            environment.removeChild(option);
            return true;
        }
        if (option != null) {
            if (value.equals(option.getAttribute("value"))) {
                return false;
            }
            option.setAttribute("value", value);
            return true;
        }
        option = environment.getOwnerDocument().createElement("option");
        option.setAttribute("name", name);
        option.setAttribute("value", value);
        Element before = null;
        for (Element sibling : children(environment, "option")) {
            if (sibling.getAttribute("name").compareTo(name) > 0) {
                before = sibling;
                break;
            }
        }
        environment.insertBefore(option, before);
        return true;
    }

    /**
     * Add {@code /midpoint.xml} to {@code .idea/.gitignore}, or {@code null} when it is there already. The file
     * holds servers from your own config; committed, every clone would get them, which is what midgie keeps a
     * tree's own config from deciding. A new {@code .gitignore} also gets the two entries IntelliJ writes into
     * the one it creates itself, which it no longer does once the folder exists.
     */
    private static String ignoreStudioState(File ideaDir) throws IOException {
        return ignore(new File(ideaDir, ".gitignore"), "/midpoint.xml",
                "# Studio's environments: servers from your own config, not the project's",
                "# Default ignored files\n/shelf/\n/workspace.xml\n");
    }

    /**
     * Add {@code entry}, under {@code comment}, to the {@code gitignore} file, creating it with {@code preamble}
     * first when it is missing. Returns what was done, or {@code null} when the entry is there already.
     */
    private static String ignore(File gitignore, String entry, String comment, String preamble) throws IOException {
        String bare = entry.substring(1);
        String content = "";
        if (gitignore.isFile()) {
            content = Files.readString(gitignore.toPath(), StandardCharsets.UTF_8);
            for (String line : content.split("\\R")) {
                if (line.strip().equals(entry) || line.strip().equals(bare)) {
                    return null;
                }
            }
        } else {
            content = preamble;
        }
        String separator = content.isEmpty() || content.endsWith("\n") ? "" : "\n";
        write(gitignore.toPath(), content + separator + comment + "\n" + entry + "\n");
        return "Added " + entry + " to " + gitignore + ".";
    }

    /**
     * {@link Io#writeAtomically} with the permissions these files want: an existing file keeps its own, a new one
     * gets {@code rw-r--r--}. The atomic write makes every file owner-only, which suits a payload that may hold a
     * password; a pom or a {@code .gitignore} is project content, and IntelliJ writes its files readable too.
     */
    private static void write(java.nio.file.Path target, String content) throws IOException {
        java.util.Set<java.nio.file.attribute.PosixFilePermission> mode = null;
        boolean posix = target.getFileSystem().supportedFileAttributeViews().contains("posix");
        if (posix) {
            mode = Files.exists(target) ? Files.getPosixFilePermissions(target)
                    : java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--");
        }
        Io.writeAtomically(target, content);
        if (mode != null) {
            Files.setPosixFilePermissions(target, mode);
        }
    }

    private static String serialize(Document document) throws IOException {
        stripWhitespace(document.getDocumentElement());
        document.setXmlStandalone(true);
        try {
            TransformerFactory factory = TransformerFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            Transformer transformer = factory.newTransformer();
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            transformer.setOutputProperty(OutputKeys.INDENT, "yes");
            transformer.setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2");
            StringWriter out = new StringWriter();
            transformer.transform(new DOMSource(document), new StreamResult(out));
            // The JDK's serializer runs the declaration and the root together on one line.
            return out.toString().replaceFirst("\\?><", "?>\n<").stripTrailing() + "\n";
        } catch (Exception e) {
            throw new IOException("cannot write Studio's state file: " + e.getMessage(), e);
        }
    }

    /** Whitespace-only text left by the old indentation, which the serializer would otherwise indent again. */
    private static void stripWhitespace(Node node) {
        NodeList children = node.getChildNodes();
        for (int i = children.getLength() - 1; i >= 0; i--) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.TEXT_NODE && child.getTextContent().isBlank()) {
                node.removeChild(child);
            } else if (child.getNodeType() == Node.ELEMENT_NODE) {
                stripWhitespace(child);
            }
        }
    }

    private static Element childWithName(Element parent, String tag, String name) {
        for (Element child : children(parent, tag)) {
            if (name.equals(child.getAttribute("name"))) {
                return child;
            }
        }
        return null;
    }

    private static Element firstChild(Element parent, String tag) {
        List<Element> all = children(parent, tag);
        return all.isEmpty() ? null : all.get(0);
    }

    private static List<Element> children(Element parent, String tag) {
        List<Element> elements = new ArrayList<>();
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child.getNodeType() == Node.ELEMENT_NODE && tag.equals(child.getNodeName())) {
                elements.add((Element) child);
            }
        }
        return elements;
    }
}
