/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.namespace.QName;

import com.evolveum.midpoint.prism.ComplexTypeDefinition;
import com.evolveum.midpoint.prism.Item;
import com.evolveum.midpoint.prism.ItemDefinition;
import com.evolveum.midpoint.prism.Objectable;
import com.evolveum.midpoint.prism.PrismContainer;
import com.evolveum.midpoint.prism.PrismContainerValue;
import com.evolveum.midpoint.prism.PrismContext;
import com.evolveum.midpoint.prism.PrismObject;
import com.evolveum.midpoint.prism.PrismValue;
import com.evolveum.midpoint.prism.SerializationOptions;
import com.evolveum.midpoint.prism.equivalence.EquivalenceStrategy;
import com.evolveum.midpoint.prism.path.ItemName;

/**
 * Makes {@link ManagedProjection}'s edits in the text of a tree file, changing the elements they name and not
 * one character elsewhere: the file's comments, layout, namespace prefixes, CDATA sections, line endings and
 * byte-order mark stay as they were.
 *
 * <p>The n-th element of an item in the file is the n-th value prism read for it, which is checked rather than
 * assumed: a count that differs refuses the edit. A deleted element takes its line with it when it stood alone on
 * it. A replaced one is compared with the server's value as prism writes it, element by element, and only what
 * differs is rewritten: a changed script keeps its {@code <expression>} and {@code <code>} elements and their
 * CDATA, and only the code inside changes. Where the structure differs, the element is written whole, indented to
 * where the old one stood.
 *
 * <p>{@link #insert} is the other direction, for {@code pull --import}: it adds to a file what the server holds
 * and no file of the tree declares, as new elements, and changes nothing the file has.
 *
 * <p><b>Verify, or refuse.</b> The edited text must read back as intended — the file with the edits made
 * ({@link ManagedProjection#applied}), or the file combined with what was added — otherwise nothing is written
 * and the file is named. A file in an encoding other than UTF-8 is refused outright.
 */
final class ManagedFileEditor {

    /** Why a file could not be edited; the file is left as it was. */
    static final class Refused extends Exception {
        Refused(String message) {
            super(message);
        }
    }

    /** The edited text, and what the edit could not keep (a comment inside an element written anew). */
    record Result(String text, List<String> notes) {
    }

    private static final Pattern ENCODING = Pattern.compile("^\\s*<\\?xml[^>]*encoding\\s*=\\s*[\"']([^\"']+)[\"']");

    private final PrismContext prismContext;

    ManagedFileEditor(PrismContext prismContext) {
        this.prismContext = prismContext;
    }

    /** The spaces prism's serializer indents each level by. */
    private static final int PRISM_INDENT = 4;

    /** A text replacing {@code [start, end)}. */
    private record Splice(int start, int end, String text) {
    }

    /**
     * {@code text}, the content of a managed file that reads as {@code file}, with {@code edits} made.
     *
     * @throws Refused when an edit cannot be placed, or the result does not read back as intended
     */
    Result edit(String text, PrismObject<? extends Objectable> file, List<ManagedProjection.Edit> edits)
            throws Refused {
        try {
            return editOnce(text, file, edits);
        } catch (Refused refused) {
            // Writing a name with the file's own prefix is a nicety; where the result does not read back, the
            // element is written as prism spelled it, with the declaration it needs.
            filePrefixes = false;
            try {
                return editOnce(text, file, edits);
            } catch (Refused again) {
                throw refused;
            } finally {
                filePrefixes = true;
            }
        }
    }

    /** Whether a name prism prefixed its own way is rewritten with the prefix the file binds to that namespace. */
    private boolean filePrefixes = true;

    private Result editOnce(String text, PrismObject<? extends Objectable> file, List<ManagedProjection.Edit> edits)
            throws Refused {
        String lineEnd = text.contains("\r\n") ? "\r\n" : "\n";
        XmlTree.Element root = indexed(text);
        List<String> notes = new ArrayList<>();
        List<Splice> splices = new ArrayList<>();
        for (ManagedProjection.Edit edit : edits) {
            XmlTree.Element element = locate(root, file, edit);
            if (edit.kind() == ManagedProjection.Kind.DELETE) {
                splices.add(deletion(text, element));
            } else {
                splices.addAll(replacement(text, element, edit, lineEnd, notes));
            }
        }
        String edited = spliced(text, splices);
        verify(edited, ManagedProjection.applied(file, edits));
        return new Result(edited, notes);
    }

