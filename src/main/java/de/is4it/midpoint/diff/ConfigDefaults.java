/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import picocli.CommandLine;
import picocli.CommandLine.Model.ArgSpec;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;

/**
 * Defaults for any option, read from the {@code midgie.properties} files on the search path.
 *
 * <p>It exists because the settings that never change for an environment — the server URL, the account, the
 * CA certificate that makes TLS verify — had to be repeated on every command line, and the only alternative
 * was {@code --insecure}. A file is also the only place a container can carry them: a ConfigMap mounts as a
 * file, and {@code $HOME} in the pod can be persistent.
 *
 * <p><b>Where it comes from</b>: {@code /etc/midgie/midgie.properties}, then {@code $HOME/.midgie.properties},
 * then a file named by the {@code midgie.conf} system property or the {@code MIDGIE_CONF} environment
 * variable. All of them are read and <b>merged per key</b>, later layers winning — so a site file holds what
 * is true of the machine (a CA certificate) while a user file adds only what differs (the account), and
 * neither repeats the other. Naming a file explicitly is the most deliberate of the three and sits on top;
 * because it was named on purpose, a path that does not exist is an error rather than a silent skip.
 *
 * <p><b>Precedence</b>: an option given on the command line wins; then the {@code MIDPOINT_*} environment
 * variables, which describe the environment a process was launched into and so outrank a file on disk; then
 * this file; then the option's built-in default.
 *
 * <p><b>Keys</b> are option names without the dashes — {@code url}, {@code cacert}, {@code create-if-absent}
 * — applying to every subcommand that has that option, or qualified with the command to narrow them:
 * {@code midgie.deploy.scope}. That is picocli's own format ({@code PropertiesDefaultProvider}), which looks
 * up the qualified key first and falls back to the bare one; this class adds the precedence rule above and
 * the validation below.
 *
 * <p><b>Paths</b>: a relative file or directory in any of these files — {@code policy = midgie.policy},
 * {@code cacert = ca.pem} — is read from the directory of the file that sets it, the way {@code .editorconfig}
 * and {@code .gitignore} are, not from wherever midgie happens to be run. The tree-local file is found by
 * walking upward from the working directory, so the working directory is exactly what a path in it cannot
 * depend on. A path given on the command line stays relative to the working directory, as any shell user
 * expects.
 *
 * <p><b>Every key is checked</b> against the options that actually exist, because a mistyped key is
 * otherwise a setting that silently does nothing — the same failure the policy file's "matched no object"
 * note exists to prevent. {@code yes} is refused outright: it decides whether a run writes without asking,
 * and a file on disk is not where a human confirms that.
 */
