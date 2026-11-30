package de.kumpewo.autohotkey.documentation;

import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import com.intellij.psi.util.PsiModificationTracker;
import com.intellij.psi.util.PsiTreeUtil;
import de.kumpewo.autohotkey.navigation.AhkFieldTarget;
import de.kumpewo.autohotkey.psi.AhkClass;
import de.kumpewo.autohotkey.psi.AhkClassProperty;
import de.kumpewo.autohotkey.psi.AhkFunc;
import de.kumpewo.autohotkey.psi.AhkParameter;
import de.kumpewo.autohotkey.psi.AhkTypes;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Doc comment of a function, method, class, property or field: a block comment {@code /** ... *}{@code /} directly
 * before the definition (for a field before its statement in the class body) (only whitespace and at most one line break in between). The leading {@code *} of each line is removed;
 * the text before the first tag is the description (Markdown). Tags at the start of a line:
 * {@code @param [{Type|Type}] name text}, {@code @returns [{Type}] text} (also {@code @return}), {@code @throws text},
 * {@code @example} (code, the following lines as written), {@code @see name|url [text]}, {@code @deprecated [text]}.
 * Tolerated JSDoc tags ({@link #TOLERATED_TAGS}, e.g. {@code @author text}) are kept with their text for the quick
 * documentation. Any other tag at the start of a line is unknown: it stays normal text of the description and is
 * reported by the inspection "Unknown doc comment tag" (probably a typo).
 * A tag continues on the following lines up to the next tag; other words with {@code @} are normal text.
 */
public final class AhkDocComment {

    /** A type in {@code {...}} with its absolute range in the file (for the warning "Unknown class."). */
    public record Type(@NotNull String name, @NotNull TextRange range) {
    }

    /** {@code @param}: name (without {@code &}, {@code *}, {@code ?}), types, description and range of the name. */
    public record Param(@NotNull String name, @NotNull List<Type> types, @NotNull String text,
                        @NotNull TextRange nameRange) {
    }

    /** {@code @returns}: types and description. */
    public record Returns(@NotNull List<Type> types, @NotNull String text) {
    }

    /** The tags with a meaning, in the order of the completion (aliases: {@code @return}, {@code @throw}). */
    public static final List<String> TAGS = List.of("param", "returns", "throws", "example", "see", "deprecated");

    /** JSDoc tags that are accepted and shown in the quick documentation, but not offered by the completion. */
    public static final List<String> TOLERATED_TAGS = List.of("author", "since", "version", "todo", "license",
            "copyright");

    /** A tolerated tag ({@link #TOLERATED_TAGS}) with its text; {@code tag} in lower case. */
    public record Other(@NotNull String tag, @NotNull String text) {
    }

    /** An unknown tag: name as written (without {@code @}) and the absolute range of {@code @name}. */
    public record UnknownTag(@NotNull String name, @NotNull TextRange range) {
    }

    private static final Pattern TAG = Pattern.compile("^@([A-Za-z]+)(?=\\s|$)");
    private static final Pattern TYPES = Pattern.compile("^\\s*\\{([^}]*)}");
    private static final Pattern PARAM_NAME = Pattern.compile("^\\s*[&]?([A-Za-z0-9_\\x{80}-\\x{FFFF}]+)[*?]?");

    private final String description;
    private final List<Param> params;
    private final @Nullable Returns returns;
    private final List<String> throwsList;
    private final List<String> examples;
    private final List<String> sees;
    private final @Nullable String deprecated;
    private final List<Other> others;
    private final List<UnknownTag> unknownTags;

    private AhkDocComment(String description, List<Param> params, @Nullable Returns returns, List<String> throwsList,
                          List<String> examples, List<String> sees, @Nullable String deprecated, List<Other> others,
                          List<UnknownTag> unknownTags) {
        this.description = description;
        this.params = params;
        this.returns = returns;
        this.throwsList = throwsList;
        this.examples = examples;
        this.sees = sees;
        this.deprecated = deprecated;
        this.others = others;
        this.unknownTags = unknownTags;
    }

    /** Description before the first tag (Markdown), may be empty. */
    public @NotNull String description() {
        return description;
    }

    /** The {@code @param} tags in their order. */
    public @NotNull List<Param> params() {
        return params;
    }

    /** {@code @param} for this name (case-insensitive), or {@code null}. */
    public @Nullable Param param(@NotNull String name) {
        for (Param param : params) {
            if (param.name().equalsIgnoreCase(name)) return param;
        }
        return null;
    }

    /** {@code @returns}, or {@code null}. */
    public @Nullable Returns returns() {
        return returns;
    }

    /** Texts of the {@code @throws} tags. */
    public @NotNull List<String> throwsList() {
        return throwsList;
    }

    /** Code of the {@code @example} tags. */
    public @NotNull List<String> examples() {
        return examples;
    }

    /** Texts of the {@code @see} tags. */
    public @NotNull List<String> sees() {
        return sees;
    }

    /** Text of {@code @deprecated} ("" without text), {@code null} if not deprecated. */
    public @Nullable String deprecated() {
        return deprecated;
    }

    /** The tolerated tags ({@code @author} ...) in their order. */
    public @NotNull List<Other> others() {
        return others;
    }

    /** The unknown tags in their order. */
    public @NotNull List<UnknownTag> unknownTags() {
        return unknownTags;
    }

    /** Is the tag (without {@code @}, any case) one with a meaning, including {@code @return} and {@code @throw}? */
    public static boolean isKnownTag(@NotNull String tag) {
        String lower = tag.toLowerCase(Locale.ROOT);
        return TAGS.contains(lower) || lower.equals("return") || lower.equals("throw");
    }

    /** Is the tag (without {@code @}, any case) a tolerated JSDoc tag? */
    public static boolean isToleratedTag(@NotNull String tag) {
        return TOLERATED_TAGS.contains(tag.toLowerCase(Locale.ROOT));
    }

    /**
     * Doc comment of a function, method, class, property ({@link AhkClassProperty}), field ({@link AhkFieldTarget}) or
     * member declared with {@code ;@declare-own-property} (cached until the next PSI change), {@code null} = none.
     */
    public static @Nullable AhkDocComment of(@Nullable PsiElement definition) {
        PsiElement documented = documented(definition);
        if (documented == null) return null;
        return CachedValuesManager.getCachedValue(documented, () -> CachedValueProvider.Result.create(
                Optional.ofNullable(parse(documented)), PsiModificationTracker.getInstance(documented.getProject())))
                .orElse(null);
    }

    /**
     * The element the doc comment stands directly before: the definition itself, for a field the statement in the
     * class body that declares it ({@code /** ... *}{@code /} before {@code a := 1, b := 2} documents both names), for
     * a member declared with {@code ;@declare-own-property} the pragma comment; {@code null} for other elements.
     */
    private static @Nullable PsiElement documented(@Nullable PsiElement definition) {
        if (definition instanceof AhkFunc || definition instanceof AhkClass || definition instanceof AhkClassProperty) {
            return definition;
        }
        if (definition instanceof de.kumpewo.autohotkey.navigation.AhkDeclaredPropertyTarget declared) {
            return declared.property().comment();
        }
        if (!(definition instanceof AhkFieldTarget target)) return null;
        PsiElement statement = target.identifier();
        while (statement.getParent() != null && statement.getParent().getNode().getElementType() != AhkTypes.BLOCK) {
            statement = statement.getParent();
        }
        return statement.getParent() == null ? null : statement;
    }

    /** Parameter names of a property with parameters ({@code Item[index]}), as written; empty without. */
    public static @NotNull List<String> parameterNames(@NotNull AhkClassProperty property) {
        List<String> result = new ArrayList<>();
        var list = property.getNode().findChildByType(AhkTypes.INDEX_PARAMETER_LIST);
        if (list == null) return result;
        for (AhkParameter parameter : PsiTreeUtil.findChildrenOfType(list.getPsi(), AhkParameter.class)) {
            var id = parameter.getNode().findChildByType(AhkTypes.IDENTIFIER);
            if (id != null) result.add(id.getText());
        }
        return result;
    }

    /**
     * Parameter names of a definition for the check and completion of {@code @param}: a function or method, a
     * property with parameters, a member declared with {@code ;@declare-own-property}; empty for others.
     */
    public static @NotNull List<String> parameterNames(@Nullable PsiElement definition) {
        if (definition instanceof AhkFunc func) return parameterNames(func);
        if (definition instanceof AhkClassProperty property) return parameterNames(property);
        if (definition instanceof de.kumpewo.autohotkey.navigation.AhkDeclaredPropertyTarget declared) {
            return declared.property().parameterNames();
        }
        return List.of();
    }

    /** Parameter names of the function (as written, without {@code &}), for the check of {@code @param}. */
    public static @NotNull List<String> parameterNames(@NotNull AhkFunc func) {
        List<String> result = new ArrayList<>();
        for (AhkParameter parameter : PsiTreeUtil.findChildrenOfType(func.getParameterList(), AhkParameter.class)) {
            var id = parameter.getNode().findChildByType(AhkTypes.IDENTIFIER);
            if (id != null) result.add(id.getText());
        }
        return result;
    }

    /**
     * The function, method, class, property or member declared with {@code ;@declare-own-property}
     * ({@link de.kumpewo.autohotkey.navigation.AhkDeclaredPropertyTarget}) documented by the comment whose last token
     * ({@code *}{@code /}) is {@code commentEnd}, or {@code null} (no definition directly after it; also for fields).
     */
    public static @Nullable PsiElement documentedDefinition(@NotNull PsiElement commentEnd) {
        PsiElement next = PsiTreeUtil.nextLeaf(commentEnd);
        while (next != null && isSpace(next)) next = PsiTreeUtil.nextLeaf(next);
        var declared = de.kumpewo.autohotkey.navigation.AhkDeclaredPropertyTarget.of(next);
        if (declared != null) {
            Source source = source(declared.property().comment());
            boolean before = source != null
                    && source.offset() + source.text().length() == commentEnd.getTextRange().getEndOffset();
            return before ? declared : null;
        }
        PsiElement definition = PsiTreeUtil.getParentOfType(next, AhkFunc.class, AhkClass.class,
                AhkClassProperty.class);
        if (definition == null || PsiTreeUtil.prevLeaf(definition) == null) return null;
        Source source = source(definition);
        return source != null && source.offset() + source.text().length() == commentEnd.getTextRange().getEndOffset()
                ? definition : null;
    }

    /** The comment tokens directly before the definition as one text with its start offset, or {@code null}. */
    private record Source(String text, int offset) {
    }

    /** Finds and parses the comment. */
    private static @Nullable AhkDocComment parse(PsiElement definition) {
        Source source = source(definition);
        return source == null ? null : parse(source.text(), source.offset());
    }

    /**
     * The block comment before the definition: skips whitespace and line breaks (at most one) backwards, and lines
     * with a pragma ({@code ;@declare-member-type ...}) in between, then collects the consecutive BLOCK_COMMENT
     * tokens (the lexer splits a block comment into several). Must start with {@code /**} and end with
     * {@code *}{@code /}. A {@code ;@declare-own-property} line in between ends the search: the doc comment before it
     * belongs to that pragma alone.
     */
    private static @Nullable Source source(PsiElement definition) {
        PsiElement leaf = PsiTreeUtil.prevLeaf(definition);
        int lineBreaks = 0;
        while (leaf != null && (isSpace(leaf) || isPragmaLine(leaf))) {
            if (de.kumpewo.autohotkey.types.AhkDeclaredProperties.isMarker(leaf)) return null;
            if (isPragmaLine(leaf)) {
                lineBreaks = 0;
            } else {
                lineBreaks += count(leaf.getText(), '\n');
                if (lineBreaks > 1) return null;
            }
            leaf = PsiTreeUtil.prevLeaf(leaf);
        }
        if (leaf == null || leaf.getNode().getElementType() != AhkTypes.BLOCK_COMMENT
                || !leaf.getText().endsWith("*/")) return null;
        PsiElement first = leaf;
        StringBuilder text = new StringBuilder(leaf.getText());
        while (!first.getText().stripLeading().startsWith("/*")) {
            PsiElement prev = PsiTreeUtil.prevLeaf(first);
            if (prev == null || prev.getNode().getElementType() != AhkTypes.BLOCK_COMMENT) return null;
            text.insert(0, prev.getText());
            first = prev;
        }
        int start = text.indexOf("/**");
        if (start < 0 || !text.substring(0, start).isBlank() || text.length() < start + 5) return null;
        return new Source(text.toString(), first.getTextRange().getStartOffset());
    }

    /**
     * A line comment with a pragma ({@code ;@...}) on a line of its own (only whitespace before it on its line; the
     * token may include that whitespace).
     */
    private static boolean isPragmaLine(PsiElement leaf) {
        if (leaf.getNode().getElementType() != AhkTypes.LINE_COMMENT || !leaf.getText().strip().startsWith(";@")) {
            return false;
        }
        PsiElement before = PsiTreeUtil.prevLeaf(leaf);
        while (before != null && before.getNode().getElementType() == com.intellij.psi.TokenType.WHITE_SPACE
                && !before.getText().contains("\n")) {
            before = PsiTreeUtil.prevLeaf(before);
        }
        return before == null || before.getNode().getElementType() == AhkTypes.CRLF || before.getText().contains("\n");
    }

    /** Whitespace or line break between the comment and the definition. */
    private static boolean isSpace(PsiElement leaf) {
        var type = leaf.getNode().getElementType();
        return type == com.intellij.psi.TokenType.WHITE_SPACE || type == AhkTypes.CRLF;
    }

    /** Number of occurrences of the character. */
    private static int count(String text, char c) {
        int n = 0;
        for (int i = 0; i < text.length(); i++) if (text.charAt(i) == c) n++;
        return n;
    }

    /** One line of the comment without the leading {@code *}: text and absolute offset of its start. */
    private record Line(String text, int offset) {
    }

    /** Parses the whole comment text ({@code /** ... *}{@code /}); {@code offset} = start in the file. */
    static @NotNull AhkDocComment parse(@NotNull String text, int offset) {
        int bodyStart = text.indexOf("/**") + 3;
        int bodyEnd = text.lastIndexOf("*/");
        if (bodyEnd < bodyStart) bodyEnd = bodyStart;
        List<Line> lines = new ArrayList<>();
        int lineStart = bodyStart;
        while (lineStart <= bodyEnd) {
            int lineEnd = text.indexOf('\n', lineStart);
            if (lineEnd < 0 || lineEnd > bodyEnd) lineEnd = bodyEnd;
            lines.add(strip(text.substring(lineStart, lineEnd), offset + lineStart));
            lineStart = lineEnd + 1;
        }
        StringBuilder description = new StringBuilder();
        List<Param> params = new ArrayList<>();
        Returns returns = null;
        List<String> throwsList = new ArrayList<>();
        List<String> examples = new ArrayList<>();
        List<String> sees = new ArrayList<>();
        String deprecated = null;
        List<Other> others = new ArrayList<>();
        List<UnknownTag> unknownTags = new ArrayList<>();
        int i = 0;
        while (i < lines.size() && tag(lines.get(i)) == null) {
            description.append(lines.get(i).text()).append('\n');
            i++;
        }
        while (i < lines.size()) {
            Line head = lines.get(i);
            String tag = tag(head);
            // "@tag" plus one separating whitespace character
            int restStart = Math.min(head.text().length(), 1 + tag.length() + 1);
            Line first = new Line(head.text().substring(restStart), head.offset() + restStart);
            List<Line> block = new ArrayList<>();
            i++;
            while (i < lines.size() && (tag(lines.get(i)) == null)) block.add(lines.get(i++));
            String more = join(block);
            switch (tag.toLowerCase(Locale.ROOT)) {
                case "param" -> {
                    Line rest = first;
                    List<Type> types = new ArrayList<>();
                    Matcher t = TYPES.matcher(rest.text());
                    if (t.find()) {
                        types = types(t.group(1), rest.offset() + t.start(1));
                        rest = new Line(rest.text().substring(t.end()), rest.offset() + t.end());
                    }
                    Matcher n = PARAM_NAME.matcher(rest.text());
                    if (!n.find()) break;
                    TextRange range = TextRange.create(rest.offset() + n.start(1), rest.offset() + n.end(1));
                    params.add(new Param(n.group(1), types, joinText(rest.text().substring(n.end()), more), range));
                }
                case "returns", "return" -> {
                    List<Type> types = new ArrayList<>();
                    String rest = first.text();
                    Matcher t = TYPES.matcher(rest);
                    if (t.find()) {
                        types = types(t.group(1), first.offset() + t.start(1));
                        rest = rest.substring(t.end());
                    }
                    returns = new Returns(types, joinText(rest, more));
                }
                case "throws", "throw" -> throwsList.add(joinText(first.text(), more));
                case "example" -> examples.add(trimBlankLines(first.text().isBlank() ? more : first.text() + "\n" + more));
                case "see" -> sees.add(joinText(first.text(), more));
                case "deprecated" -> deprecated = joinText(first.text(), more);
                default -> {
                    if (isToleratedTag(tag)) {
                        others.add(new Other(tag.toLowerCase(Locale.ROOT), joinText(first.text(), more)));
                        break;
                    }
                    // unknown tag: normal text of the description
                    unknownTags.add(new UnknownTag(tag, TextRange.from(head.offset(), 1 + tag.length())));
                    description.append(head.text()).append('\n');
                    for (Line line : block) description.append(line.text()).append('\n');
                }
            }
        }
        return new AhkDocComment(description.toString().strip(), List.copyOf(params), returns,
                List.copyOf(throwsList), List.copyOf(examples), List.copyOf(sees), deprecated, List.copyOf(others),
                List.copyOf(unknownTags));
    }

    /** Removes leading whitespace, one {@code *} and one space after it (indentation after that is kept). */
    private static Line strip(String line, int offset) {
        if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) i++;
        if (i < line.length() && line.charAt(i) == '*' && !line.startsWith("*/", i)) {
            i++;
            if (i < line.length() && line.charAt(i) == ' ') i++;
        } else if (line.isBlank()) {
            i = line.length();
        } else {
            i = 0;
            while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) i++;
        }
        return new Line(line.substring(i), offset + i);
    }

    /** The tag at the start of the line ({@code param}), or {@code null}. */
    private static @Nullable String tag(Line line) {
        Matcher m = TAG.matcher(line.text());
        return m.find() ? m.group(1) : null;
    }

    /** Types of {@code {A|B}}: names with absolute ranges, empty names left out. */
    private static List<Type> types(String text, int offset) {
        List<Type> result = new ArrayList<>();
        int pos = 0;
        for (String part : text.split("\\|", -1)) {
            String name = part.strip();
            if (!name.isEmpty()) {
                int start = offset + pos + part.indexOf(name);
                result.add(new Type(name, TextRange.create(start, start + name.length())));
            }
            pos += part.length() + 1;
        }
        return result;
    }

    /** The lines of a block as text. */
    private static String join(List<Line> lines) {
        StringBuilder result = new StringBuilder();
        for (Line line : lines) result.append(line.text()).append('\n');
        return result.toString();
    }

    /**
     * Text of a tag: the first line and the following lines, each without indentation (an indented continuation line
     * would be a code block in Markdown).
     */
    private static String joinText(String first, String more) {
        StringBuilder result = new StringBuilder(first.strip());
        for (String line : more.split("\n")) result.append('\n').append(line.strip());
        return result.toString().strip();
    }

    /** Code without empty lines at the start and end (indentation is kept). */
    private static String trimBlankLines(String code) {
        String[] lines = code.split("\n", -1);
        int from = 0;
        int to = lines.length;
        while (from < to && lines[from].isBlank()) from++;
        while (to > from && lines[to - 1].isBlank()) to--;
        return String.join("\n", java.util.Arrays.asList(lines).subList(from, to));
    }
}