    /**
     * {@code text}, the content of a file that reads as {@code file}, with what {@code missing} declares beyond
     * it added: the way {@link FragmentUnion} would combine the two, written into the one file. Nothing the file
     * holds is changed. A container the file has is followed into — a single-valued one, or a list entry paired
     * by natural key — and what it lacks is added inside it; everything else is added as a new element: after
     * the last element of the same name, else before the first element the schema orders after it, else at the
     * end of its parent.
     *
     * @throws Refused when an element cannot be placed, or the result does not read back as the two combined
     */
    Result insert(String text, PrismObject<? extends Objectable> file, PrismObject<? extends Objectable> missing)
            throws Refused {
        try {
            return insertOnce(text, file, missing);
        } catch (Refused refused) {
            filePrefixes = false;
            try {
                return insertOnce(text, file, missing);
            } catch (Refused again) {
                throw refused;
            } finally {
                filePrefixes = true;
            }
        }
    }

    private Result insertOnce(String text, PrismObject<? extends Objectable> file,
            PrismObject<? extends Objectable> missing) throws Refused {
        String lineEnd = text.contains("\r\n") ? "\r\n" : "\n";
        XmlTree.Element root = indexed(text);
        List<Splice> splices = new ArrayList<>();
        insertInto(text, root, file.getValue(), missing.getValue(), "", lineEnd, splices);
        if (splices.isEmpty()) {
            return new Result(text, List.of());
        }
        PrismObject<? extends Objectable> expected;
        try {
            java.io.File nowhere = new java.io.File("");
            expected = FragmentUnion.of(List.of(Fragment.of(file, nowhere), Fragment.of(missing, nowhere)));
        } catch (com.evolveum.midpoint.util.exception.SchemaException e) {
            throw new Refused("what the server holds does not combine with it (" + e.getMessage() + ")");
        }
        String edited = spliced(text, splices);
        verify(edited, expected);
        return new Result(edited, List.of());
    }

    /** The elements of a file pull may edit: UTF-8, and readable by {@link XmlTree}. */
    private static XmlTree.Element indexed(String text) throws Refused {
        boolean bom = text.startsWith("\uFEFF");
        Matcher encoding = ENCODING.matcher(bom ? text.substring(1) : text);
        if (encoding.find() && !encoding.group(1).equalsIgnoreCase("UTF-8")
                && !encoding.group(1).equalsIgnoreCase("UTF8")) {
            throw new Refused("it is encoded in " + encoding.group(1) + "; pull edits UTF-8 files only");
        }
        try {
            return XmlTree.parse(text);
        } catch (RuntimeException e) {
            throw new Refused("its XML could not be indexed (" + e.getMessage() + ")");
        }
    }

    /** {@code text} with {@code splices} made; ones at the same place keep the order they were collected in. */
    private static String spliced(String text, List<Splice> splices) throws Refused {
        splices.sort(Comparator.comparingInt(Splice::start));
        for (int i = 1; i < splices.size(); i++) {
            if (splices.get(i).start() < splices.get(i - 1).end()) {
                throw new Refused("two of its edits overlap");
            }
        }
        StringBuilder out = new StringBuilder(text);
        for (int i = splices.size() - 1; i >= 0; i--) {
            Splice splice = splices.get(i);
            out.replace(splice.start(), splice.end(), splice.text());
        }
        return out.toString();
    }

    /** A value to add under {@code name}. */
    private record Added(QName name, PrismValue value, String label) {
    }

