/*
 * Copyright (c) 2026 IS4IT
 *
 * SPDX-License-Identifier: EUPL-1.2
 */
package de.is4it.midpoint.diff;

import com.evolveum.midpoint.prism.Objectable;
import com.evolveum.midpoint.prism.PrismContext;
import com.evolveum.midpoint.prism.PrismObject;
import com.evolveum.midpoint.prism.PrismObjectDefinition;
import com.evolveum.midpoint.prism.equivalence.EquivalenceStrategy;
import com.evolveum.midpoint.util.exception.SchemaException;

/**
 * Writes what {@code pull --import} brings in as the text of a new file: prism's own serialization, tidied as
 * midgie tidies every body it sends ({@link XmlPretty}), with {@code \n} line endings and a trailing newline,
 * under a fixed comment. The comment does not carry {@link PlanStore#GENERATED_MARKER}: discovery skips files
 * with that marker, and an imported file is a tree file like any other.
 *
 * <p>Items keep the schema's order and list entries the server's, which is what prism serializes in. A text that
 * does not read back as the object it was written from is refused rather than written, so that no value is
 * lost on the way into the tree.
 */
final class ImportWriter {

    /** No double hyphen in it: that would end the comment as far as an XML parser is concerned. */
    static final String HEADER = "<!-- Imported from the server by 'midgie pull': what no other file of the tree "
            + "declared of this object.\n     Yours from here on: edit it, move it, split it. pull keeps what it "
            + "declares in line with the server. -->\n";

    private final PrismContext prismContext;

    ImportWriter(PrismContext prismContext) {
        this.prismContext = prismContext;
    }

    /**
     * The file text for {@code object}.
     *
     * @throws SchemaException when prism cannot serialize it, or the text does not read back as the same object
     */
    String text(PrismObject<? extends Objectable> object) throws SchemaException {
        // An object read from a search result is named after the list's entries, which prism writes as a
        // placeholder element with an xsi:type; a tree file wants the object's own element.
        PrismObjectDefinition<?> definition = (object.getCompileTimeClass() != null)
                ? prismContext.getSchemaRegistry().findObjectDefinitionByCompileTimeClass(
                        object.getCompileTimeClass().asSubclass(Objectable.class))
                : null;
        if (definition != null) {
            object.setElementName(definition.getItemName());
        }
        String xml = XmlPretty.tidyRoot(prismContext.xmlSerializer().serialize(object));
        String text = HEADER + normalized(xml);
        PrismObject<? extends Objectable> reread = prismContext.parseObject(text);
        if (!reread.equals(object, EquivalenceStrategy.REAL_VALUE)) {
            throw new SchemaException("what the server holds of " + object.getOid() + " does not read back as "
                    + "written; it is not written, so that no value is lost");
        }
        return text;
    }

    /**
     * {@code \n} line endings and exactly one newline at the end. Trailing blanks inside the text stay: they may
     * belong to a value, such as a script.
     */
    static String normalized(String xml) {
        String text = xml.replace("\r\n", "\n").replace('\r', '\n');
        int end = text.length();
        while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end) + "\n";
    }
}