final class ConfigDefaults implements CommandLine.IDefaultValueProvider {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigDefaults.class);

    /** System property naming the file (also settable through JAVA_OPTS, which the launcher passes on). */
    static final String PATH_PROPERTY = "midgie.conf";

    /** Environment variable naming the file. */
    static final String PATH_ENV = "MIDGIE_CONF";

    static final String USER_FILE = ".midgie.properties";
    static final String SYSTEM_FILE = "/etc/midgie/midgie.properties";

    /**
     * A system property naming another site-wide file than {@link #SYSTEM_FILE}. The build's tests set it, so
     * a machine's own {@code /etc/midgie} cannot change what they test.
     */
    static final String SITE_PROPERTY = "midgie.site.conf";

    /** The tree-local file, searched for upward from the working directory. */
    static final String TREE_FILE = ".midgie.properties";

    /**
     * Whether {@code target} is a path midgie would read as a <em>tree-local</em> file rather than as the
     * user's own — the same judgement {@link #load} makes, since the two share a name and differ only in
     * where they sit. Used by {@code init --write-properties} to decide which template to write.
     */
    static boolean isTreeFilePath(File target) {
        if (target == null || !TREE_FILE.equals(target.getName())) {
            return false;
        }
        return !sameFile(target, new File(System.getProperty("user.home", ""), USER_FILE));
    }

    /**
     * The filename midgie would <em>read</em> from {@code dir} — so {@code init --write-properties <dir>}
     * writes a file that is actually picked up rather than one that sits there doing nothing.
     *
     * <p>Only the site directory differs: {@code /etc/midgie/midgie.properties} carries no leading dot,
     * while the user's file and a tree-local one are both {@code .midgie.properties}. Derived from the same
     * constants the search path uses, not a convention invented here.
     */
    static String propertiesNameFor(File dir) {
        File siteDir = new File(SYSTEM_FILE).getParentFile();
        if (dir != null && siteDir != null && sameFile(dir, siteDir)) {
            return new File(SYSTEM_FILE).getName();
        }
        return USER_FILE;
    }

    /**
     * Options a file may not set. {@code yes} authorises something irreversible without a person present: it
     * turns off the confirmation that stands between a tree and a live server. A default that quietly makes
     * every later run non-interactive is exactly the accident this tool refuses elsewhere. ({@code prune} was
     * refused for the same reason while deleting was opt-in; removing what a tracked tree dropped is the
     * default now, still behind that confirmation, and {@code no-prune} — which only ever deletes less — may
     * be set anywhere.) {@code overwrite} lets {@code deploy --plan} replace a plan that may be under review, which
     * is a decision about that one plan; in a file it would also apply to every deploy that writes no plan, and
     * fail each of them for it. {@code revert-server-changes} undoes edits made on a server the tree is pulled from,
     * which is a decision about the edits one run found. Each maps to the reason the refusal gives.
     */
    private static final Map<String, String> REFUSED = Map.of(
            "yes", "it decides whether a run writes without asking",
            "overwrite", "it decides whether a plan someone may be reviewing is replaced",
            "revert-server-changes", "it decides whether edits made on the server that the tree has not taken in "
                    + "are undone",
            "profile", "it picks the server and the files a run works on, which the command should show",
            "purge", "it decides whether files of the tree are deleted");

    /** The key that declares the profile names: {@code profiles = dev, test, prod}. */
    static final String PROFILES_KEY = "profiles";

    /** The key, valid under a profile's prefix only, that lists the files and folders the profile works on. */
    static final String SOURCES_KEY = "sources";

    /** One segment of a profile name; {@code crm.prod} is two. */
    private static final java.util.regex.Pattern PROFILE_SEGMENT =
            java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]*");

    /**
     * Keys that named a flag which has since become the default. The option still parses on the command
     * line so that existing scripts keep working, which is exactly why a file setting it must be refused
     * rather than ignored: it would sit there meaning the opposite of what its author intended, and this
     * class exists to stop a setting that silently does nothing.
     */
    private static final Map<String, String> NOW_DEFAULT = Map.of(
            "create-if-absent", "no-create-if-absent",
            "match-by-name", "no-match-by-name",
            "prune", "no-prune");

    /**
     * The only options a <b>tree-local</b> file may set.
     *
     * <p>An allowlist, not an extension of {@link #REFUSED}, and the difference matters. The site and user
     * files belong to the operator, so naming the few dangerous keys is enough. A tree file arrives with
     * somebody else's repository: cloning it and running even {@code deploy --dry-run} would authenticate to
     * whatever server that file names, so a denylist that fails <em>open</em> for every option added later is
     * the wrong shape. These keys describe how a deployment wants to be reconciled and where its safety net
     * belongs; {@code url}, {@code user}, {@code password*}, {@code insecure}, {@code cacert} and
     * {@code proxy*} decide where credentials go and are deliberately absent — a proxy most of all, since a
     * cloned repository naming one would route somebody else's Basic header through a machine of its
     * choosing.
     *
     * <p>{@code no-rollback-plan} is absent too, on the rule the class already applies to {@code yes}: a file
     * may say <em>where</em> something goes, never <em>whether</em> a safety gate is there at all. A tree may
     * relocate its net; it may not switch it off. {@code no-prune} is allowed: it only ever deletes less.
     *
     * <p>Package-visible so {@link PropertiesTemplate} filters on the same list this validates against. Two
     * copies would drift, and the drift would be silent in the worse direction: a template offering a key
     * that is then refused at load.
     */
    static final Set<String> TREE_ALLOWED = Set.of(
            "rollback-plan", "policy", "scope", "multivalue", "equivalence", "path", "app",
            "schema", "schema-dir", "no-match-by-name", "no-create-if-absent", "retry", "smart-refs",
            "allow-inplace-merge", "no-live-schema", "no-prune", "import-dir", PROFILES_KEY, SOURCES_KEY);

    /**
     * Keys whose environment variable, when set, outranks the file.
     *
     * <p>A list rather than one name because the proxy is spelled four ways: scheme-dependent
     * ({@code https_proxy} for an https server, {@code http_proxy} for a plain one) and in either case,
     * conventionally, in either case of letters. Any of them being set is enough to stand the file down —
     * which of them actually applies is {@link ProxyConfig}'s decision, made once the target URL is known,
     * and defaults are resolved before there is a URL to look at. So an environment that sets only the
     * variable for the <em>other</em> scheme suppresses a {@code proxy} in the file without replacing it, and
     * that run goes direct. Deliberate: a process launched with proxy variables has been told how this
     * machine reaches the network, and a file describing a different machine should not overrule it.
     *
     * <p>The password is one setting a file can spell three ways — {@code password}, {@code password-env},
     * {@code password-file} — so {@code MIDPOINT_PASSWORD} stands all three down. Otherwise a file naming a
     * password file would outrank the variable, since the password order tries both of those options before
     * it, and the password would be the one setting where the file beats the environment. On the command
     * line they still win, as {@code --url} and {@code --user} do.
     */
    private static final Map<String, List<String>> ENV_OVERRIDES = Map.of(
            "url", List.of("MIDPOINT_URL"),
            "user", List.of("MIDPOINT_USER"),
            "password", List.of("MIDPOINT_PASSWORD"),
            "password-env", List.of("MIDPOINT_PASSWORD"),
            "password-file", List.of("MIDPOINT_PASSWORD"),
            "proxy", List.of("https_proxy", "HTTPS_PROXY", "http_proxy", "HTTP_PROXY"),
            "no-proxy", List.of("no_proxy", "NO_PROXY"));

    private final List<File> sources;
    /** Every key as the files give it, profile prefixes included. */
    private final Properties raw;
    private final Map<String, File> rawOrigin;
    /** The keys in effect: the plain ones, overlaid with the selected profile's. */
    private Properties properties;
    private Map<String, File> origin;
    private CommandLine.PropertiesDefaultProvider delegate;
    private final UnaryOperator<String> env;
    private final File treeFile;
    /** The declared profile names, in the order the files declare them. */
    private final List<String> profiles;
    /** Every declared name and every shorter prefix of one: {@code crm.prod} makes {@code crm} a level too. */
    private final Set<String> levels;
    /** Which file declared each name, for a message about it. */
    private final Map<String, File> declaredIn;
    private String profile;
    /** The plain keys the selected profile sets, which then outrank the environment too. */
    private Set<String> fromProfile = Set.of();
    private final Set<String> environmentNoted = new java.util.HashSet<>();

    private ConfigDefaults(List<File> sources, Properties properties, Map<String, File> origin,
            Map<String, File> declaredIn, UnaryOperator<String> env, File treeFile) {
        this.sources = sources;
        this.raw = properties;
        this.rawOrigin = origin;
        this.env = env;
        this.treeFile = treeFile;
        this.declaredIn = declaredIn;
        this.profiles = List.copyOf(declaredIn.keySet());
        Set<String> all = new LinkedHashSet<>();
        for (String name : profiles) {
            all.addAll(chainOf(name));
        }
        this.levels = all;
        select(null);
    }

    /** {@code name} and the levels above it, the most general first: {@code crm}, {@code crm.prod}. */
    private static List<String> chainOf(String name) {
        List<String> chain = new ArrayList<>();
        int dot = name.indexOf('.');
        while (dot > 0) {
            chain.add(name.substring(0, dot));
            dot = name.indexOf('.', dot + 1);
        }
        chain.add(name);
        return chain;
    }

    /** The profile names the files declare, in the order written. */
    List<String> profiles() {
        return profiles;
    }

    /**
     * The profile names {@code file} itself declares, in the order written: for a tree's file, the profiles
     * that tree says it has, without those of other trees a user's own file may also declare.
     */
    List<String> profilesDeclaredIn(File file) {
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, File> entry : declaredIn.entrySet()) {
            if (sameFile(entry.getValue(), file)) {
                names.add(entry.getKey());
            }
        }
        return names;
    }

    /**
     * Whether a config key holds a path: {@code sources}, or an option of any command that takes a file or
     * directory, by the option's name — the key's last segment, so {@code prod.policy} and
     * {@code midgie.deploy.rollback-plan} count as well as {@code policy}.
     */
    static boolean isPathKey(CommandLine root, String key) {
        String name = key.substring(key.lastIndexOf('.') + 1);
        if (SOURCES_KEY.equals(name)) {
            return true;
        }
        java.util.Deque<CommandLine> commands = new java.util.ArrayDeque<>(List.of(root));
        while (!commands.isEmpty()) {
            CommandLine command = commands.pop();
            OptionSpec option = command.getCommandSpec().findOption("--" + name);
            if (option != null && isPathOption(option)) {
                return true;
            }
            commands.addAll(command.getSubcommands().values());
        }
        return false;
    }

    /**
     * The files' value for {@code option} as {@code command} would see it under the selected profile, or
     * {@code null}. The files only: an environment variable such as {@code MIDPOINT_URL} describes the process
     * it is set in, not the profile.
     */
    String fileValue(String option, String command) {
        String value = valueFor(option, command);
        return (value != null && !value.isBlank()) ? value.strip() : null;
    }

    /**
     * The profile or level {@code key} belongs to by its prefix — the longest one, so {@code crm.prod.url} is
     * {@code crm.prod}'s and {@code crm.user} is {@code crm}'s — or {@code null} for a plain key.
     */
    private String profileOf(String key) {
        String owner = null;
        for (int dot = key.indexOf('.'); dot > 0; dot = key.indexOf('.', dot + 1)) {
            if (levels.contains(key.substring(0, dot))) {
                owner = key.substring(0, dot);
            }
        }
        return owner;
    }

    /**
     * Put {@code name}'s keys in effect over the plain ones — {@code prod.url} over {@code url} — or none with
     * {@code null}. For a nested name every level applies, the most general first: {@code crm.*}, then
     * {@code crm.prod.*}. A profile's key wins whichever file it comes from: the profile was asked for on the
     * command line, and a plain key is the default for every run.
     *
     * @throws IllegalArgumentException when no file declares the profile
     */
    void select(String name) {
        if (name != null && !levels.contains(name)) {
            throw new IllegalArgumentException(unknownProfile(name, profiles, sources));
        }
        Properties effective = new Properties();
        Map<String, File> effectiveOrigin = new LinkedHashMap<>();
        Set<String> overlaid = new java.util.HashSet<>();
        for (String key : raw.stringPropertyNames()) {
            if (profileOf(key) == null && !PROFILES_KEY.equals(key)) {
                effective.setProperty(key, raw.getProperty(key));
                effectiveOrigin.put(key, rawOrigin.get(key));
            }
        }
        for (String level : (name != null) ? chainOf(name) : List.<String>of()) {
            String prefix = level + ".";
            for (String key : raw.stringPropertyNames()) {
                if (level.equals(profileOf(key)) && !key.equals(prefix + SOURCES_KEY)) {
                    String plain = key.substring(prefix.length());
                    effective.setProperty(plain, raw.getProperty(key));
                    effectiveOrigin.put(plain, rawOrigin.get(key));
                    overlaid.add(plain.substring(plain.lastIndexOf('.') + 1));
                }
            }
        }
        this.profile = name;
        this.properties = effective;
        this.origin = effectiveOrigin;
        this.fromProfile = overlaid;
        this.delegate = new CommandLine.PropertiesDefaultProvider(effective);
    }

    static String unknownProfile(String name, List<String> declared, List<File> files) {
        return "no profile '" + name + "': " + (declared.isEmpty()
                ? "no config file declares any ('profiles = " + name + ", ...' in " + TREE_FILE + " or ~/" + USER_FILE
                        + ")"
                : "the config files declare " + String.join(", ", declared))
                + (files.isEmpty() ? "" : " (read: " + files + ")") + ".";
    }

    /**
     * Which files and folders the profiles work on.
     *
     * @param selected the profile in effect, or {@code null}
     * @param sources  the selected profile's files and folders; empty when it lists none, or none is selected
     * @param variants folders that some profiles work on and others do not — one stage's part of a tree, say.
     *                 A run that does not take such a folder has not left part of an object out: the folder
     *                 belongs to another profile's run
     */
    record Layout(String selected, List<File> sources, List<File> variants) {

        static final Layout NONE = new Layout(null, List.of(), List.of());

        /**
         * The paths a run works on: the profile's own when none are given; given ones must lie inside them,
         * so that a profile can be narrowed to a folder but never widened past what it was written for.
         *
         * @throws IllegalArgumentException with the reason, when a given path lies outside the profile
         */
        List<File> pathsFor(List<File> given) {
            if (selected == null || sources.isEmpty()) {
                return given;
            }
            if (given == null || given.isEmpty()) {
                return sources;
            }
            for (File path : given) {
                boolean inside = false;
                for (File source : sources) {
                    inside |= canonical(path).toPath().startsWith(canonical(source).toPath());
                }
                if (!inside) {
                    throw new IllegalArgumentException(path + " is not part of profile '" + selected + "', which "
                            + "works on " + sources + ". Leave the path out, or give one inside those.");
                }
            }
            return given;
        }
    }

    /** The layout the files declare, with {@link #select the selected profile}'s sources. */
    Layout layout() {
        Map<String, List<File>> byProfile = new LinkedHashMap<>();
        for (String name : profiles) {
            List<File> listed = sourcesOf(name);
            if (!listed.isEmpty()) {
                byProfile.put(name, listed);
            }
        }
        // Profiles are alternatives to each other only within one tree, or one tenant: comparing the profiles of
        // unrelated trees would make every folder of each a "variant", and a run in one tree would stop counting
        // its own files outside the run.
        Map<String, List<List<File>>> groups = new LinkedHashMap<>();
        for (Map.Entry<String, List<File>> entry : byProfile.entrySet()) {
            groups.computeIfAbsent(groupOf(entry.getKey(), entry.getValue()), group -> new ArrayList<>())
                    .add(entry.getValue());
        }
        List<File> variants = new ArrayList<>();
        for (List<List<File>> group : groups.values()) {
            for (List<File> listed : group) {
                for (File source : listed) {
                    boolean everywhere = true;
                    for (List<File> other : group) {
                        everywhere &= other.contains(source);
                    }
                    if (!everywhere && !variants.contains(source)) {
                        variants.add(source);
                    }
                }
            }
        }
        return new Layout(profile, (profile != null) ? sourcesOf(profile) : List.of(), variants);
    }

    /**
     * Which profiles {@code name} is an alternative to: those under the same first level ({@code crm.*}), or
     * else those whose sources lie in the same tree — the git work tree of its first source, else the folder of
     * the tree-local file that applies there, else that source itself.
     */
    private static String groupOf(String name, List<File> listed) {
        int dot = name.indexOf('.');
        if (dot > 0) {
            return "level:" + name.substring(0, dot);
        }
        File first = listed.get(0);
        File folder = first.isDirectory() ? first : first.getParentFile();
        if (folder == null) {
            return "path:" + first;
        }
        GitRevision git = GitRevision.of(folder);
        File top = git.isRepository() ? git.topLevel() : null;
        if (top != null) {
            return "tree:" + canonical(top);
        }
        File tree = locateTreeFile(folder).file();
        return (tree != null) ? "tree:" + canonical(tree.getAbsoluteFile().getParentFile()) : "path:" + first;
    }

    /**
     * A profile's {@code sources}, each read from the folder of the file that lists it: the most specific level
     * that lists any, so {@code crm.sources} serves every {@code crm.*} profile that does not list its own.
     */
    private List<File> sourcesOf(String name) {
        String key = null;
        for (String level : chainOf(name)) {
            if (raw.getProperty(level + "." + SOURCES_KEY) != null) {
                key = level + "." + SOURCES_KEY;
            }
        }
        List<File> files = new ArrayList<>();
        if (key == null) {
            return files;
        }
        String value = raw.getProperty(key);
        File base = rawOrigin.get(key).getAbsoluteFile().getParentFile();
        for (String entry : value.split(",")) {
            if (!entry.isBlank()) {
                File file = new File(entry.strip());
                files.add(canonical(file.isAbsolute() ? file : new File(base, entry.strip())));
            }
        }
        return files;
    }

    private static File canonical(File file) {
        try {
            return file.getCanonicalFile();
        } catch (IOException e) {
            return file.getAbsoluteFile();
        }
    }

    /** One line saying which profile is in effect, what it works on and where it goes; {@code null} without one. */
    String profileSummary() {
        if (profile == null) {
            return null;
        }
        Layout layout = layout();
        String url = properties.getProperty("url");
        return "profile " + profile + (layout.sources().isEmpty() ? "" : ": " + layout.sources())
                + ((url != null) ? " -> " + url.strip() : "");
    }

    /** Load and merge the configured files, or {@code null} when there are none. */
    static ConfigDefaults load() throws IOException {
        return load(System::getenv);
    }

    /** As {@link #load()}, with {@code treeFile} as the tree-local file instead of the working directory's. */
    static ConfigDefaults load(File treeFile) throws IOException {
        return load(System::getenv, new File(System.getProperty(SITE_PROPERTY, SYSTEM_FILE)),
                new File(System.getProperty("user.home", ""), USER_FILE), treeFile);
    }

    /**
     * The tree-local file of the tree the selected profile works on — found from its first source, as it would
     * be from a working directory there — when that is not the file these settings were read with. {@code null}
     * when it is the same, or no profile with sources is selected. A profile run from inside another checkout
     * would otherwise take that checkout's policy, plan folder and scope.
     */
    TreeFile profileTreeFile() {
        List<File> listed = layout().sources();
        if (profile == null || listed.isEmpty()) {
            return null;
        }
        File first = listed.get(0);
        File folder = first.isDirectory() ? first : first.getParentFile();
        TreeFile own = (folder != null) ? locateTreeFile(folder) : TreeFile.NONE;
        boolean same = (own.file() == null) ? treeFile == null
                : treeFile != null && sameFile(own.file(), treeFile);
        return same ? null : own;
    }

    /** The tree-local file these settings were read with, or {@code null}. */
    File treeFile() {
        return treeFile;
    }

    /** The profile in effect, or {@code null}. */
    String selected() {
        return profile;
    }

    /** Whether {@code name} is a declared profile or a level above one. */
    boolean knows(String name) {
        return levels.contains(name);
    }

    static ConfigDefaults load(UnaryOperator<String> env) throws IOException {
        return load(env, new File(System.getProperty(SITE_PROPERTY, SYSTEM_FILE)),
                new File(System.getProperty("user.home", ""), USER_FILE),
                locateTreeFile(new File(System.getProperty("user.dir", "."))).file());
    }

    static ConfigDefaults load(UnaryOperator<String> env, File siteFile, File userFile) throws IOException {
        return load(env, siteFile, userFile, null);
    }

    /**
     * The tree-local file that applies from {@code start}, or none; and when a file was found but is not used,
     * why — for a warning the caller prints once.
     *
     * @param file    the file to read, or {@code null}
     * @param ignored the reason a file that was found is not read, or {@code null}
     */
    record TreeFile(File file, String ignored) {
        static final TreeFile NONE = new TreeFile(null, null);
    }

    /**
     * The {@code .midgie.properties} that applies from {@code start}.
     *
     * <p>Upward from the working directory rather than from the deployed path, because the config has to be
     * in hand before the command line is parsed and the path is not known yet. That makes it the same
     * convention {@code .editorconfig} and {@code .gitignore} use, and it is predictable: the file that
     * applies is the one belonging to the checkout you are standing in.
     *
     * <p>Inside a git checkout the nearest file up to the repository root applies, and the walk never goes
     * above that root. Outside one only the working directory's own file does: walking up without a repository
     * to stop at climbed to {@code /}, and from {@code /tmp/work} picked up a {@code /tmp/.midgie.properties}
     * anyone could have left there. (Outside a checkout is still worth supporting — a ConfigMap-mounted tree has
     * no {@code .git}, and its {@code rollback-plan} setting has to keep working.)
     *
     * <p>A file that anyone may change, or that belongs to another user who is not root, is not read either.
     * Group-writable is allowed: the container image runs in group 0 with {@code g=u} on purpose.
     *
     * <p>Since the file may be found from any subdirectory, a relative path in it is read from the file's own
     * directory (see {@link #defaultValue}), so {@code policy = midgie.policy} at the repository root names the
     * same file wherever in the checkout midgie is run.
     */
    static TreeFile locateTreeFile(File start) {
        File cwd = start.getAbsoluteFile();
        File nearest = null;
        for (File dir = cwd; dir != null; dir = dir.getParentFile()) {
            File candidate = new File(dir, TREE_FILE);
            if (nearest == null && candidate.isFile()) {
                nearest = candidate;
            }
            if (new File(dir, ".git").exists()) {
                return (nearest != null) ? trusted(nearest) : TreeFile.NONE; // the repository root
            }
        }
        File own = new File(cwd, TREE_FILE);
        if (own.isFile()) {
            return trusted(own);
        }
        return (nearest != null)
                ? new TreeFile(null, nearest + ": it is above the working directory and outside any git checkout, "
                        + "so it is not this tree's")
                : TreeFile.NONE;
    }

    /** {@code file}, or why it is not read: anyone may write it, or it belongs to another user who is not root. */
    private static TreeFile trusted(File file) {
        java.nio.file.Path path = file.toPath();
        try {
            if (path.getFileSystem().supportedFileAttributeViews().contains("posix")
                    && java.nio.file.Files.getPosixFilePermissions(path)
                            .contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE)) {
                return new TreeFile(null, file + ": any user may change it");
            }
            Integer owner = uid(path);
            Integer self = uid(java.nio.file.Path.of("/proc/self"));
            if (owner != null && self != null && owner != 0 && !owner.equals(self)) {
                return new TreeFile(null, file + ": it belongs to another user ("
                        + java.nio.file.Files.getOwner(path).getName() + ")");
            }
        } catch (IOException e) {
            LOG.debug("could not check who may change {}", file, e);
        }
        return new TreeFile(file, null);
    }

    /** The numeric owner of {@code path}, or {@code null} where the file system does not say (not Linux). */
    private static Integer uid(java.nio.file.Path path) {
        try {
            return (Integer) java.nio.file.Files.getAttribute(path, "unix:uid");
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The layers, lowest precedence first: the site file, the user's file, then a file named explicitly.
     * They are <em>merged per key</em> rather than the first one found winning outright, so a site file can
     * hold what is true of the machine (a CA certificate, a scope) while a user file adds only the account —
     * and neither has to repeat the other. A file named by hand sits on top, since naming it is the most
     * deliberate act of the three, and a path that does not exist is an error rather than a silent skip.
     *
     * <p>{@code siteFile} and {@code userFile} are parameters so a test can point them somewhere writable.
     */
    static ConfigDefaults load(UnaryOperator<String> env, File siteFile, File userFile, File treeFile)
            throws IOException {
        // The tree file shares a name with the user's. If the upward walk landed on the user's own file, it
        // is not a tree file at all, and validating it against the allowlist would reject the account the
        // operator legitimately keeps there.
        if (treeFile != null && userFile != null && sameFile(treeFile, userFile)) {
            treeFile = null;
        }
        List<File> layers = new ArrayList<>();
        // Lowest precedence of the file layers: the tree suggests, the operator's own files override.
        addIfPresent(layers, treeFile);
        addIfPresent(layers, siteFile);
        addIfPresent(layers, userFile);
        File explicit = explicitPath(env);
        if (explicit != null) {
            if (!explicit.isFile()) {
                throw new IOException("no config file at " + explicit + " (named by "
                        + (System.getProperty(PATH_PROPERTY) != null ? "-D" + PATH_PROPERTY : PATH_ENV)
                        + "); point it at a file or unset it.");
            }
            addIfPresent(layers, explicit);
        }
        if (layers.isEmpty()) {
            // Saying so matters as much as listing what was found: without this line, "no file anywhere" and
            // "the flag did not work" look identical, which is the wrong thing to be guessing about while
            // troubleshooting where a setting came from.
            LOG.debug("config: no midgie.properties on the search path ({}, {}); every option keeps its "
                    + "built-in default", siteFile, userFile);
            return null;
        }

        Properties merged = new Properties();
        Map<String, File> origin = new LinkedHashMap<>();
        // The one key that adds up rather than being overridden: every file may declare profiles of its own.
        Map<String, File> declared = new LinkedHashMap<>();
        for (File file : layers) {
            Properties layer = read(file);
            String names = layer.getProperty(PROFILES_KEY);
            if (names != null) {
                for (String name : names.split(",")) {
                    if (!name.isBlank()) {
                        declared.putIfAbsent(name.strip(), file);
                    }
                }
            }
            LOG.debug("config: {} setting(s) from {}", layer.size(), file);
            for (String key : new TreeSet<>(layer.stringPropertyNames())) {
                File previous = origin.get(key);
                if (previous != null) {
                    LOG.debug("config:   {} from {} overrides {}", key, file, previous);
                }
                merged.setProperty(key, layer.getProperty(key));
                origin.put(key, file);   // last layer to set a key owns it, and answers for it
            }
        }
        // Keys and their source, never values: one of these keys is 'password'.
        for (Map.Entry<String, File> entry : new TreeMap<>(origin).entrySet()) {
            LOG.trace("config: {} <- {}", entry.getKey(), entry.getValue());
        }
        return new ConfigDefaults(List.copyOf(layers), merged, origin, declared, env, treeFile);
    }

    /** Add a readable file, skipping one already in the list — an explicit path may name the user's file. */
    private static void addIfPresent(List<File> layers, File file) {
        if (file == null || !file.isFile()) {
            return;
        }
        if (!file.canRead()) {
            // A file that is there but unreadable is a different problem from one that is absent, and
            // skipping it without a word leaves the settings in it mysteriously not applying.
            LOG.debug("config: {} exists but is not readable; skipped", file);
            return;
        }
        for (File present : layers) {
            if (sameFile(present, file)) {
                return;
            }
        }
        layers.add(file);
    }

    private static boolean sameFile(File one, File other) {
        try {
            return one.getCanonicalFile().equals(other.getCanonicalFile());
        } catch (IOException e) {
            return one.getAbsoluteFile().equals(other.getAbsoluteFile());
        }
    }

    private static File explicitPath(UnaryOperator<String> env) {
        String property = System.getProperty(PATH_PROPERTY);
        if (property != null && !property.isBlank()) {
            return new File(property.trim());
        }
        String variable = env.apply(PATH_ENV);
        return (variable != null && !variable.isBlank()) ? new File(variable.trim()) : null;
    }

    /**
     * The file's settings, read as UTF-8 — what every editor writes today — and as ISO-8859-1 only when it is
     * not valid UTF-8, as Java's own resource bundles do. {@code Properties.load} of a stream reads ISO-8859-1
     * outright, so a password or proxy user with a character beyond ASCII arrived garbled.
     */
    static Properties read(File file) throws IOException {
        Properties properties = new Properties();
        byte[] bytes = java.nio.file.Files.readAllBytes(file.toPath());
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            LOG.debug("config: {} is not UTF-8; reading it as ISO-8859-1", file);
            text = new String(bytes, StandardCharsets.ISO_8859_1);
        }
        try {
            properties.load(new java.io.StringReader(text));
        } catch (IllegalArgumentException e) {
            // A malformed unicode escape in a value throws this, and the message alone does not name the file.
            throw new IOException("cannot read " + file + ": " + e.getMessage(), e);
        }
        return properties;
    }

    /**
     * Refuse a file that cannot mean what it says: an unknown key (a typo, or an option from another version)
     * would sit there doing nothing, and a refused key would weaken a safety gate.
     */
    void validate(CommandLine root) throws IOException {
        Set<String> known = knownKeys(root);
        Map<String, File> origin = rawOrigin;
        for (String name : profiles) {
            for (String segment : name.split("\\.", -1)) {
                // A part named like a key would make a key mean two things: crm.user the user of profile crm,
                // or profile crm.user; crm.sources the sources of crm, or profile crm.sources.
                boolean isKey = "midgie".equals(segment) || known.contains(segment) || SOURCES_KEY.equals(segment)
                        || PROFILES_KEY.equals(segment);
                if (!PROFILE_SEGMENT.matcher(segment).matches() || isKey) {
                    throw new IOException(declaredIn.get(name) + " declares the profile '" + name + "', which cannot "
                            + "be a profile name: " + (isKey
                                    ? "'" + segment + "' is the name of a setting, and " + name + ".… would read as "
                                            + "that setting of the profile above it"
                                    : "use letters, digits, '-' and '_', with a '.' between levels (crm.prod)")
                            + ".");
                }
            }
        }
        for (String fullKey : new TreeSet<>(raw.stringPropertyNames())) {
            if (PROFILES_KEY.equals(fullKey)) {
                continue;
            }
            String owner = profileOf(fullKey);
            String key = (owner != null) ? fullKey.substring(owner.length() + 1) : fullKey;
            String option = key.substring(key.lastIndexOf('.') + 1);
            String refusal = REFUSED.get(option);
            if (refusal != null) {
                throw new IOException(origin.get(fullKey) + " sets '" + fullKey + "', which has to be given on the "
                        + "command line: " + refusal + ".");
            }
            if (SOURCES_KEY.equals(key)) {
                if (owner == null) {
                    throw new IOException(origin.get(fullKey) + " sets '" + SOURCES_KEY + "' on its own; it belongs "
                            + "to a profile: '<profile>." + SOURCES_KEY + " = common, stages/prod', with the profile "
                            + "declared in '" + PROFILES_KEY + "'.");
                }
                continue;
            }
            String replacement = NOW_DEFAULT.get(option);
            if (replacement != null) {
                throw new IOException(origin.get(fullKey) + " sets '" + fullKey + "', which no longer decides "
                        + "anything: " + option + " is the default now. Remove it, or set '" + replacement
                        + " = true' to turn that behaviour off.");
            }
            if (!known.contains(key)) {
                // The longest tail that is an option: what comes before it was meant as a profile.
                String meant = null;
                for (int dot = fullKey.indexOf('.'); dot > 0; dot = fullKey.indexOf('.', dot + 1)) {
                    if (known.contains(fullKey.substring(dot + 1)) && !fullKey.startsWith("midgie.")) {
                        meant = fullKey.substring(0, dot);
                        break;
                    }
                }
                String hint = (meant != null && !levels.contains(meant))
                        ? " If '" + meant + "' is meant as a profile, declare it: '" + PROFILES_KEY + " = " + meant
                                + "'."
                        : "";
                throw new IOException(origin.get(fullKey) + " sets '" + fullKey + "', which is not a midgie option. "
                        + "Keys are option names without the dashes (url, cacert, scope), optionally qualified with "
                        + "the command (midgie.deploy.scope) or a declared profile (prod.url)." + hint);
            }
            if (treeFile != null && sameFile(treeFile, origin.get(fullKey)) && !TREE_ALLOWED.contains(option)) {
                throw new IOException(origin.get(fullKey) + " sets '" + fullKey + "', which a tree-local config file "
                        + "may not set: it travels with the repository, and this key decides where "
                        + "credentials go or whether a safety gate applies. Allowed here: "
                        + String.join(", ", new TreeSet<>(TREE_ALLOWED)) + ". Put the rest in "
                        + "~/" + USER_FILE + " or pass it on the command line.");
            }
        }
    }

    /**
     * The tree-local file and the keys it supplied, or {@code null} when there is none.
     *
     * <p>Worth printing at the top of a run rather than logging at debug: a config file that came with a
     * checkout is the one an operator is least likely to know about, and for a key like {@code rollback-plan}
     * it is also what tells them where to look after a bad deploy.
     */
    String treeFileSummary() {
        if (treeFile == null) {
            return null;
        }
        Set<String> keys = new TreeSet<>();
        for (Map.Entry<String, File> entry : rawOrigin.entrySet()) {
            if (sameFile(treeFile, entry.getValue())) {
                keys.add(entry.getKey());
            }
        }
        return keys.isEmpty() ? null : treeFile + " supplied " + String.join(", ", keys);
    }

    /** Every option name, bare and qualified with its command, across the whole command hierarchy. */
    private static Set<String> knownKeys(CommandLine command) {
        Set<String> keys = new LinkedHashSet<>();
        collectKeys(command, keys);
        return keys;
    }

    private static void collectKeys(CommandLine command, Set<String> keys) {
        CommandSpec spec = command.getCommandSpec();
        for (OptionSpec option : spec.options()) {
            String name = stripPrefix(option.longestName());
            keys.add(name);
            keys.add(spec.qualifiedName(".") + "." + name);
        }
        for (CommandLine subcommand : command.getSubcommands().values()) {
            collectKeys(subcommand, keys);
        }
    }

    private static String stripPrefix(String name) {
        int i = 0;
        while (i < name.length() && !Character.isLetterOrDigit(name.charAt(i))) {
            i++;
        }
        return name.substring(i);
    }

    @Override
    public String defaultValue(ArgSpec argSpec) throws Exception {
        if (!argSpec.isOption()) {
            return delegate.defaultValue(argSpec);
        }
        OptionSpec option = (OptionSpec) argSpec;
        String key = stripPrefix(option.longestName());
        if (REFUSED.containsKey(key)) {
            return null;   // validate() already refused the file; belt and braces
        }
        for (String variable : ENV_OVERRIDES.getOrDefault(key, List.of())) {
            String value = env.apply(variable);
            if (value != null && !value.isBlank() && fromProfile.contains(key)) {
                // The profile was asked for by name on this command line, and pairing its files with the
                // server it names is what it is for; the environment is said to be set aside, not followed.
                String own = properties.getProperty(key);
                boolean same = !key.startsWith("password") && own != null && own.strip().equals(value.strip());
                if (!same && environmentNoted.add(variable)) {
                    System.err.println("midgie: note: profile " + profile + " sets " + key + ", so " + variable
                            + " from the environment is not used.");
                }
                break;
            }
            if (value != null && !value.isBlank()) {
                // The environment describes the process this run was launched into; the file describes a
                // machine. Letting the file win would mean a pod's MIDPOINT_URL was quietly ignored.
                LOG.trace("config: {} not applied, {} is set", key, variable);
                return null;
            }
        }
        String value = delegate.defaultValue(argSpec);
        if (value == null || value.isBlank() || !isPathOption(option) || new File(value.trim()).isAbsolute()) {
            return value;
        }
        File source = origin.get(keyUsedFor(option, key));
        if (source == null) {
            return value;
        }
        File base = source.getAbsoluteFile().getParentFile();
        String resolved = base.toPath().resolve(value.trim()).normalize().toString();
        LOG.trace("config: {} = {} is relative to {}, so {}", key, value, source, resolved);
        return resolved;
    }

    /**
     * Whether an option takes a file or directory, judged from its declared type so that an option added
     * later is covered without a list here to keep in step. An array counts by its component type
     * ({@code --schema} is repeatable).
     */
    private static boolean isPathOption(OptionSpec option) {
        Class<?> type = option.type();
        if (type.isArray()) {
            type = type.getComponentType();
        }
        return File.class.equals(type) || java.nio.file.Path.class.equals(type);
    }

    /**
     * The property key that supplied an option's value, in the order {@link CommandLine.PropertiesDefaultProvider}
     * looks it up: qualified with the command first, then bare. Needed because the two may come from different
     * files, and a relative path belongs to the file it is written in.
     */
    private String keyUsedFor(OptionSpec option, String key) {
        CommandSpec command = option.command();
        if (command != null) {
            String qualified = command.qualifiedName(".") + "." + key;
            if (properties.getProperty(qualified) != null) {
                return qualified;
            }
        }
        return key;
    }

    /**
     * The file's value for {@code option} as {@code command} would see it: {@code midgie.<command>.<option>} when
     * that is set, else the bare {@code option} — the lookup picocli itself makes. For the settings read before any
     * command runs ({@link Main#main}); matching any key that ends in the option's name made
     * {@code midgie.init.insecure = true} switch hostname verification off for every command.
     *
     * @param command the subcommand being run, or {@code null} when there is none
     */
    private String valueFor(String option, String command) {
        if (command != null) {
            String qualified = properties.getProperty("midgie." + command + "." + option);
            if (qualified != null) {
                return qualified;
            }
        }
        return properties.getProperty(option);
    }

    /** Whether the file gives this option a value for {@code command} — for settings that are not switches. */
    boolean isSet(String option, String command) {
        String value = valueFor(option, command);
        return value != null && !value.isBlank();
    }

    /** Whether the file sets this boolean option to true for {@code command}. */
    boolean isEnabled(String option, String command) {
        String value = valueFor(option, command);
        return value != null && "true".equalsIgnoreCase(value.trim());
    }

    /**
     * A warning per config file that supplies {@code password} or {@code proxy-password} — bare or qualified with
     * a command — and that users other than its owner may read. Said rather than refused: a file mounted into a
     * container is often readable by its group on purpose, and failing every run over it would be the wrong
     * trade, but a password nobody knew was exposed is worse than one that is said to be.
     */
    List<String> readablePasswords() {
        Set<File> holding = new LinkedHashSet<>();
        for (String key : raw.stringPropertyNames()) {
            String option = key.substring(key.lastIndexOf('.') + 1);
            if (("password".equals(option) || "proxy-password".equals(option)) && rawOrigin.get(key) != null) {
                holding.add(rawOrigin.get(key));
            }
        }
        List<String> warnings = new ArrayList<>();
        for (File file : holding) {
            java.nio.file.Path path = file.toPath();
            try {
                if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                    Set<java.nio.file.attribute.PosixFilePermission> permissions =
                            java.nio.file.Files.getPosixFilePermissions(path);
                    if (permissions.contains(java.nio.file.attribute.PosixFilePermission.GROUP_READ)
                            || permissions.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_READ)) {
                        warnings.add(file + " holds a password and other users can read it ("
                                + java.nio.file.attribute.PosixFilePermissions.toString(permissions)
                                + "); make it owner-only (chmod 600), or keep the password in password-file or "
                                + "MIDPOINT_PASSWORD instead");
                    }
                }
            } catch (IOException e) {
                LOG.debug("could not read the permissions of {}", file, e);
            }
        }
        return warnings;
    }

    /** The files this configuration came from, lowest precedence first. */
    List<File> sources() {
        return sources;
    }
}