    /**
     * Collect the splices that add to {@code element} — which reads as {@code held} — what {@code missing}
     * declares and it does not, pairing values as {@link FragmentUnion} does.
     */
    private void insertInto(String text, XmlTree.Element element, PrismContainerValue<?> held,
            PrismContainerValue<?> missing, String prefix, String lineEnd, List<Splice> splices) throws Refused {
        List<Added> added = new ArrayList<>();
        for (Item<?, ?> item : missing.getItems()) {
            ItemDefinition<?> definition = item.getDefinition();
            if (definition != null && definition.isOperational()) {
                continue;
            }
            QName name = item.getElementName();
            String label = prefix.isEmpty() ? name.getLocalPart() : prefix + "/" + name.getLocalPart();
            Item<?, ?> own = held.findItem(ItemName.fromQName(name));
            if (own == null) {
                for (PrismValue value : item.getValues()) {
                    added.add(new Added(name, value, label));
                }
                continue;
            }
            if (item instanceof PrismContainer<?> source && own instanceof PrismContainer<?> target) {
                List<XmlTree.Element> elements = element.children(name);
                if (elements.size() != target.getValues().size()) {
                    throw new Refused("its " + label + " elements do not line up with the values read from them ("
                            + elements.size() + " element(s), " + target.getValues().size() + " value(s))");
                }
                boolean multiValue = target.getDefinition() == null || target.getDefinition().isMultiValue();
                for (PrismContainerValue<?> value : source.getValues()) {
                    PrismContainerValue<?> match = multiValue
                            ? NaturalKeys.match(target, value, value.getId())
                            : (target.getValues().isEmpty() ? null : target.getValues().get(0));
                    if (match == null) {
                        added.add(new Added(name, value, label));
                        continue;
                    }
                    int index = 0;
                    while (target.getValues().get(index) != match) {
                        index++;
                    }
                    insertInto(text, elements.get(index), match, value, label, lineEnd, splices);
                }
                continue;
            }
            for (PrismValue value : item.getValues()) {
                if (ObjectSplitter.containsEqual(own.getValues(), value)) {
                    continue;
                }
                if (definition == null || definition.isSingleValue()) {
                    throw new Refused("it declares " + label + " with another value than the server holds");
                }
                added.add(new Added(name, value, label));
            }
        }
        if (!added.isEmpty()) {
            place(text, element, held, added, lineEnd, splices);
        }
    }

    /** The splices that put {@code added} into {@code parent}, each where the class comment says. */
    private void place(String text, XmlTree.Element parent, PrismContainerValue<?> held, List<Added> added,
            String lineEnd, List<Splice> splices) throws Refused {
        boolean parentAlone = aloneOnLine(text, parent.start);
        String parentIndent = indentOf(text, parent.start);
        String unit = indentUnit(text, parent);
        if (parent.children.isEmpty()) {
            if (!parent.selfClosing && !text.substring(parent.startTagEnd, parent.contentEnd).isBlank()) {
                throw new Refused("its " + added.get(0).label() + " would go into an element that holds text");
            }
            String childIndent = parentIndent + unit;
            StringBuilder inner = new StringBuilder();
            for (Added one : added) {
                if (parentAlone) {
                    inner.append(lineEnd).append(childIndent);
                }
                inner.append(rendered(one, parent.scope, parentAlone ? childIndent : "", unit, lineEnd));
            }
            if (parentAlone) {
                inner.append(lineEnd).append(parentIndent);
            }
            if (parent.selfClosing) {
                int slash = text.lastIndexOf('/', parent.startTagEnd - 1);
                splices.add(new Splice(slash, parent.end, ">" + inner + "</" + parent.rawName + ">"));
            } else {
                splices.add(new Splice(parent.startTagEnd, parent.contentEnd, inner.toString()));
            }
            return;
        }
        List<QName> order = schemaOrder(held);
        for (Added one : added) {
            XmlTree.Element after = null;
            XmlTree.Element before = null;
            for (XmlTree.Element child : parent.children) {
                if (child.name.equals(one.name())) {
                    after = child;
                }
            }
            if (after == null) {
                int mine = order.indexOf(one.name());
                for (XmlTree.Element child : parent.children) {
                    int theirs = order.indexOf(child.name);
                    if (mine >= 0 && theirs > mine) {
                        before = child;
                        break;
                    }
                }
                if (before == null) {
                    after = parent.children.get(parent.children.size() - 1);
                }
            }
            // A comment standing on its own line(s) right above an element is about that element: go above it.
            int at = (after != null) ? after.start : withItsComments(text, before.start, parent.startTagEnd);
            boolean alone = aloneOnLine(text, at);
            String indent = alone ? indentOf(text, at) : "";
            String xml = rendered(one, parent.scope, indent, unit, lineEnd);
            if (after != null) {
                splices.add(new Splice(after.end, after.end, alone ? lineEnd + indent + xml : xml));
            } else {
                splices.add(new Splice(at, at, alone ? xml + lineEnd + indent : xml));
            }
        }
    }

    /** The item names of {@code value}'s type in the order the schema lists them; empty when it has none. */
    private static List<QName> schemaOrder(PrismContainerValue<?> value) {
        List<QName> order = new ArrayList<>();
        ComplexTypeDefinition type = value.getComplexTypeDefinition();
        if (type != null) {
            for (ItemDefinition<?> definition : type.getDefinitions()) {
                order.add(definition.getItemName());
            }
        }
        return order;
    }

