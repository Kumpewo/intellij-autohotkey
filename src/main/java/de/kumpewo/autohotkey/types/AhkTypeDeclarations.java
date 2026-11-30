package de.kumpewo.autohotkey.types;

import de.kumpewo.autohotkey.AhkBundle;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.lang.ASTNode;
import com.intellij.psi.PsiComment;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.TokenType;
import com.intellij.psi.tree.IElementType;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import com.intellij.psi.util.PsiModificationTracker;
import com.intellij.psi.util.PsiTreeUtil;
import de.kumpewo.autohotkey.highlighting.AhkNames;
import de.kumpewo.autohotkey.include.AhkInclude;
import de.kumpewo.autohotkey.psi.AhkClass;
import de.kumpewo.autohotkey.psi.AhkClassProperty;
import de.kumpewo.autohotkey.psi.AhkDefinitions;
import de.kumpewo.autohotkey.psi.AhkFunc;
import de.kumpewo.autohotkey.psi.AhkTypes;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Type declaration and private members via comment pragmas. There is no symbol table; the pragmas apply to the whole
 * file, wherever they are. Across #Include they apply only from a directly included file named {@code pragmas.ahk}
 * (one place for the pragmas of a whole project); otherwise only in their own file.
 * <ul>
 *   <li>{@code ;@declare-type Pattern as Class, ...}: pattern = name, {@code prefix*} or {@code *suffix}
 *       (wildcard = any characters, also none; prefix/suffix not empty). Class = built-in class from members.txt
 *       (also {@code Gui.Edit}) or an own class from the file or the files it includes (also
 *       nested, {@code Outer.Inner}). Built-in takes precedence (AutoHotkey does not allow an own class with the
 *       name of a built-in class).</li>
 *   <li>{@code ;@declare-auto-type ClassPattern, ...}: at most one wildcard anywhere in the class name
 *       ({@code Gui*}, {@code *Box}, {@code Gui.*Box}, {@code *} = all); every matching class K becomes {@code *K as K}, for {@code Gui.X} it becomes
 *       {@code *X as Gui.X}. Only built-in classes, not own ones.</li>
 *   <li>{@code ;@declare-private Pattern, ...}: member names (methods, properties, fields) shown in the color for
 *       private members ({@link #privacy}).</li>
 *   <li>{@code ;@declare-hidden Pattern, ...}: names of the definitions of the file (functions, classes, global
 *       variables, members) that completion leaves out in other files ({@link #isHidden}).</li>
 *   <li>{@code ;@declare-member-type Class}: type of the field or property (with or without {@code static})
 *       defined in the next code line (blank lines and comments in between are skipped) or behind which it stands
 *       ({@link #memberTargets}), as {@code ;@declare-type Owner.member as Class} for each name of that line.
 *       Exactly one class.</li>
 *   <li>{@code ;@declare-own-property}: members added at run time, see {@link AhkDeclaredProperties}; they count in
 *       {@link #members} and {@link #memberType}.</li>
 * </ul>
 * A name can belong to several classes. It is "explicit" if at least one pattern without a wildcard matches
 * exactly; only then does the declaration take precedence over a built-in name in highlighting.
 */
public final class AhkTypeDeclarations {

    public static final String DECLARE_TYPE = ";@declare-type";
    public static final String DECLARE_AUTO_TYPE = ";@declare-auto-type";
    public static final String DECLARE_PRIVATE = ";@declare-private";
    public static final String DECLARE_HIDDEN = ";@declare-hidden";
    public static final String DECLARE_MEMBER_TYPE = ";@declare-member-type";
    /** File whose pragmas also apply in the files that include it directly (one place for a whole project). */
    public static final String PRAGMA_FILE = "pragmas.ahk";

    /** How a member name is declared private: not, only through a pattern with a wildcard, or by its exact name. */
    public enum Privacy {NONE, WILDCARD, EXPLICIT}

    // Messages in AhkBundle (types.*); constants = keys
    private static final String UNKNOWN_CLASS = "types.unknown.class";
    private static final String INVALID_PATTERN = "types.invalid.pattern";
    private static final String AS_EXPECTED = "types.as.expected";
    private static final String CLASS_EXPECTED = "types.class.expected";
    private static final String COMMA_EXPECTED = "types.comma.expected";
    private static final String ONE_CLASS = "types.one.class";
    private static final String MEMBER_EXPECTED = "types.member.expected";

    /**
     * Name with at most one wildcard at the start or end (group 1/3 = wildcard, group 2 = fixed part). Name characters
     * as in AutoHotkey: letters, digits, underscore and every non-ASCII character (e.g. a prefix like "§").
     */
    private static final Pattern NAME_PATTERN = Pattern.compile("(\\*?)([A-Za-z0-9_\\x{80}-\\x{FFFF}]+)(\\*?)");
    /**
     * Class pattern: name with a dot (Gui.Edit) and at most one wildcard anywhere (Gui*, *Box, Gui.*Box, "*" alone).
     * With a wildcard: group 1 = part before, group 2 = part after (each may be empty); without: group 3 = name.
     */
    private static final Pattern CLASS_PATTERN =
            Pattern.compile("([\\p{L}\\p{N}_.]*)\\*([\\p{L}\\p{N}_.]*)|([\\p{L}\\p{N}_.]+)");
    private static final Pattern WORD = Pattern.compile("\\S+");
    /** Class before the member name in {@code Class.member} ({@code Gui.Edit}, {@code Outer.Inner}), no wildcard. */
    private static final Pattern MEMBER_OWNER = Pattern.compile("[\\p{L}\\p{N}_]+(\\.[\\p{L}\\p{N}_]+)*");

    /** Kind of a pattern: exact name, prefix* or *suffix. */
    private enum Kind {EXACT, PREFIX, SUFFIX}

    /**
     * A pattern with its class; {@code text} in lower case, without the wildcard. {@code className} null = a pattern of
     * {@code ;@declare-private}, or with {@code hidden} of {@code ;@declare-hidden}. {@code owner} set = declaration of
     * the member {@code text} of this class ({@code Owner.member as Class}, spelling as resolved in the declaring
     * file), null = declaration of a name.
     */
    private record Entry(Kind kind, String text, @Nullable String className, @Nullable String owner, boolean hidden) {
        /** Entry for a name (not a member). */
        Entry(Kind kind, String text, @Nullable String className) {
            this(kind, text, className, null, false);
        }

        /** Entry of a type declaration or of {@code ;@declare-private}, not hidden. */
        Entry(Kind kind, String text, @Nullable String className, @Nullable String owner) {
            this(kind, text, className, owner, false);
        }

        /** Does the pattern match the (lower-case) name? */
        boolean matches(String lowerName) {
            return switch (kind) {
                case EXACT -> lowerName.equals(text);
                case PREFIX -> lowerName.startsWith(text);
                case SUFFIX -> lowerName.endsWith(text);
            };
        }
    }

    /** Error in a pragma, range absolute in the file. */
    public record Problem(@NotNull TextRange range, @NotNull String key) {
        /** Text of the message (English, AhkBundle). */
        public @NotNull String message() {
            return AhkBundle.message(key);
        }
    }

    /**
     * Declared classes of a name (spelling from members.txt or the definition, nested with a dot; without
     * duplicates) and whether it is declared explicitly. {@code classObject}: the expression is the class itself
     * ({@code Box} in {@code Box.count}, {@code this} in a static method), not an instance of it; then its static
     * members count. {@code home}: file in which the class names are resolved (a class of a v2.1 module that is not
     * visible from the file of use), null = the file of use ({@link #fileFor}).
     */
    public record Declared(@NotNull List<String> classes, boolean explicit, boolean classObject,
                           @Nullable PsiFile home) {
        /** Declared instance type, class names resolved in the file of use. */
        public Declared(@NotNull List<String> classes, boolean explicit) {
            this(classes, explicit, false, null);
        }

        /** The file in which the class names are resolved: {@link #home} or else the file of use. */
        public @NotNull PsiFile fileFor(@NotNull PsiFile file) {
            return home != null && home.isValid() ? home : file;
        }
    }

    /**
     * Result of parsing one comment. {@code memberClass} = the class of a correct {@code ;@declare-member-type}
     * (spelling as resolved), whose entries need the PSI ({@link #memberTargets}); null otherwise.
     */
    private record Parsed(List<Entry> entries, List<Problem> problems, @Nullable String memberClass) {
        /** Result of a pragma other than {@code ;@declare-member-type}. */
        Parsed(List<Entry> entries, List<Problem> problems) {
            this(entries, problems, null);
        }
    }

    /** A member named by {@code ;@declare-member-type}: the class that defines it and its name as written. */
    public record MemberTarget(@NotNull AhkClass owner, @NotNull String name) {
    }

    /**
     * One level of the class hierarchy: exactly one of {@code own} (own class) and {@code builtin} is set.
     * {@code name} = name with the outer classes ({@code Outer.Inner}, {@code Gui.Edit}).
     */
    public record Level(@NotNull String name, @Nullable AhkClass own, @Nullable AhkNames.BuiltinClass builtin) {
    }

    private AhkTypeDeclarations() {
    }

    /**
     * Declaration of the name at this place: the pragmas of the file ({@link #lookup(PsiFile, String)}) plus the
     * types of {@code @param {Type} name} in the doc comment of the enclosing function (the innermost function
     * that has a parameter with this name decides, only within it). A type from a doc comment counts as explicit.
     */
    public static @Nullable Declared lookup(@NotNull PsiElement context, @NotNull String name) {
        PsiFile file = context.getContainingFile();
        Declared fromFile = file == null ? null : lookup(file, name);
        List<String> fromDoc = file == null ? List.of() : parameterTypes(context, name, file);
        if (fromDoc.isEmpty()) return fromFile;
        Set<String> classes = new LinkedHashSet<>(fromDoc);
        if (fromFile != null) classes.addAll(fromFile.classes());
        return new Declared(List.copyOf(classes), true);
    }

    /**
     * Classes of {@code @param {A|B} name} of the innermost enclosing function with a parameter of this name (spelling
     * as resolved; unknown classes are left out); empty if that function has no such tag.
     */
    private static List<String> parameterTypes(PsiElement context, String name, PsiFile file) {
        for (AhkFunc func = PsiTreeUtil.getParentOfType(context, AhkFunc.class); func != null;
             func = PsiTreeUtil.getParentOfType(func, AhkFunc.class)) {
            boolean isParameter = de.kumpewo.autohotkey.documentation.AhkDocComment.parameterNames(func).stream()
                    .anyMatch(name::equalsIgnoreCase);
            if (!isParameter) continue;
            var doc = de.kumpewo.autohotkey.documentation.AhkDocComment.of(func);
            var param = doc == null ? null : doc.param(name);
            if (param == null) return List.of();
            List<String> result = new ArrayList<>();
            for (var type : param.types()) {
                Level level = resolve(file, type.name());
                if (level != null) result.add(level.name());
            }
            return result;
        }
        return List.of();
    }

    /** Is the class name known (built-in or own class of the file and the files it includes)? */
    public static boolean isKnownClass(@NotNull PsiFile file, @NotNull String name) {
        return resolve(file, name) != null;
    }

    /** Declaration of the name in its file, null = not declared. Case-insensitive. */
    public static @Nullable Declared lookup(@NotNull PsiFile file, @NotNull String name) {
        List<Entry> entries = entries(file);
        if (entries.isEmpty()) return null;
        String lower = name.toLowerCase(Locale.ROOT);
        Set<String> classes = new LinkedHashSet<>();
        boolean explicit = false;
        for (Entry entry : entries) {
            if (entry.className() == null || entry.owner() != null || !entry.matches(lower)) continue;
            classes.add(entry.className());
            explicit |= entry.kind() == Kind.EXACT;
        }
        return classes.isEmpty() ? null : new Declared(List.copyOf(classes), explicit);
    }

    /**
     * Declared classes of an expression left of a dot, null = unknown:
     * <ul>
     *   <li>a name: {@link #lookup(PsiElement, String)};</li>
     *   <li>otherwise a name that is a class (own, also from a v2.1 module, or built-in) and no local variable: the
     *       class object ({@link Declared#classObject});</li>
     *   <li>{@code this} in an instance method, property or field initializer of a class: that class; in a static
     *       one: the class object;</li>
     *   <li>{@code a.b}: for a class object the nested class {@code b} (also of a base class), otherwise the classes
     *       declared for the member {@code b} of the classes of {@code a} ({@link #memberType}), step by step along
     *       the chain ({@code myGui.log.view}); {@code Module.Class} in v2.1 gives the class object.</li>
     * </ul>
     */
    public static @Nullable Declared typeOf(@Nullable PsiElement expr) {
        if (expr == null) return null;
        IElementType type = expr.getNode().getElementType();
        if (type == AhkTypes.REF_EXPR) {
            Declared declared = lookup(expr, expr.getText());
            return declared != null ? declared : classObject(expr);
        }
        if (type == AhkTypes.LITERAL_EXPR && expr.getText().equalsIgnoreCase("this")) {
            AhkClass cls = thisClass(expr);
            if (cls != null) return new Declared(List.of(qualifiedName(cls)), true);
            AhkClass owner = thisClass(expr, true);
            return owner == null ? null : new Declared(List.of(qualifiedName(owner)), true, true, null);
        }
        if (type != AhkTypes.MEMBER_EXPR) return null;
        ASTNode name = expr.getNode().getLastChildNode();
        ASTNode dot = name == null ? null : name.getTreePrev();
        // only a plain name after the dot (not obj.%x%, obj.1, obj.a%b%)
        if (dot == null || dot.getElementType() != AhkTypes.DOT || name.getFirstChildNode() != null
                || name.getElementType() == AhkTypes.NUMBER) {
            return null;
        }
        PsiFile file = expr.getContainingFile();
        if (file == null) return null;
        Declared receiver = typeOf(expr.getFirstChild());
        if (receiver == null) return moduleClass(expr.getFirstChild(), name.getText());
        if (receiver.classObject()) {
            PsiFile in = receiver.fileFor(file);
            for (String className : receiver.classes()) {
                for (Level level : hierarchy(in, className)) {
                    Level nested = resolve(in, level.name() + "." + name.getText());
                    if (nested != null) return new Declared(List.of(nested.name()), true, true, receiver.home());
                }
            }
        }
        return memberType(file, receiver, name.getText());
    }

    /**
     * The class object a plain name stands for: a built-in class, in a v2.1 file a class the module logic resolves
     * (own or imported), otherwise an own class of the file and the files it includes; null for a local variable
     * or parameter of the same name (AutoHotkey allows {@code file := FileOpen(...)} in a function) and for other
     * names.
     */
    private static @Nullable Declared classObject(PsiElement ref) {
        PsiElement identifier = ref.getFirstChild();
        PsiFile file = ref.getContainingFile();
        String name = ref.getText();
        if (identifier == null || file == null || identifier.getNextSibling() != null
                || identifier.getNode().getElementType() != AhkTypes.IDENTIFIER
                || de.kumpewo.autohotkey.psi.AhkLocals.resolve(identifier) != null) {
            return null;
        }
        AhkNames.BuiltinClass builtin = AhkNames.of(file).builtinClass(name);
        if (builtin != null) return new Declared(List.of(builtin.name()), true, true, null);
        if (de.kumpewo.autohotkey.module.AhkModules.isActive(file)) {
            var result = de.kumpewo.autohotkey.module.AhkModules.resolve(ref, name, finder(name), false);
            for (PsiElement target : result.targets()) {
                if (target instanceof AhkClass cls) {
                    return new Declared(List.of(qualifiedName(cls)), true, true, cls.getContainingFile());
                }
            }
        }
        Level level = resolve(file, name);
        return level == null ? null : new Declared(List.of(level.name()), true, true, null);
    }

    /** {@code Module.Name} in a v2.1 file: the class object if the module exports a class of that name. */
    private static @Nullable Declared moduleClass(@Nullable PsiElement qualifier, String name) {
        if (qualifier == null || !de.kumpewo.autohotkey.module.AhkModules.isActive(qualifier.getContainingFile())) {
            return null;
        }
        var module = de.kumpewo.autohotkey.module.AhkModules.qualifierModule(qualifier,
                AhkTypeDeclarations::finder);
        if (module == null) return null;
        if (module.isBuiltin()) {
            AhkNames.BuiltinClass builtin = AhkNames.of(qualifier).builtinClass(name);
            return builtin == null ? null : new Declared(List.of(builtin.name()), true, true, null);
        }
        var result = de.kumpewo.autohotkey.module.AhkModules.exports(module, name, finder(name), false);
        for (PsiElement target : result.targets()) {
            if (target instanceof AhkClass cls) {
                return new Declared(List.of(qualifiedName(cls)), true, true, cls.getContainingFile());
            }
        }
        return null;
    }

    /** Finder of the module logic for free-standing definitions (functions, classes) of this name. */
    private static de.kumpewo.autohotkey.module.AhkModules.Finder finder(String name) {
        return de.kumpewo.autohotkey.navigation.AhkDefinitionReference.finder(
                de.kumpewo.autohotkey.navigation.AhkDefinitionReference.Kind.FREE, name, null);
    }

    /**
     * The class whose instance {@code this} is at this place: the enclosing class, if the element is in one of its
     * methods (also in a function nested in it), properties or field initializers without {@code static}; null
     * otherwise (outside of classes, static members).
     */
    public static @Nullable AhkClass thisClass(@NotNull PsiElement element) {
        return thisClass(element, false);
    }

    /**
     * With {@code statics} false {@link #thisClass(PsiElement)}; with true the class whose class object {@code this}
     * is: the enclosing class, if the element is in one of its static methods, properties or field initializers.
     */
    public static @Nullable AhkClass thisClass(@NotNull PsiElement element, boolean statics) {
        PsiElement member = null;
        for (PsiElement p = element.getParent(); p != null && !(p instanceof PsiFile); p = p.getParent()) {
            if (p instanceof AhkClass cls) return member == null || isStatic(member) != statics ? null : cls;
            PsiElement parent = p.getParent();
            boolean inClassBody = parent != null && parent.getNode().getElementType() == AhkTypes.BLOCK
                    && parent.getParent() instanceof AhkClass;
            if (inClassBody || p instanceof AhkClassProperty
                    || p instanceof AhkFunc && !AhkDefinitions.isFunctionExpression(p)) {
                member = p;   // the outermost one before the class counts
            }
        }
        return null;
    }

    /**
     * Classes declared for the member of the receiver's classes ({@code ;@declare-type Class.member as Type}),
     * including base classes (the most derived class with a declaration wins): an instance member, for a class
     * object ({@link Declared#classObject}) a static one; a declaration names the member only, so it applies to
     * both. Declarations count from the file and from the file that defines the own class (a library declares the
     * members of its classes for every user), plus the type after {@code as} of a property declared with
     * {@code ;@declare-own-property} (instance or static as declared, visible like a definition). Null = not declared.
     */
    public static @Nullable Declared memberType(@NotNull PsiFile file, @NotNull Declared receiver,
                                                @NotNull String member) {
        String lower = member.toLowerCase(Locale.ROOT);
        Set<String> classes = new LinkedHashSet<>();
        PsiFile in = receiver.fileFor(file);   // a class of another module: the declarations of its files
        for (String className : receiver.classes()) {
            for (Level level : hierarchy(in, className)) {
                Set<String> found = new LinkedHashSet<>();
                addMemberTypes(entries(in), level, lower, found);
                PsiFile home = level.own() == null ? null : level.own().getContainingFile();
                if (home != null && home != in) addMemberTypes(entries(home), level, lower, found);
                for (AhkDeclaredProperties.Property property : declared(file, in, level.name(), member,
                        receiver.classObject())) {
                    if (property.type() != null && property.kind() == AhkDeclaredProperties.Kind.PROPERTY) {
                        found.add(property.type());
                    }
                }
                if (!found.isEmpty()) {
                    classes.addAll(found);
                    break;
                }
            }
        }
        return classes.isEmpty() ? null : new Declared(List.copyOf(classes), true);
    }

    /** Adds the classes of the entries that declare the (lower-case) member of this class. */
    private static void addMemberTypes(List<Entry> entries, Level level, String lowerMember, Set<String> found) {
        for (Entry entry : entries) {
            if (entry.owner() != null && entry.className() != null && entry.text().equals(lowerMember)
                    && entry.owner().equalsIgnoreCase(level.name())) {
                found.add(entry.className());
            }
        }
    }

    /**
     * Is the member name declared private with {@code ;@declare-private} (in the file or a directly included
     * {@code pragmas.ahk})? {@link Privacy#EXPLICIT} if a pattern without wildcard matches. Case-insensitive.
     */
    public static @NotNull Privacy privacy(@NotNull PsiFile file, @NotNull String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        Privacy result = Privacy.NONE;
        for (Entry entry : entries(file)) {
            if (entry.className() != null || entry.owner() != null || entry.hidden() || !entry.matches(lower)) {
                continue;
            }
            if (entry.kind() == Kind.EXACT) return Privacy.EXPLICIT;
            result = Privacy.WILDCARD;
        }
        return result;
    }

    /**
     * Is the name of a definition in this file hidden from completion with {@code ;@declare-hidden} (in the file or a
     * directly included {@code pragmas.ahk})? Case-insensitive. Completion leaves such names out in every other file;
     * in the file of the definition itself they are still offered.
     */
    public static boolean isHidden(@NotNull PsiFile definitionFile, @NotNull String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        for (Entry entry : entries(definitionFile)) {
            if (entry.hidden() && entry.matches(lower)) return true;
        }
        return false;
    }

    /**
     * Is the definition with this name, which stands in {@code definitionFile}, hidden from completion in
     * {@code useFile} ({@link #isHidden}, and the two are different files)? The file of use may be the copy that
     * completion works on; it counts as its original file. False without a definition file.
     */
    public static boolean hiddenIn(@Nullable PsiFile definitionFile, @Nullable String name, @NotNull PsiFile useFile) {
        if (definitionFile == null || name == null || sameFile(definitionFile, useFile)) return false;
        return isHidden(definitionFile, name);
    }

    /** Are the two the same file (also the completion copy and its original)? */
    private static boolean sameFile(@NotNull PsiFile a, @NotNull PsiFile b) {
        PsiFile originalA = a.getOriginalFile();
        PsiFile originalB = b.getOriginalFile();
        if (a == b || originalA == originalB) return true;
        var fileA = originalA.getVirtualFile();
        return fileA != null && fileA.equals(originalB.getVirtualFile());
    }

    /**
     * Members of all classes including base classes (own and built-in), each name once, in the order of the
     * classes; within a chain the derived class wins. {@code depth} = level in the chain (0 = declared class); if a
     * name is in several classes, the smallest level counts. Nested classes are not included
     * ({@link #nestedClasses}).
     * <ul>
     *   <li>instance type: the instance members; own classes: methods, properties and fields without
     *       {@code static};</li>
     *   <li>class object ({@link Declared#classObject}): the static members of the class and its base classes
     *       (built-in: the {@code static} line of members.txt), then, one level deeper each, the instance members
     *       of {@code Class} and its base classes ({@code Prototype}, {@code DefineProp} ...), which every class
     *       object has.</li>
     * </ul>
     * For completion: members of own classes and {@code ;@declare-own-property} members whose name is hidden with
     * {@code ;@declare-hidden} in another file ({@link #hiddenIn}) are left out; built-in members never.
     */
    public static @NotNull List<AhkNames.Member> members(@NotNull PsiFile file, @NotNull Declared declared) {
        Map<String, AhkNames.Member> result = new LinkedHashMap<>();
        PsiFile in = declared.fileFor(file);
        boolean statics = declared.classObject();
        int maxDepth = 0;
        for (String className : declared.classes()) {
            int depth = 0;
            for (Level level : hierarchy(in, className)) {
                addDeclared(result, file, in, level, depth, statics);
                addLevel(result, file, level, depth++, statics);
            }
            maxDepth = Math.max(maxDepth, depth);
        }
        if (statics) {
            int depth = maxDepth;
            for (Level level : hierarchy(in, "Class")) {
                addDeclared(result, file, in, level, depth, false);
                addLevel(result, file, level, depth++, false);
            }
        }
        return new ArrayList<>(result.values());
    }

    /**
     * Adds the members of the class of one level declared with {@code ;@declare-own-property} that are visible in the
     * file of use or in the file that resolves the class names ({@code in}); before the members of the class itself,
     * so that a declaration of an existing member wins (its documentation).
     */
    private static void addDeclared(Map<String, AhkNames.Member> result, PsiFile file, PsiFile in, Level level,
                                    int depth, boolean statics) {
        for (AhkDeclaredProperties.Property property : declared(file, in, level.name(), null, statics)) {
            if (hiddenIn(property.comment().getContainingFile(), property.name(), file)) continue;
            add(result, new AhkNames.Member(property.name(), property.kind() == AhkDeclaredProperties.Kind.METHOD,
                    level.name(), depth));
        }
    }

    /**
     * Declarations ({@code ;@declare-own-property}) of a member of the class (null = all members) visible in the file
     * of use and, if different, in the file that resolves the class names; each pragma once.
     */
    public static @NotNull List<AhkDeclaredProperties.Property> declared(@NotNull PsiFile file, @NotNull PsiFile in,
                                                                         @NotNull String owner, @Nullable String name,
                                                                         boolean statics) {
        List<AhkDeclaredProperties.Property> result = new ArrayList<>(
                AhkDeclaredProperties.find(file, owner, name, statics));
        if (in != file) {
            for (AhkDeclaredProperties.Property property : AhkDeclaredProperties.find(in, owner, name, statics)) {
                if (!result.contains(property)) result.add(property);
            }
        }
        return result;
    }

    /**
     * Adds the members of one level: instance members, or with {@code statics} the static ones; members of an own
     * class hidden from {@code file} ({@link #hiddenIn}) are left out.
     */
    private static void addLevel(Map<String, AhkNames.Member> result, PsiFile file, Level level, int depth,
                                 boolean statics) {
        AhkNames.BuiltinClass builtin = level.builtin();
        AhkClass own = level.own();
        if (builtin != null) {
            if (statics) {
                for (String m : builtin.statics()) add(result, new AhkNames.Member(m, true, level.name(), depth));
                return;
            }
            for (String m : builtin.methods()) add(result, new AhkNames.Member(m, true, level.name(), depth));
            for (String p : builtin.properties()) add(result, new AhkNames.Member(p, false, level.name(), depth));
        } else if (own != null) {
            PsiFile home = own.getContainingFile();
            for (AhkFunc func : methods(own, statics)) {
                String name = func.getName();
                if (name != null && !hiddenIn(home, name, file)) {
                    add(result, new AhkNames.Member(name, true, level.name(), depth));
                }
            }
            for (AhkClassProperty property : PsiTreeUtil.findChildrenOfType(own, AhkClassProperty.class)) {
                ASTNode id = property.getNode().findChildByType(AhkTypes.IDENTIFIER);
                if (id == null || AhkDefinitions.ownerClass(property) != own || isStatic(property) != statics
                        || hiddenIn(home, id.getText(), file)) {
                    continue;
                }
                add(result, new AhkNames.Member(id.getText(), false, level.name(), depth));
            }
            for (AhkDefinitions.Field field : AhkDefinitions.fields(own)) {   // count := 0, static count := 0
                if (field.isStatic() == statics && !hiddenIn(home, field.name(), file)) {
                    add(result, new AhkNames.Member(field.name(), false, level.name(), depth));
                }
            }
        }
    }

    /**
     * Nested classes of a class object ({@link Declared#classObject}) and its base classes (simple names, each
     * once: {@code Inner} of {@code Outer.Inner}, {@code Edit} of {@code Gui.Edit}); empty for an instance type.
     */
    public static @NotNull List<String> nestedClasses(@NotNull PsiFile file, @NotNull Declared declared) {
        if (!declared.classObject()) return List.of();
        Map<String, String> result = new LinkedHashMap<>();
        PsiFile in = declared.fileFor(file);
        AhkNames names = AhkNames.of(file);
        for (String className : declared.classes()) {
            for (Level level : hierarchy(in, className)) {
                AhkClass own = level.own();
                if (own != null) {
                    for (AhkClass inner : PsiTreeUtil.findChildrenOfType(own, AhkClass.class)) {
                        if (AhkDefinitions.ownerClass(inner) == own && inner.getName() != null) {
                            result.putIfAbsent(inner.getName().toLowerCase(Locale.ROOT), inner.getName());
                        }
                    }
                } else {
                    for (String inner : names.nestedClassesOf(level.name())) {
                        result.putIfAbsent(inner.toLowerCase(Locale.ROOT), inner);
                    }
                }
            }
        }
        return new ArrayList<>(result.values());
    }

    /** The first entry per name wins, unless a later one is on a smaller level. */
    private static void add(Map<String, AhkNames.Member> result, AhkNames.Member member) {
        String key = member.name().toLowerCase(Locale.ROOT);
        AhkNames.Member old = result.get(key);
        if (old == null || member.depth() < old.depth()) result.put(key, member);
    }

    /** Methods directly in the own class without {@code static} (instance methods). */
    public static @NotNull List<AhkFunc> ownMethods(@NotNull AhkClass cls) {
        return methods(cls, false);
    }

    /** Methods directly in the own class: with {@code statics} those with {@code static}, otherwise the others. */
    public static @NotNull List<AhkFunc> methods(@NotNull AhkClass cls, boolean statics) {
        List<AhkFunc> result = new ArrayList<>();
        for (AhkFunc func : PsiTreeUtil.findChildrenOfType(cls, AhkFunc.class)) {
            if (AhkDefinitions.ownerClass(func) == cls && isStatic(func) == statics) result.add(func);
        }
        return result;
    }

    /**
     * The instance field or property without parameters named {@code name} (case-insensitive) defined directly in
     * the class: an {@link AhkClassProperty} or the identifier of the field ({@link AhkDefinitions.Field}); the first
     * one in the class wins. {@code null} if there is none.
     */
    public static @Nullable Object instanceMember(@NotNull AhkClass cls, @NotNull String name) {
        return member(cls, name, false);
    }

    /** Like {@link #instanceMember}; with {@code statics} the static field or property without parameters. */
    public static @Nullable Object member(@NotNull AhkClass cls, @NotNull String name, boolean statics) {
        for (AhkClassProperty property : PsiTreeUtil.findChildrenOfType(cls, AhkClassProperty.class)) {
            if (AhkDefinitions.ownerClass(property) == cls && isStatic(property) == statics
                    && name.equalsIgnoreCase(property.getName())
                    && property.getNode().findChildByType(AhkTypes.INDEX_PARAMETER_LIST) == null) {
                return property;
            }
        }
        for (AhkDefinitions.Field field : AhkDefinitions.fields(cls)) {
            if (field.isStatic() == statics && name.equalsIgnoreCase(field.name())) return field;
        }
        return null;
    }

    /** Definition with {@code static} before it (token KEYWORD_DECL at the start). */
    public static boolean isStatic(PsiElement definition) {
        ASTNode first = definition.getNode().getFirstChildNode();
        return first != null && first.getElementType() == AhkTypes.KEYWORD_DECL
                && first.getText().equalsIgnoreCase("static");
    }

    /**
     * The class and its base classes via {@code extends}, the derived one first. Own base classes are searched in
     * the file and the files it includes, otherwise in the file of the class and the files that one includes. An own
     * class without {@code extends} inherits from {@code Object}. Unknown class: empty; the chain ends at an unknown
     * base class.
     */
    public static @NotNull List<Level> hierarchy(@NotNull PsiFile file, @NotNull String className) {
        List<Level> result = new ArrayList<>();
        Set<String> visited = new java.util.HashSet<>();
        Level level = resolve(file, className);
        while (level != null && visited.add(level.name().toLowerCase(Locale.ROOT))) {
            result.add(level);
            AhkNames.BuiltinClass builtin = level.builtin();
            AhkClass own = level.own();
            if (builtin != null) {
                level = builtin.base() == null ? null : resolve(file, builtin.base());
            } else if (own != null) {
                String base = extendsPath(own);
                if (base == null) base = "Object";   // without extends a class inherits from Object
                Level next = resolve(file, base);
                PsiFile definedIn = own.getContainingFile();
                level = next != null || definedIn == null || definedIn == file ? next : resolve(definedIn, base);
            } else {
                break;
            }
        }
        return result;
    }

    /** Built-in class (takes precedence) or own class from the file and the files it includes. */
    private static @Nullable Level resolve(PsiFile file, String name) {
        AhkNames.BuiltinClass builtin = AhkNames.of(file).builtinClass(name);
        if (builtin != null) return new Level(builtin.name(), null, builtin);
        AhkClass own = ownClass(file, name);
        return own == null ? null : new Level(qualifiedName(own), own, null);
    }

    /**
     * Own class for the name ({@code K} at the top level, {@code Outer.Inner} nested), case-insensitive; searched
     * in the file, then in the files it includes (the first one wins).
     */
    public static @Nullable AhkClass ownClass(@NotNull PsiFile file, @NotNull String name) {
        String[] parts = name.split("\\.", -1);
        List<PsiFile> files = new ArrayList<>();
        files.add(file);
        files.addAll(AhkInclude.visibleFiles(file));
        for (PsiFile source : files) {
            for (AhkClass top : PsiTreeUtil.findChildrenOfType(source, AhkClass.class)) {
                if (PsiTreeUtil.getParentOfType(top, AhkClass.class, AhkFunc.class) != null) continue;
                if (!parts[0].equalsIgnoreCase(top.getName())) continue;
                AhkClass found = top;
                for (int i = 1; i < parts.length && found != null; i++) found = nestedClass(found, parts[i]);
                if (found != null) return found;
            }
        }
        return null;
    }

    /** Class directly nested in {@code outer} with this name, or null. */
    private static @Nullable AhkClass nestedClass(AhkClass outer, String name) {
        for (AhkClass inner : PsiTreeUtil.findChildrenOfType(outer, AhkClass.class)) {
            if (AhkDefinitions.ownerClass(inner) == outer && name.equalsIgnoreCase(inner.getName())) return inner;
        }
        return null;
    }

    /** Name with the outer classes in the spelling of the definition ({@code Outer.Inner}). */
    public static @NotNull String qualifiedName(@NotNull AhkClass cls) {
        StringBuilder name = new StringBuilder(String.valueOf(cls.getName()));
        for (AhkClass outer = AhkDefinitions.ownerClass(cls); outer != null; outer = AhkDefinitions.ownerClass(outer)) {
            name.insert(0, outer.getName() + ".");
        }
        return name.toString();
    }

    /** Text of the base class after {@code extends} ({@code A.B}), null = none. */
    private static @Nullable String extendsPath(AhkClass cls) {
        ASTNode node = cls.getNode().findChildByType(AhkTypes.KEYWORD_EXTENDS);
        if (node == null) return null;
        StringBuilder path = new StringBuilder();
        for (node = node.getTreeNext(); node != null; node = node.getTreeNext()) {
            if (node.getElementType() == AhkTypes.IDENTIFIER || node.getElementType() == AhkTypes.DOT) {
                path.append(node.getText());
            } else if (!path.isEmpty() || node.getElementType() != TokenType.WHITE_SPACE) {
                break;
            }
        }
        return path.isEmpty() ? null : path.toString();
    }

    /**
     * Errors in the pragma of this comment (empty if it is not a pragma or everything is correct), also of
     * {@code ;@declare-own-property} ({@link AhkDeclaredProperties#problems}). In a {@code pragmas.ahk} an unknown
     * class is not reported: its own classes come from the files that include it.
     */
    public static @NotNull List<Problem> problems(@NotNull PsiComment comment) {
        if (AhkDeclaredProperties.isMarker(comment)) return AhkDeclaredProperties.problems(comment);
        PsiFile file = comment.getContainingFile();
        Function<String, String> classes = classResolver(file);
        if (isPragmaFile(file)) {
            Function<String, String> known = classes;
            classes = name -> {
                String resolved = known.apply(name);
                return resolved != null ? resolved : name;
            };
        }
        Parsed parsed = parse(comment.getText(), comment.getTextRange().getStartOffset(), classes, AhkNames.of(file));
        if (parsed.memberClass() == null || !memberTargets(comment).isEmpty()) return parsed.problems();
        List<Problem> problems = new ArrayList<>(parsed.problems());
        problems.add(new Problem(markerRange(comment), MEMBER_EXPECTED));
        return problems;
    }

    /**
     * A name in a type pragma that can refer to a definition, range absolute in the file: a class name
     * ({@code owner} null; a nested name such as {@code Outer.Inner} or {@code Gui.Edit} as one range), or the member
     * of {@code Class.member} ({@code owner} = the class as written).
     */
    public record NameOccurrence(@NotNull TextRange range, @Nullable String owner) {
    }

    /**
     * The names in the pragma of this line comment that can refer to definitions: the class after {@code as} and
     * the class and member of {@code Class.member} in {@code ;@declare-type}, the class of
     * {@code ;@declare-member-type}, the class and the type of {@code ;@declare-own-property} (its member name is the
     * definition itself). Names before {@code as} (variables, patterns) and the other pragmas have none.
     * Only the form is checked, not whether the class exists. Empty for other comments.
     */
    public static @NotNull List<NameOccurrence> nameOccurrences(@NotNull PsiComment comment) {
        List<NameOccurrence> result = new ArrayList<>();
        if (comment.getNode().getElementType() != AhkTypes.LINE_COMMENT) return result;
        if (AhkDeclaredProperties.isMarker(comment)) {
            for (TextRange range : AhkDeclaredProperties.classNameRanges(comment)) {
                result.add(new NameOccurrence(range, null));
            }
            return result;
        }
        String text = comment.getText();
        int offset = comment.getTextRange().getStartOffset();
        int bodyStart = markerLength(text);
        if (bodyStart == 0) return result;
        String marker = text.trim();
        boolean memberType = StringUtil.startsWithIgnoreCase(marker, DECLARE_MEMBER_TYPE);
        if (!memberType && !StringUtil.startsWithIgnoreCase(marker, DECLARE_TYPE)) return result;
        int segmentStart = bodyStart;
        while (segmentStart <= text.length()) {
            int comma = memberType ? -1 : text.indexOf(',', segmentStart);
            int segmentEnd = comma < 0 ? text.length() : comma;
            List<TextRange> words = new ArrayList<>();
            Matcher m = WORD.matcher(text).region(segmentStart, segmentEnd);
            while (m.find()) words.add(new TextRange(m.start(), m.end()));
            if (memberType) {
                if (!words.isEmpty()) addClassName(text, words.get(0), offset, result);
            } else if (!words.isEmpty()) {
                TextRange pattern = words.get(0);
                String patternText = pattern.substring(text);
                int dot = patternText.lastIndexOf('.');
                if (dot > 0 && MEMBER_OWNER.matcher(patternText).matches()) {
                    TextRange owner = TextRange.from(pattern.getStartOffset(), dot);
                    addClassName(text, owner, offset, result);
                    TextRange member = new TextRange(pattern.getStartOffset() + dot + 1, pattern.getEndOffset());
                    result.add(new NameOccurrence(member.shiftRight(offset), owner.substring(text)));
                }
                if (words.size() >= 3 && words.get(1).substring(text).equalsIgnoreCase("as")) {
                    addClassName(text, words.get(2), offset, result);
                }
            }
            if (comma < 0) break;
            segmentStart = comma + 1;
        }
        return result;
    }

    /** Adds the word as a class name if it has the form of one ({@code Name}, {@code Outer.Inner}). */
    private static void addClassName(String text, TextRange word, int offset, List<NameOccurrence> result) {
        if (MEMBER_OWNER.matcher(word.substring(text)).matches()) {
            result.add(new NameOccurrence(word.shiftRight(offset), null));
        }
    }

    /** Absolute range of the pragma marker (e.g. {@code ;@declare-member-type}), without leading whitespace. */
    private static TextRange markerRange(PsiComment comment) {
        String text = comment.getText();
        int end = markerLength(text);
        int start = 0;
        while (start < end && Character.isWhitespace(text.charAt(start))) start++;
        return new TextRange(start, end).shiftRight(comment.getTextRange().getStartOffset());
    }

    /**
     * Absolute range of the marker if the comment is the deprecated pragma {@code ;@declare-auto-type}, otherwise
     * {@code null}.
     */
    public static @Nullable TextRange deprecatedMarkerRange(@NotNull PsiComment comment) {
        String text = comment.getText();
        int end = markerLength(text);
        if (end == 0 || !StringUtil.startsWithIgnoreCase(text.trim(), DECLARE_AUTO_TYPE)) return null;
        return markerRange(comment);
    }

    /**
     * The members defined in the code line after the comment (blank lines and comments in between are skipped), or
     * in its own line if the comment follows code there: the property of a {@code Name { get ... }} or
     * {@code Name => ...} line without parameters, or the fields of a statement in the class body
     * ({@code a := 1, b := 2} gives both), each with or without {@code static}. Empty if that line is something
     * else (method, property with parameters, code outside of a class body).
     */
    public static @NotNull List<MemberTarget> memberTargets(@NotNull PsiComment comment) {
        // behind code in the same line: that line
        PsiElement before = PsiTreeUtil.prevLeaf(comment);
        while (before != null && before.getText().isBlank() && !before.getText().contains("\n")) {
            before = PsiTreeUtil.prevLeaf(before);
        }
        boolean sameLine = before != null && !before.getText().isBlank() && !(before instanceof PsiComment);
        PsiElement leaf = sameLine ? before : PsiTreeUtil.nextLeaf(comment);
        while (!sameLine && leaf != null && (leaf instanceof PsiComment || leaf.getText().isBlank())) {
            leaf = PsiTreeUtil.nextLeaf(leaf);
        }
        if (leaf == null) return List.of();
        // the statement directly in a class body that contains the leaf
        PsiElement statement = leaf;
        while (statement.getParent() != null && !(statement.getParent() instanceof PsiFile)
                && !(statement.getParent().getNode().getElementType() == AhkTypes.BLOCK
                     && statement.getParent().getParent() instanceof AhkClass)) {
            statement = statement.getParent();
        }
        if (!(statement.getParent() != null && statement.getParent().getParent() instanceof AhkClass cls)) {
            return List.of();
        }
        if (!sameLine && firstCodeLeaf(statement) != leaf) return List.of();   // the pragma must stand before the line
        if (statement instanceof AhkClassProperty property) {
            ASTNode id = property.getNode().findChildByType(AhkTypes.IDENTIFIER);
            if (id == null || property.getNode().findChildByType(AhkTypes.INDEX_PARAMETER_LIST) != null) {
                return List.of();
            }
            return List.of(new MemberTarget(cls, id.getText()));
        }
        List<MemberTarget> result = new ArrayList<>();
        for (AhkDefinitions.Field field : AhkDefinitions.fields(cls)) {
            if (PsiTreeUtil.isAncestor(statement, field.identifier(), false)) {
                result.add(new MemberTarget(cls, field.name()));
            }
        }
        return result;
    }

    /** First leaf of the element that is neither whitespace, a line break nor a comment. */
    private static @Nullable PsiElement firstCodeLeaf(PsiElement element) {
        PsiElement leaf = PsiTreeUtil.firstChild(element);
        while (leaf != null && PsiTreeUtil.isAncestor(element, leaf, false)
                && (leaf instanceof PsiComment || leaf.getText().isBlank())) {
            leaf = PsiTreeUtil.nextLeaf(leaf);
        }
        return leaf;
    }

    /** Is the file a {@code pragmas.ahk} (case-insensitive)? */
    public static boolean isPragmaFile(@Nullable PsiFile file) {
        return file != null && PRAGMA_FILE.equalsIgnoreCase(file.getName());
    }

    /**
     * All pattern entries of the file (cached): its own pragmas and those of the files named {@code pragmas.ahk}
     * that it includes directly ({@code #Include pragmas.ahk}, {@code <pragmas>}, {@code <v2\pragmas>}, relative
     * paths ...). Class names of those are resolved in this file (an unknown class is skipped silently there).
     */
    private static List<Entry> entries(PsiFile file) {
        return CachedValuesManager.getCachedValue(file, () -> {
            List<Entry> entries = new ArrayList<>();
            Function<String, String> classes = classResolver(file);
            AhkNames names = AhkNames.of(file);
            addEntries(file, classes, names, entries);
            for (PsiFile included : AhkInclude.includedFiles(file)) {
                if (isPragmaFile(included)) addEntries(included, classes, names, entries);
            }
            // own classes and pragmas can come from #Include files: recompute on every PSI change
            return CachedValueProvider.Result.create(List.copyOf(entries), file,
                    PsiModificationTracker.getInstance(file.getProject()));
        });
    }

    /** Adds the entries of all pragma comments of {@code source}; built-in classes from {@code names}. */
    private static void addEntries(PsiFile source, Function<String, String> classes, AhkNames names,
                                   List<Entry> entries) {
        for (PsiComment comment : PsiTreeUtil.findChildrenOfType(source, PsiComment.class)) {
            if (comment.getNode().getElementType() != AhkTypes.LINE_COMMENT) continue;
            Parsed parsed = parse(comment.getText(), comment.getTextRange().getStartOffset(), classes, names);
            entries.addAll(parsed.entries());
            if (parsed.memberClass() == null) continue;
            // ;@declare-member-type: like "Owner.member as Class" for each member of the next line
            for (MemberTarget target : memberTargets(comment)) {
                entries.add(new Entry(Kind.EXACT, target.name().toLowerCase(Locale.ROOT), parsed.memberClass(),
                        qualifiedName(target.owner())));
            }
        }
    }

    /** Maps the class name after "as" to the spelling of the class, null = unknown. */
    private static Function<String, String> classResolver(PsiFile file) {
        return name -> {
            Level level = resolve(file, name);
            return level == null ? null : level.name();
        };
    }

    /** Length of the marker including leading spaces, 0 = not a pragma. */
    private static int markerLength(String text) {
        int start = 0;
        while (start < text.length() && Character.isWhitespace(text.charAt(start))) start++;
        for (String marker : new String[]{DECLARE_TYPE, DECLARE_AUTO_TYPE, DECLARE_PRIVATE, DECLARE_HIDDEN,
                DECLARE_MEMBER_TYPE}) {
            int end = start + marker.length();
            if (StringUtil.startsWithIgnoreCase(text.substring(start), marker)
                    && (end == text.length() || Character.isWhitespace(text.charAt(end)))) {
                return end;
            }
        }
        return 0;
    }

    /** Parses one comment: the comma-separated sections after the marker; built-in classes from {@code names}. */
    private static Parsed parse(String text, int offset, Function<String, String> classes, AhkNames names) {
        List<Entry> entries = new ArrayList<>();
        List<Problem> problems = new ArrayList<>();
        int bodyStart = markerLength(text);
        if (bodyStart == 0) return new Parsed(entries, problems);
        boolean auto = StringUtil.startsWithIgnoreCase(text.trim(), DECLARE_AUTO_TYPE);
        boolean priv = StringUtil.startsWithIgnoreCase(text.trim(), DECLARE_PRIVATE);
        boolean hidden = StringUtil.startsWithIgnoreCase(text.trim(), DECLARE_HIDDEN);
        TextRange whole = TextRange.from(offset, text.length());

        if (StringUtil.startsWithIgnoreCase(text.trim(), DECLARE_MEMBER_TYPE)) {
            return parseMemberType(text, bodyStart, offset, classes);
        }
        if (text.substring(bodyStart).isBlank()) {
            problems.add(new Problem(whole, INVALID_PATTERN));
            return new Parsed(entries, problems);
        }
        int segmentStart = bodyStart;
        while (segmentStart <= text.length()) {
            int comma = text.indexOf(',', segmentStart);
            int segmentEnd = comma < 0 ? text.length() : comma;
            List<TextRange> words = new ArrayList<>();
            Matcher m = WORD.matcher(text).region(segmentStart, segmentEnd);
            while (m.find()) words.add(new TextRange(m.start(), m.end()));
            if (words.isEmpty()) {
                // empty section (",," or a comma at the end): report at the comma
                TextRange at = comma >= 0 ? TextRange.from(comma, 1) : TextRange.from(segmentStart - 1, 1);
                problems.add(new Problem(at.shiftRight(offset), INVALID_PATTERN));
            } else if (auto) {
                parseAuto(text, words, offset, entries, problems, names);
            } else if (priv || hidden) {
                parseNamePattern(text, words, offset, entries, problems, hidden);
            } else {
                parseType(text, words, offset, entries, problems, classes);
            }
            if (comma < 0) break;
            segmentStart = comma + 1;
        }
        return new Parsed(entries, problems);
    }

    /**
     * {@code ;@declare-member-type Class}: exactly one known class after the marker. The entries come later from the
     * PSI ({@link #addEntries}); the result only carries the class.
     */
    private static Parsed parseMemberType(String text, int bodyStart, int offset, Function<String, String> classes) {
        List<Problem> problems = new ArrayList<>();
        List<TextRange> words = new ArrayList<>();
        Matcher m = WORD.matcher(text).region(bodyStart, text.length());
        while (m.find()) words.add(new TextRange(m.start(), m.end()));
        if (words.isEmpty()) {
            problems.add(new Problem(TextRange.from(offset, text.length()), CLASS_EXPECTED));
            return new Parsed(List.of(), problems);
        }
        if (words.size() > 1) {
            problems.add(new Problem(words.get(1).shiftRight(offset), ONE_CLASS));
            return new Parsed(List.of(), problems);
        }
        String cls = classes.apply(words.get(0).substring(text));
        if (cls == null) {
            problems.add(new Problem(words.get(0).shiftRight(offset), UNKNOWN_CLASS));
            return new Parsed(List.of(), problems);
        }
        return new Parsed(List.of(), problems, cls);
    }

    /** "Pattern as Class"; pattern = name pattern or {@code Class.member} (instance or static member, no wildcards). */
    private static void parseType(String text, List<TextRange> words, int offset, List<Entry> entries,
                                  List<Problem> problems, Function<String, String> classes) {
        TextRange patternRange = words.get(0);
        String patternText = patternRange.substring(text);
        int dot = patternText.lastIndexOf('.');
        String owner = null;
        Matcher pattern = NAME_PATTERN.matcher(dot < 0 ? patternText : patternText.substring(dot + 1));
        if (!pattern.matches() || !pattern.group(1).isEmpty() && !pattern.group(3).isEmpty()) {
            problems.add(new Problem(patternRange.shiftRight(offset), INVALID_PATTERN));
            return;
        }
        if (dot >= 0) {   // Class.member: no wildcard at all, the class must be known
            String ownerText = patternText.substring(0, dot);
            if (!pattern.group(1).isEmpty() || !pattern.group(3).isEmpty()
                    || !MEMBER_OWNER.matcher(ownerText).matches()) {
                problems.add(new Problem(patternRange.shiftRight(offset), INVALID_PATTERN));
                return;
            }
            owner = classes.apply(ownerText);
            if (owner == null) {
                problems.add(new Problem(TextRange.from(patternRange.getStartOffset(), dot).shiftRight(offset),
                        UNKNOWN_CLASS));
                return;
            }
        }
        if (words.size() < 2 || !words.get(1).substring(text).equalsIgnoreCase("as")) {
            TextRange at = words.size() < 2 ? patternRange : words.get(1);
            problems.add(new Problem(at.shiftRight(offset), AS_EXPECTED));
            return;
        }
        if (words.size() < 3) {
            problems.add(new Problem(words.get(1).shiftRight(offset), CLASS_EXPECTED));
            return;
        }
        String cls = classes.apply(words.get(2).substring(text));
        if (cls == null) {
            problems.add(new Problem(words.get(2).shiftRight(offset), UNKNOWN_CLASS));
            return;
        }
        if (words.size() > 3) {
            problems.add(new Problem(words.get(3).shiftRight(offset), COMMA_EXPECTED));
            return;
        }
        Kind kind = !pattern.group(1).isEmpty() ? Kind.SUFFIX : !pattern.group(3).isEmpty() ? Kind.PREFIX : Kind.EXACT;
        entries.add(new Entry(kind, pattern.group(2).toLowerCase(Locale.ROOT), cls, owner));
    }

    /** ";@declare-private" and ";@declare-hidden": one name pattern per section (name, prefix* or *suffix). */
    private static void parseNamePattern(String text, List<TextRange> words, int offset, List<Entry> entries,
                                         List<Problem> problems, boolean hidden) {
        TextRange patternRange = words.get(0);
        if (words.size() > 1) {
            problems.add(new Problem(words.get(1).shiftRight(offset), COMMA_EXPECTED));
            return;
        }
        Matcher pattern = NAME_PATTERN.matcher(patternRange.substring(text));
        if (!pattern.matches() || !pattern.group(1).isEmpty() && !pattern.group(3).isEmpty()) {
            problems.add(new Problem(patternRange.shiftRight(offset), INVALID_PATTERN));
            return;
        }
        Kind kind = !pattern.group(1).isEmpty() ? Kind.SUFFIX : !pattern.group(3).isEmpty() ? Kind.PREFIX : Kind.EXACT;
        entries.add(new Entry(kind, pattern.group(2).toLowerCase(Locale.ROOT), null, null, hidden));
    }

    /** Class pattern: every matching class K becomes "*K as K" (for Gui.X "*X as Gui.X"). */
    private static void parseAuto(String text, List<TextRange> words, int offset, List<Entry> entries,
                                  List<Problem> problems, AhkNames names) {
        TextRange patternRange = words.get(0);
        if (words.size() > 1) {
            problems.add(new Problem(words.get(1).shiftRight(offset), COMMA_EXPECTED));
            return;
        }
        Matcher pattern = CLASS_PATTERN.matcher(patternRange.substring(text));
        if (!pattern.matches()) {
            problems.add(new Problem(patternRange.shiftRight(offset), INVALID_PATTERN));
            return;
        }
        boolean wildcard = pattern.group(3) == null;
        String before = (wildcard ? pattern.group(1) : pattern.group(3)).toLowerCase(Locale.ROOT);
        String after = wildcard ? pattern.group(2).toLowerCase(Locale.ROOT) : "";
        boolean found = false;
        for (AhkNames.BuiltinClass cls : names.builtinClasses()) {
            if (!matchesClassPattern(cls.name().toLowerCase(Locale.ROOT), wildcard, before, after)) continue;
            found = true;
            String simple = cls.name().substring(cls.name().lastIndexOf('.') + 1);
            entries.add(new Entry(Kind.SUFFIX, simple.toLowerCase(Locale.ROOT), cls.name()));
        }
        if (!found) problems.add(new Problem(patternRange.shiftRight(offset), UNKNOWN_CLASS));
    }

    /**
     * Does the (lower-case) class name match the class pattern? Without wildcard: equal to {@code before}. With
     * wildcard: starts with {@code before} and ends with {@code after}, the wildcard standing for any characters
     * (also none) between them, so the two parts must not overlap.
     */
    private static boolean matchesClassPattern(String lowerName, boolean wildcard, String before, String after) {
        if (!wildcard) return lowerName.equals(before);
        return lowerName.length() >= before.length() + after.length()
                && lowerName.startsWith(before) && lowerName.endsWith(after);
    }
}
