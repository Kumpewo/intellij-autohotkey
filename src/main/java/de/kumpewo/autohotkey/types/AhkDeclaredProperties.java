package de.kumpewo.autohotkey.types;

import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.psi.PsiComment;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import com.intellij.psi.util.PsiModificationTracker;
import com.intellij.psi.util.PsiTreeUtil;
import de.kumpewo.autohotkey.highlighting.AhkNames;
import de.kumpewo.autohotkey.include.AhkInclude;
import de.kumpewo.autohotkey.psi.AhkTypes;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Members that a script adds at run time ({@code Error.Prototype.DefineProp("ToString", {call: ...})}), declared with
 * the comment pragma {@code ;@declare-own-property [static] Class.Name[(parameters) | [parameters]] [as Type]}, one per
 * line. The pragma is a definition without code: the plugin never looks at the {@code DefineProp} call.
 * <ul>
 *   <li>{@code Class.Name(...)} declares a method (the parameters as in a function definition, for the parameter
 *       info), {@code Class.Name[...]} a property with parameters, {@code Class.Name} a property or value;</li>
 *   <li>{@code static} declares a member of the class object ({@code Error.DefineProp(...)}), otherwise it is one of
 *       the instances ({@code Error.Prototype.DefineProp(...)});</li>
 *   <li>{@code as Type} (only for properties) declares the type of the value, as
 *       {@code ;@declare-type Class.member};</li>
 *   <li>the class is a built-in or an own class (also nested); the member also applies to derived classes;</li>
 *   <li>a doc comment directly before the pragma documents the member ({@link
 *       de.kumpewo.autohotkey.documentation.AhkDocComment}).</li>
 * </ul>
 * A declared property is visible like a definition: in its file and in every file that includes it, also indirectly
 * ({@link AhkInclude#visibleFiles}).
 */
public final class AhkDeclaredProperties {

    public static final String MARKER = ";@declare-own-property";

    // Messages in AhkBundle (types.*); constants = keys
    private static final String PROPERTY_EXPECTED = "types.property.expected";
    private static final String ONE_PROPERTY = "types.property.one";
    private static final String PAREN_EXPECTED = "types.property.paren";
    private static final String BRACKET_EXPECTED = "types.property.bracket";
    private static final String METHOD_TYPE = "types.property.method.type";
    private static final String UNKNOWN_CLASS = "types.unknown.class";
    private static final String CLASS_EXPECTED = "types.class.expected";
    private static final String AS_EXPECTED = "types.as.expected";

    /** {@code [static] Class.Name}: group 1 = static, group 2 = class (also nested), group 3 = name. */
    private static final Pattern HEAD = Pattern.compile(
            "\\G\\s*(?:(static)\\s+)?([\\p{L}\\p{N}_]+(?:\\.[\\p{L}\\p{N}_]+)*)\\.([\\p{L}\\p{N}_]+)",
            Pattern.CASE_INSENSITIVE);
    /** {@code as Type} after the name: group 1 = the word after {@code as} (may be missing). */
    private static final Pattern AS = Pattern.compile("\\G\\s+as(?:\\s+(\\S+))?(?=\\s|$)", Pattern.CASE_INSENSITIVE);
    /** Name of a parameter: optional {@code &}, the name. */
    private static final Pattern PARAMETER_NAME = Pattern.compile("^&?([\\p{L}\\p{N}_]+)");
    /** A class name: names separated by dots. */
    private static final Pattern CLASS_NAME = Pattern.compile("[\\p{L}\\p{N}_]+(\\.[\\p{L}\\p{N}_]+)*");

    /** Method ({@code Name(...)}) or property ({@code Name}, {@code Name[...]}). */
    public enum Kind {METHOD, PROPERTY}

    /**
     * One declared member. {@code nameRange} is absolute in the file; {@code owner} and {@code type} are the class
     * names in the spelling of the class if it is known in the declaring file, otherwise as written (in a
     * {@code pragmas.ahk} the own classes come from the including files). {@code parameters} = the text between the
     * brackets, {@code null} without brackets.
     */
    public record Property(@NotNull PsiComment comment, @NotNull TextRange nameRange, @NotNull String owner,
                           @NotNull String name, boolean statics, @NotNull Kind kind, @Nullable String parameters,
                           @Nullable String type) {

        /** {@code Name[...]}: a property with parameters. */
        public boolean indexed() {
            return kind == Kind.PROPERTY && parameters != null;
        }

        /** The parameters as written, split at the commas between them (empty without parameters). */
        public @NotNull List<String> parameterTexts() {
            return parameters == null ? List.of() : splitParameters(parameters);
        }

        /** The names of the parameters (without {@code &}, {@code *}, {@code ?} and default value). */
        public @NotNull List<String> parameterNames() {
            List<String> result = new ArrayList<>();
            for (String text : parameterTexts()) {
                Matcher m = PARAMETER_NAME.matcher(text);
                if (m.find()) result.add(m.group(1));
            }
            return result;
        }

        /** The brackets with the parameters as written ({@code (a, b := 1)}, {@code [index]}), or "" without. */
        public @NotNull String bracketText() {
            if (parameters == null) return "";
            String inner = String.join(", ", parameterTexts());
            return kind == Kind.METHOD ? "(" + inner + ")" : "[" + inner + "]";
        }
    }

    /** Result of parsing one comment: the property (null if faulty), the problems, ranges of the class names. */
    private record Parsed(@Nullable Property property, @NotNull List<AhkTypeDeclarations.Problem> problems,
                          @NotNull List<TextRange> classRanges) {
    }

    private AhkDeclaredProperties() {
    }

    /** Is the element a line comment with the marker {@code ;@declare-own-property}? */
    public static boolean isMarker(@Nullable PsiElement element) {
        if (!(element instanceof PsiComment) || element.getNode().getElementType() != AhkTypes.LINE_COMMENT) {
            return false;
        }
        return markerEnd(element.getText()) > 0;
    }

    /** The correct declaration of this comment, or {@code null} (no such pragma, or faulty). */
    public static @Nullable Property of(@Nullable PsiElement comment) {
        if (!isMarker(comment)) return null;
        for (Property property : inFile(comment.getContainingFile())) {
            if (property.comment() == comment) return property;
        }
        return null;
    }

    /** The problems of the pragma in this comment (empty if it is another comment or correct). */
    public static @NotNull List<AhkTypeDeclarations.Problem> problems(@NotNull PsiComment comment) {
        return isMarker(comment) ? parse(comment).problems() : List.of();
    }

    /**
     * Absolute ranges of the class names in the pragma (the class before the name, the type after {@code as}),
     * if they have the form of a class name; empty for other comments.
     */
    public static @NotNull List<TextRange> classNameRanges(@NotNull PsiComment comment) {
        return isMarker(comment) ? parse(comment).classRanges() : List.of();
    }

    /** The correct declarations of the file in the order of the text (cached until the next PSI change). */
    public static @NotNull List<Property> inFile(@Nullable PsiFile file) {
        if (file == null) return List.of();
        return CachedValuesManager.getCachedValue(file, () -> {
            List<Property> result = new ArrayList<>();
            for (PsiComment comment : PsiTreeUtil.findChildrenOfType(file, PsiComment.class)) {
                if (!isMarker(comment)) continue;
                Property property = parse(comment).property();
                if (property != null) result.add(property);
            }
            // own classes can come from #Include files: recompute on every PSI change
            return CachedValueProvider.Result.create(List.copyOf(result),
                    PsiModificationTracker.getInstance(file.getProject()));
        });
    }

    /** The declarations visible in the file: its own, then those of the files it includes, also indirectly. */
    public static @NotNull List<Property> visible(@NotNull PsiFile file) {
        List<Property> result = new ArrayList<>(inFile(file));
        for (PsiFile included : AhkInclude.visibleFiles(file)) result.addAll(inFile(included));
        return result;
    }

    /**
     * The declarations visible in the file for the member of this class (not its base classes), instance or static
     * ({@code statics}); {@code name} null = all members. Class and name are compared ignoring case.
     */
    public static @NotNull List<Property> find(@NotNull PsiFile file, @NotNull String owner, @Nullable String name,
                                               boolean statics) {
        List<Property> result = new ArrayList<>();
        for (Property property : visible(file)) {
            if (property.statics() == statics && property.owner().equalsIgnoreCase(owner)
                    && (name == null || property.name().equalsIgnoreCase(name))) {
                result.add(property);
            }
        }
        return result;
    }

    /** End of the marker (including leading whitespace) in the comment text, 0 = not this pragma. */
    private static int markerEnd(String text) {
        int start = 0;
        while (start < text.length() && Character.isWhitespace(text.charAt(start))) start++;
        int end = start + MARKER.length();
        if (!StringUtil.startsWithIgnoreCase(text.substring(start), MARKER)) return 0;
        return end == text.length() || Character.isWhitespace(text.charAt(end)) ? end : 0;
    }

    /** Parses the pragma of one comment (see the class comment). */
    private static Parsed parse(PsiComment comment) {
        String text = comment.getText();
        int offset = comment.getTextRange().getStartOffset();
        PsiFile file = comment.getContainingFile();
        boolean pragmaFile = AhkTypeDeclarations.isPragmaFile(file);
        List<AhkTypeDeclarations.Problem> problems = new ArrayList<>();
        List<TextRange> classRanges = new ArrayList<>();
        int bodyStart = markerEnd(text);
        Matcher head = HEAD.matcher(text);
        if (!head.find(bodyStart)) {
            problems.add(problem(TextRange.from(0, text.length()), offset, PROPERTY_EXPECTED));
            return new Parsed(null, problems, classRanges);
        }
        TextRange ownerRange = new TextRange(head.start(2), head.end(2));
        classRanges.add(ownerRange.shiftRight(offset));
        String owner = resolve(file, head.group(2));
        boolean ok = true;
        if (owner == null) {
            if (pragmaFile) {
                owner = head.group(2);
            } else {
                problems.add(problem(ownerRange, offset, UNKNOWN_CLASS));
                ok = false;
            }
        }
        int pos = head.end();
        Kind kind = Kind.PROPERTY;
        String parameters = null;
        if (pos < text.length() && (text.charAt(pos) == '(' || text.charAt(pos) == '[')) {
            char close = text.charAt(pos) == '(' ? ')' : ']';
            int end = closing(text, pos);
            if (end < 0) {
                problems.add(problem(TextRange.from(pos, 1), offset, close == ')' ? PAREN_EXPECTED : BRACKET_EXPECTED));
                return new Parsed(null, problems, classRanges);
            }
            kind = close == ')' ? Kind.METHOD : Kind.PROPERTY;
            parameters = text.substring(pos + 1, end);
            pos = end + 1;
        }
        String type = null;
        Matcher as = AS.matcher(text);
        if (as.find(pos)) {
            int asStart = as.start();
            while (Character.isWhitespace(text.charAt(asStart))) asStart++;
            if (as.group(1) == null) {
                problems.add(problem(new TextRange(asStart, as.end()), offset, CLASS_EXPECTED));
                return new Parsed(null, problems, classRanges);
            }
            TextRange typeRange = new TextRange(as.start(1), as.end(1));
            if (CLASS_NAME.matcher(as.group(1)).matches()) classRanges.add(typeRange.shiftRight(offset));
            if (kind == Kind.METHOD) {
                problems.add(problem(new TextRange(asStart, as.end()), offset, METHOD_TYPE));
                ok = false;
            }
            type = resolve(file, as.group(1));
            if (type == null) {
                if (pragmaFile && CLASS_NAME.matcher(as.group(1)).matches()) {
                    type = as.group(1);
                } else {
                    problems.add(problem(typeRange, offset, UNKNOWN_CLASS));
                    ok = false;
                }
            }
            pos = as.end();
        }
        String rest = text.substring(pos);
        if (!rest.isBlank()) {
            int start = pos;
            while (Character.isWhitespace(text.charAt(start))) start++;
            int end = start;
            while (end < text.length() && !Character.isWhitespace(text.charAt(end))) end++;
            String key = text.charAt(start) == ',' ? ONE_PROPERTY : AS_EXPECTED;
            problems.add(problem(new TextRange(start, end), offset, key));
            ok = false;
        }
        if (!ok) return new Parsed(null, problems, classRanges);
        TextRange nameRange = new TextRange(head.start(3), head.end(3)).shiftRight(offset);
        Property property = new Property(comment, nameRange, owner, head.group(3), head.group(1) != null, kind,
                parameters, type);
        return new Parsed(property, problems, classRanges);
    }

    /** Problem with a range relative to the comment. */
    private static AhkTypeDeclarations.Problem problem(TextRange range, int offset, String key) {
        return new AhkTypeDeclarations.Problem(range.shiftRight(offset), key);
    }

    /** The class name in the spelling of the class (built-in or own, seen from the file), or {@code null}. */
    private static @Nullable String resolve(PsiFile file, String name) {
        AhkNames.BuiltinClass builtin = AhkNames.of(file).builtinClass(name);
        if (builtin != null) return builtin.name();
        var own = AhkTypeDeclarations.ownClass(file, name);
        return own == null ? null : AhkTypeDeclarations.qualifiedName(own);
    }

    /**
     * Position of the bracket that closes the one at {@code open} ({@code (} or {@code [}), or -1; brackets inside
     * quoted strings ({@code "..."}, {@code '...'}) and nested brackets are skipped.
     */
    private static int closing(String text, int open) {
        int depth = 0;
        char quote = 0;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if (c == ')' || c == ']' || c == '}') {
                depth--;
                if (depth == 0) return text.charAt(open) == '(' ? c == ')' ? i : -1 : c == ']' ? i : -1;
            }
        }
        return -1;
    }

    /** Splits a parameter text at the commas outside of strings and brackets; each part trimmed, empty ones dropped. */
    private static List<String> splitParameters(String text) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        char quote = 0;
        for (char c : text.toCharArray()) {
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '(' || c == '[' || c == '{') {
                depth++;
            } else if (c == ')' || c == ']' || c == '}') {
                depth--;
            } else if (c == ',' && depth == 0) {
                addParameter(result, current);
                continue;
            }
            current.append(c);
        }
        addParameter(result, current);
        return result;
    }

    /** Adds the trimmed parameter (with single spaces) if it is not empty and clears the buffer. */
    private static void addParameter(List<String> result, StringBuilder current) {
        String parameter = current.toString().strip().replaceAll("\\s+", " ");
        if (!parameter.isEmpty()) result.add(parameter);
        current.setLength(0);
    }
}