    /**
     * Where the comments standing on lines of their own right above the element at {@code start} begin, or
     * {@code start} when there are none; never before {@code floor}.
     */
    private static int withItsComments(String text, int start, int floor) {
        int at = start;
        while (true) {
            int end = at;
            while (end > floor && Character.isWhitespace(text.charAt(end - 1))) {
                end--;
            }
            if (end - 3 < floor || !text.startsWith("-->", end - 3)) {
                return at;
            }
            int open = text.lastIndexOf("<!--", end - 3);
            if (open < floor || !aloneOnLine(text, open)) {
                return at;
            }
            at = open;
        }
    }

    /**
     * One step of indentation as the file uses it at {@code element}: how far its children stand in from it,
     * else how far it stands in from its parent, else four spaces (a tab where the file indents with tabs).
     */
    private static String indentUnit(String text, XmlTree.Element element) {
        String own = indentOf(text, element.start);
        if (!element.children.isEmpty() && aloneOnLine(text, element.children.get(0).start)) {
            String inner = indentOf(text, element.children.get(0).start);
            if (inner.length() > own.length() && inner.startsWith(own)) {
                return inner.substring(own.length());
            }
        }
        if (element.parent != null && aloneOnLine(text, element.parent.start) && aloneOnLine(text, element.start)) {
            String outer = indentOf(text, element.parent.start);
            if (own.length() > outer.length() && own.startsWith(outer)) {
                return own.substring(outer.length());
            }
        }
        return own.contains("\t") ? "\t" : "    ";
    }

    private static boolean aloneOnLine(String text, int at) {
        int lineStart = text.lastIndexOf('\n', at - 1) + 1;
        return text.substring(lineStart, at).replace("\uFEFF", "").isBlank();
    }

    /** {@code added} as the element to write: prism's serialization, fitted into the file as a replacement is. */
    private String rendered(Added added, Map<String, String> scope, String indent, String unit, String lineEnd)
            throws Refused {
        String serialized;
        try {
            serialized = prismContext.xmlSerializer().options(new SerializationOptions().skipContainerIds(true))
                    .serialize(added.value(), added.name());
            serialized = withoutDeclaredType(serialized, added.value());
            if (filePrefixes) {
                serialized = withPrefixesOf(scope, serialized);
            }
        } catch (Exception e) {
            throw new Refused("the server's " + added.label() + " could not be written as XML (" + e.getMessage()
                    + ")");
        }
        XmlTree.Element fresh;
        try {
            fresh = XmlTree.parse(serialized);
        } catch (RuntimeException e) {
            throw new Refused("the server's " + added.label() + " could not be indexed (" + e.getMessage() + ")");
        }
        return fitted(serialized, fresh, scope, indent, unit, lineEnd);
    }

    /** The element of {@code edit}'s value, walking the file's elements and prism's values side by side. */
    private static XmlTree.Element locate(XmlTree.Element root, PrismObject<? extends Objectable> file,
            ManagedProjection.Edit edit) throws Refused {
        XmlTree.Element element = root;
        PrismContainerValue<?> container = file.getValue();
        for (int i = 0; i < edit.path().size(); i++) {
            ManagedProjection.Step step = edit.path().get(i);
            Item<?, ?> item = container.findItem(ItemName.fromQName(step.item()));
            List<XmlTree.Element> elements = element.children(step.item());
            if (item == null || elements.size() != item.getValues().size()) {
                throw new Refused("its " + edit.label() + " elements do not line up with the values read from them ("
                        + elements.size() + " element(s), " + (item == null ? 0 : item.getValues().size())
                        + " value(s))");
            }
            element = elements.get(step.index());
            if (i < edit.path().size() - 1) {
                container = (PrismContainerValue<?>) item.getValues().get(step.index());
            }
        }
        return element;
    }

    /** Remove {@code element}, and its line when nothing else stands on it. */
    private static Splice deletion(String text, XmlTree.Element element) {
        int start = element.start;
        int end = element.end;
        int lineStart = text.lastIndexOf('\n', start - 1) + 1;
        int lineEnd = text.indexOf('\n', end);
        if (lineEnd < 0) {
            lineEnd = text.length();
        }
        if (text.substring(lineStart, start).isBlank() && text.substring(end, lineEnd).isBlank()) {
            return new Splice(lineStart, Math.min(lineEnd + 1, text.length()), "");
        }
        return new Splice(start, end, "");
    }

    /** The splices that turn {@code element} into the edit's value, as few and as small as they can be. */
    private List<Splice> replacement(String text, XmlTree.Element element, ManagedProjection.Edit edit,
            String lineEnd, List<String> notes) throws Refused {
        String serialized;
        try {
            serialized = prismContext.xmlSerializer().options(new SerializationOptions().skipContainerIds(true))
                    .serialize(edit.value(), element.name);
            serialized = withoutDeclaredType(serialized, edit.value());
            if (filePrefixes) {
                serialized = withPrefixesOf(element.outerScope(), serialized);
            }
        } catch (Exception e) {
            throw new Refused("the server's " + edit.label() + " could not be written as XML (" + e.getMessage() + ")");
        }
        XmlTree.Element fresh;
        try {
            fresh = XmlTree.parse(serialized);
        } catch (RuntimeException e) {
            throw new Refused("the server's " + edit.label() + " could not be indexed (" + e.getMessage() + ")");
        }
        List<Splice> splices = new ArrayList<>();
        merge(text, element, serialized, fresh, lineEnd, edit.label(), notes, splices);
        return splices;
    }

    private static final Pattern XSI_TYPE = Pattern.compile("\\s+([\\w.-]+):type\\s*=\\s*\"([^\"]*)\"");

    /**
     * {@code serialized} without the {@code xsi:type} prism puts on a value written on its own, when it names the
     * type the item declares anyway: in the file the element stands where the schema expects it, and a type
     * attribute there would be noise the old element did not have.
     */
    private static String withoutDeclaredType(String serialized, PrismValue value) {
        if (!(value.getParent() instanceof Item<?, ?> item) || item.getDefinition() == null) {
            return serialized;
        }
        XmlTree.Element root = XmlTree.parse(serialized);
        Matcher type = XSI_TYPE.matcher(serialized.substring(root.start, root.startTagEnd));
        while (type.find()) {
            if (!"http://www.w3.org/2001/XMLSchema-instance".equals(root.scope.get(type.group(1)))) {
                continue;
            }
            String written = type.group(2);
            int colon = written.indexOf(':');
            String namespace = root.scope.get(colon >= 0 ? written.substring(0, colon) : "");
            QName declared = item.getDefinition().getTypeName();
            if (declared != null && declared.getLocalPart().equals(written.substring(colon + 1))
                    && declared.getNamespaceURI().equals(namespace)) {
                return serialized.substring(0, root.start + type.start())
                        + serialized.substring(root.start + type.end());
            }
        }
        return serialized;
    }

    /**
     * Compare an element of the file with the one prism wrote for the server's value: alike in name, attributes
     * and child elements, follow into the children; both holding text only, rewrite the text if it differs;
     * otherwise write the element whole.
     */
    private static void merge(String text, XmlTree.Element old, String serialized, XmlTree.Element fresh,
            String lineEnd, String label, List<String> notes, List<Splice> splices) {
        if (!old.name.equals(fresh.name) || !sameAttributes(old, fresh)) {
            splices.add(whole(text, old, serialized, fresh, lineEnd, label, notes));
            return;
        }
        if (old.children.isEmpty() && fresh.children.isEmpty()) {
            String before = XmlTree.textOf(text, old);
            String after = XmlTree.textOf(serialized, fresh);
            if (before.equals(after)) {
                return;
            }
            if (old.selfClosing) {
                splices.add(whole(text, old, serialized, fresh, lineEnd, label, notes));
                return;
            }
            boolean cdata = XmlTree.isCdata(text, old) && !after.contains("]]>");
            String content = cdata ? "<![CDATA[" + after + "]]>" : XmlTree.escape(after);
            if (text.substring(old.startTagEnd, old.contentEnd).contains("<!--")) {
                notes.add("a comment inside " + label + " was dropped with its old value");
            }
            splices.add(new Splice(old.startTagEnd, old.contentEnd, content.replace("\n", lineEnd)));
            return;
        }
        if (old.children.size() != fresh.children.size()) {
            splices.add(whole(text, old, serialized, fresh, lineEnd, label, notes));
            return;
        }
        for (int i = 0; i < old.children.size(); i++) {
            if (!old.children.get(i).name.equals(fresh.children.get(i).name)) {
                splices.add(whole(text, old, serialized, fresh, lineEnd, label, notes));
                return;
            }
        }
        for (int i = 0; i < old.children.size(); i++) {
            merge(text, old.children.get(i), serialized, fresh.children.get(i), lineEnd, label, notes, splices);
        }
    }

    private static boolean sameAttributes(XmlTree.Element old, XmlTree.Element fresh) {
        if (old.attributes.size() != fresh.attributes.size()) {
            return false;
        }
        for (Map.Entry<String, String> attribute : old.attributes.entrySet()) {
            String other = fresh.attributes.get(attribute.getKey());
            if (other == null || !other.equals(attribute.getValue())) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code old} replaced by {@code fresh} as prism wrote it: with the namespace declarations it needs where the
     * file does not already bind its prefixes the same way, and its lines indented to where {@code old} stood —
     * except the lines of a value, which are content.
     */
    private static Splice whole(String text, XmlTree.Element old, String serialized, XmlTree.Element fresh,
            String lineEnd, String label, List<String> notes) {
        if (text.substring(old.start, old.end).contains("<!--")) {
            notes.add("a comment inside " + label + " was dropped with its old value");
        }
        return new Splice(old.start, old.end,
                fitted(serialized, fresh, old.outerScope(), indentOf(text, old.start), indentUnit(text, old), lineEnd));
    }

    /**
     * {@code serialized} with the names prism prefixed its own way written the file's way: where the element
     * binds a prefix to a namespace that {@code target} — the bindings where it will stand — binds under
     * another prefix, or as its default, the tags use that one. So {@code type="c:RoleType"} becomes
     * {@code type="RoleType"} in a file whose default namespace is the common one, as its author writes it,
     * and no declaration has to be added for {@code c}. Only tags are rewritten; a prefix inside a value —
     * a path, a script — stays, and keeps its declaration.
     */
    private static String withPrefixesOf(Map<String, String> target, String serialized) {
        XmlTree.Element root = XmlTree.parse(serialized);
        Map<String, String> renamed = new LinkedHashMap<>();
        for (Map.Entry<String, String> binding : root.scope.entrySet()) {
            String prefix = binding.getKey();
            if (prefix.isEmpty() || prefix.equals("xml") || binding.getValue().equals(target.get(prefix))) {
                continue;
            }
            if (binding.getValue().equals(target.get(""))) {
                renamed.put(prefix, "");
                continue;
            }
            for (Map.Entry<String, String> theirs : target.entrySet()) {
                if (theirs.getValue().equals(binding.getValue()) && !root.scope.containsKey(theirs.getKey())) {
                    renamed.put(prefix, theirs.getKey() + ":");
                    break;
                }
            }
        }
        if (renamed.isEmpty()) {
            return serialized;
        }
        List<int[]> tags = new ArrayList<>();
        collectTags(root, tags);
        tags.sort(Comparator.comparingInt((int[] tag) -> tag[0]).reversed());
        StringBuilder out = new StringBuilder(serialized);
        for (int[] tag : tags) {
            String text = out.substring(tag[0], tag[1]);
            for (Map.Entry<String, String> rename : renamed.entrySet()) {
                text = text.replaceAll("(?<![\\w.:-])" + Pattern.quote(rename.getKey()) + ":(?=[A-Za-z_])",
                        Matcher.quoteReplacement(rename.getValue()));
            }
            out.replace(tag[0], tag[1], text);
        }
        return out.toString();
    }

    /** The start and end tags under {@code element}, itself included, as ranges of the text. */
    private static void collectTags(XmlTree.Element element, List<int[]> tags) {
        tags.add(new int[] {element.start, element.startTagEnd});
        if (!element.selfClosing) {
            tags.add(new int[] {element.contentEnd, element.end});
        }
        for (XmlTree.Element child : element.children) {
            collectTags(child, tags);
        }
    }

    /**
     * {@code fresh}, as prism wrote it, as it goes into a file: declaring the namespaces it uses that
     * {@code target} — the bindings where it will stand — does not bind the same way, and with its lines after
     * the first indented by {@code indent}, one {@code unit} further for each level prism nested them.
     */
    private static String fitted(String serialized, XmlTree.Element fresh, Map<String, String> target,
            String indent, String unit, String lineEnd) {
        String element = serialized.substring(fresh.start, fresh.end);
        int nameEnd = 1 + fresh.rawName.length();
        String startTag = serialized.substring(fresh.start, fresh.startTagEnd);
        String withoutDeclarations = startTag.replaceAll("\\s+xmlns(:[\\w.-]+)?\\s*=\\s*(\"[^\"]*\"|'[^']*')", "");
        StringBuilder declarations = new StringBuilder();
        for (Map.Entry<String, String> binding : new LinkedHashMap<>(fresh.scope).entrySet()) {
            String prefix = binding.getKey();
            if (prefix.equals("xml") || binding.getValue().equals(target.get(prefix)) || !uses(element, prefix)) {
                continue;
            }
            declarations.append(' ').append(prefix.isEmpty() ? "xmlns" : "xmlns:" + prefix).append("=\"")
                    .append(binding.getValue().replace("&", "&amp;").replace("\"", "&quot;")).append('"');
        }
        String rebuilt = withoutDeclarations.substring(0, nameEnd) + declarations
                + withoutDeclarations.substring(nameEnd) + element.substring(startTag.length());
        return reindented(rebuilt, serialized, fresh, indent, unit, columnOf(serialized, fresh.start), lineEnd);
    }

    /** Whether {@code element} uses {@code prefix}: in a name, or in a QName written as a value. */
    private static boolean uses(String element, String prefix) {
        if (prefix.isEmpty()) {
            return true; // an unprefixed name is everywhere; keep the default where it differs
        }
        return Pattern.compile("(?<![\\w.-])" + Pattern.quote(prefix) + ":[A-Za-z_]").matcher(element).find();
    }

    /**
     * Shift every line of {@code element} after its first from where prism put it to where the file has it. A line
     * that starts inside the text of a value is part of the value and stays as it is.
     */
    private static String reindented(String element, String serialized, XmlTree.Element fresh, String indent,
            String unit, int column, String lineEnd) {
        List<int[]> values = new ArrayList<>();
        collectValues(fresh, values);
        int shift = element.length() - (fresh.end - fresh.start); // the declarations added to the start tag
        StringBuilder out = new StringBuilder();
        String[] lines = element.split("\n", -1);
        int offset = fresh.start - shift;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (i > 0) {
                out.append(lineEnd);
                int at = offset;
                boolean inValue = false;
                for (int[] range : values) {
                    if (at > range[0] && at < range[1]) {
                        inValue = true;
                        break;
                    }
                }
                if (!inValue) {
                    int strip = 0;
                    while (strip < column && strip < line.length() && line.charAt(strip) == ' ') {
                        strip++;
                    }
                    line = line.substring(strip);
                    int nested = 0;
                    while (nested < line.length() && line.charAt(nested) == ' ') {
                        nested++;
                    }
                    line = indent + unit.repeat(nested / PRISM_INDENT) + line.substring(nested - nested % PRISM_INDENT);
                }
            }
            out.append(line);
            offset += lines[i].length() + 1;
        }
        return out.toString();
    }

    /** The content ranges of the elements under {@code element} that hold text only. */
    private static void collectValues(XmlTree.Element element, List<int[]> ranges) {
        if (element.children.isEmpty()) {
            if (!element.selfClosing) {
                ranges.add(new int[] {element.startTagEnd, element.contentEnd});
            }
            return;
        }
        for (XmlTree.Element child : element.children) {
            collectValues(child, ranges);
        }
    }

    /** The whitespace before {@code at} on its line, or nothing when something else stands there. */
    private static String indentOf(String text, int at) {
        int lineStart = text.lastIndexOf('\n', at - 1) + 1;
        String before = text.substring(lineStart, at);
        return before.isBlank() ? before.replace("\uFEFF", "") : "";
    }

    private static int columnOf(String text, int at) {
        return at - (text.lastIndexOf('\n', at - 1) + 1);
    }

    /** The edited text must read back as {@code expected}, or it is not written. */
    private void verify(String edited, PrismObject<? extends Objectable> expected) throws Refused {
        PrismObject<? extends Objectable> reread;
        try {
            reread = prismContext.parseObject(edited.startsWith("\uFEFF") ? edited.substring(1) : edited);
        } catch (Exception e) {
            throw new Refused("the edited file would not parse (" + e.getMessage() + ")");
        }
        if (!reread.equals(expected, EquivalenceStrategy.REAL_VALUE)) {
            throw new Refused("the edited file would not read back as the server's values");
        }
    }
}
