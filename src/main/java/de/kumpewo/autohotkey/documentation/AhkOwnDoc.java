package de.kumpewo.autohotkey.documentation;

import com.intellij.lang.ASTNode;
import com.intellij.lang.documentation.DocumentationMarkup;
import com.intellij.markdown.utils.doc.DocMarkdownToHtmlConverter;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.PsiReference;
import com.intellij.psi.ResolveResult;
import com.intellij.psi.util.PsiTreeUtil;
import de.kumpewo.autohotkey.AhkBundle;
import de.kumpewo.autohotkey.completion.AhkCommandInfo;
import de.kumpewo.autohotkey.include.AhkInclude;
import de.kumpewo.autohotkey.navigation.AhkDeclaredPropertyTarget;
import de.kumpewo.autohotkey.navigation.AhkDefinitionReference;
import de.kumpewo.autohotkey.navigation.AhkFieldTarget;
import de.kumpewo.autohotkey.psi.AhkClass;
import de.kumpewo.autohotkey.psi.AhkClassProperty;
import de.kumpewo.autohotkey.psi.AhkDefinitions;
import de.kumpewo.autohotkey.psi.AhkFunc;
import de.kumpewo.autohotkey.psi.AhkLocals;
import de.kumpewo.autohotkey.psi.AhkMemberExpr;
import de.kumpewo.autohotkey.psi.AhkTypes;
import de.kumpewo.autohotkey.types.AhkTypeDeclarations;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Quick documentation of own functions, methods, classes, properties and fields: signature, file and the doc comment
 * ({@link AhkDocComment}); for properties and fields (also static ones) the declared type
 * ({@code ;@declare-member-type}, {@code ;@declare-type Class.member}). The definitions are found by name like Ctrl+B
 * ({@link AhkDefinitionReference}); after the dot of an expression with a declared type (or {@code this}, or a class)
 * only those of its class and the own base classes count, for a class only its static members and nested classes,
 * otherwise only instance members. An own definition takes precedence over the built-in help. Several matching
 * definitions give an overview page with one link each ({@code psi_element://ahkdef:offset:url}).
 */
public final class AhkOwnDoc {

    /** Prefix of a link to an own definition: {@code ahkdef:<offset of the name>:<file url>}. */
    static final String LINK_PREFIX = "ahkdef:";

    private static final Pattern URL = Pattern.compile("^(https?://\\S+)(.*)$", Pattern.DOTALL);
    private static final Pattern SEE_NAME = Pattern.compile("^([A-Za-z0-9_\\x{80}-\\x{FFFF}]+(?:\\.[A-Za-z0-9_\\x{80}-\\x{FFFF}]+)*)(.*)$",
            Pattern.DOTALL);

    private AhkOwnDoc() {
    }

    /**
     * Is the element a definition with own documentation (function, method, class, property, field or a member
     * declared with {@code ;@declare-own-property})?
     */
    public static boolean isDocumented(@Nullable PsiElement element) {
        return element instanceof AhkFunc || element instanceof AhkClass || element instanceof AhkClassProperty
                || element instanceof AhkFieldTarget || element instanceof AhkDeclaredPropertyTarget;
    }

    /**
     * The own definitions the token under the caret stands for: the definition itself if it is its name (also the
     * name of a field in its defining statement), otherwise the targets of the definition reference at the token. After
     * the dot of an expression with a declared type ({@link AhkTypeDeclarations#typeOf}) only the members of that
     * class and its own base classes, and of those only the ones of the nearest class in the chain that has the
     * member, as AutoHotkey finds it ({@link #nearest}); none of them = no own definition (the help of a built-in type
     * may follow).
     */
    public static @NotNull List<PsiElement> definitions(@Nullable PsiElement leaf) {
        if (leaf == null || leaf instanceof AhkHelpElement) return List.of();
        PsiElement parent = leaf.getParent();
        if (isDocumented(parent) && parent instanceof com.intellij.psi.PsiNameIdentifierOwner owner
                && owner.getNameIdentifier() == leaf) {
            return List.of(parent);
        }
        AhkDefinitions.Field field = leaf.getNode().getElementType() == AhkTypes.IDENTIFIER
                ? AhkDefinitions.field(leaf) : null;
        if (field != null) return List.of(new AhkFieldTarget(field));
        if (parent == null) return List.of();
        int offset = leaf.getTextRange().getStartOffset();
        List<PsiElement> result = new ArrayList<>();
        for (PsiReference reference : parent.getReferences()) {
            if (!(reference instanceof AhkDefinitionReference definitionReference)) continue;
            if (!reference.getAbsoluteRange().containsOffset(offset)) continue;
            AhkTypeDeclarations.Declared receiver = receiverType(definitionReference);
            Set<AhkClass> owners = receiver == null ? null : receiverClasses(definitionReference, receiver);
            Set<String> levels = receiver == null ? null : receiverLevels(definitionReference, receiver);
            for (ResolveResult resolved : definitionReference.multiResolve(false)) {
                PsiElement target = resolved.getElement();
                if (!isDocumented(target) || result.contains(target)) continue;
                if (target instanceof AhkDeclaredPropertyTarget declared && levels != null) {
                    if (!levels.contains(declared.property().owner().toLowerCase(java.util.Locale.ROOT))
                            || declared.property().statics() != receiver.classObject()) {
                        continue;
                    }
                } else if (owners != null && (!owners.contains(ownerOf(target))
                        || isClassMember(target) != receiver.classObject())) {
                    continue;
                }
                result.add(target);
            }
            if (receiver != null && result.size() > 1) {
                result = nearest(definitionReference.getElement().getContainingFile(), receiver, result);
            }
        }
        return result;
    }

    /**
     * Of several members with the same name only those of the nearest class in each chain of the receiver's classes
     * (the class itself, then its base classes; for a class object then the chain of {@code Class}): {@code m.Dump}
     * with {@code m as Map} is {@code Map.Dump}, not also {@code Object.Dump}. With several classes ({@code Gui|Menu})
     * the nearest of each; the candidates unchanged if no class of a chain matches.
     */
    private static List<PsiElement> nearest(@Nullable PsiFile file, AhkTypeDeclarations.Declared declared,
                                            List<PsiElement> candidates) {
        if (file == null) return candidates;
        List<String> chains = new ArrayList<>(declared.classes());
        if (declared.classObject()) chains.add("Class");
        Set<PsiElement> result = new java.util.LinkedHashSet<>();
        for (String className : chains) {
            for (AhkTypeDeclarations.Level level : AhkTypeDeclarations.hierarchy(declared.fileFor(file), className)) {
                List<PsiElement> found = candidates.stream().filter(c -> belongsTo(c, level)).toList();
                if (!found.isEmpty()) {
                    result.addAll(found);
                    break;
                }
            }
        }
        return result.isEmpty() ? candidates : new ArrayList<>(result);
    }

    /** Is the member defined in the class of this level (own class, or by name for a declared member)? */
    private static boolean belongsTo(PsiElement member, AhkTypeDeclarations.Level level) {
        if (member instanceof AhkDeclaredPropertyTarget declared) {
            return declared.property().owner().equalsIgnoreCase(level.name());
        }
        return level.own() != null && ownerOf(member) == level.own();
    }

    /**
     * The declared type of the left side for a name after the dot ({@link AhkTypeDeclarations#typeOf}: declared,
     * {@code this}, a class); {@code null} if unknown or no member reference.
     */
    private static @Nullable AhkTypeDeclarations.Declared receiverType(AhkDefinitionReference reference) {
        PsiElement element = reference.getElement();
        if (reference.kind() != AhkDefinitionReference.Kind.MEMBER || !(element instanceof AhkMemberExpr)) return null;
        return AhkTypeDeclarations.typeOf(element.getFirstChild());
    }

    /** The own classes of the receiver's type and their own base classes. */
    private static Set<AhkClass> receiverClasses(AhkDefinitionReference reference,
                                                 AhkTypeDeclarations.Declared declared) {
        Set<AhkClass> result = new HashSet<>();
        PsiFile file = reference.getElement().getContainingFile();
        if (file == null) return result;
        for (String className : declared.classes()) {
            for (AhkTypeDeclarations.Level level : AhkTypeDeclarations.hierarchy(declared.fileFor(file), className)) {
                if (level.own() != null) result.add(level.own());
            }
        }
        return result;
    }

    /**
     * The names (lower case) of the receiver's classes and all their base classes, own and built-in: the classes a
     * member declared with {@code ;@declare-own-property} may belong to.
     */
    private static Set<String> receiverLevels(AhkDefinitionReference reference, AhkTypeDeclarations.Declared declared) {
        Set<String> result = new HashSet<>();
        PsiFile file = reference.getElement().getContainingFile();
        if (file == null) return result;
        for (String className : declared.classes()) {
            for (AhkTypeDeclarations.Level level : AhkTypeDeclarations.hierarchy(declared.fileFor(file), className)) {
                result.add(level.name().toLowerCase(java.util.Locale.ROOT));
            }
        }
        if (declared.classObject()) {   // the members every class object has
            for (AhkTypeDeclarations.Level level : AhkTypeDeclarations.hierarchy(declared.fileFor(file), "Class")) {
                result.add(level.name().toLowerCase(java.util.Locale.ROOT));
            }
        }
        return result;
    }

    /**
     * Does the definition belong to the class object rather than to its instances: a member with {@code static} or
     * a nested class?
     */
    private static boolean isClassMember(PsiElement definition) {
        if (definition instanceof AhkFieldTarget target) return target.field().isStatic();
        return definition instanceof AhkClass || AhkTypeDeclarations.isStatic(definition);
    }

    /** The class that defines the member (method, property, field, nested class), or {@code null}. */
    private static @Nullable AhkClass ownerOf(PsiElement definition) {
        if (definition instanceof AhkFieldTarget target) {
            return PsiTreeUtil.getParentOfType(target.identifier(), AhkClass.class);
        }
        return AhkDefinitions.ownerClass(definition);
    }

    /**
     * Signature as in the parameter info: {@code Box.Open(name, [force := false])}, {@code class Box extends Base};
     * for members the kind and the name with the class: {@code field Box.count}, {@code static field Box.total},
     * {@code property Box.Item[index] (get, set)}. A member declared with {@code ;@declare-own-property}:
     * {@code Error.ToString([sep := " / "])}, {@code static Error.Make(text)}, {@code property Error.Details},
     * {@code static property Error.Count}, {@code property Error.Item[index]}.
     */
    public static @NotNull String signature(@NotNull PsiElement definition) {
        if (definition instanceof AhkDeclaredPropertyTarget declared) return declaredSignature(declared.property());
        if (definition instanceof AhkFieldTarget target) {
            AhkClass owner = ownerOf(target);
            return (target.field().isStatic() ? "static field " : "field ")
                    + (owner == null ? "" : AhkTypeDeclarations.qualifiedName(owner) + ".") + target.getName();
        }
        if (definition instanceof AhkClassProperty property) return propertySignature(property);
        if (definition instanceof AhkClass cls) {
            String text = "class " + AhkTypeDeclarations.qualifiedName(cls);
            ASTNode extendsKeyword = cls.getNode().findChildByType(AhkTypes.KEYWORD_EXTENDS);
            if (extendsKeyword == null) return text;
            // base class path after "extends": IDENTIFIER (DOT IDENTIFIER)*
            StringBuilder base = new StringBuilder();
            for (ASTNode node = extendsKeyword.getTreeNext(); node != null; node = node.getTreeNext()) {
                var type = node.getElementType();
                if (type == AhkTypes.IDENTIFIER || type == AhkTypes.DOT) {
                    base.append(node.getText());
                } else if (base.length() > 0) {
                    break;
                }
            }
            return text + " extends " + base;
        }
        AhkFunc func = (AhkFunc) definition;
        AhkCommandInfo.Signature signature = AhkCommandInfo.ownSignature(func);
        AhkClass owner = AhkDefinitions.ownerClass(func);
        StringBuilder text = new StringBuilder();
        if (owner != null) text.append(AhkTypeDeclarations.qualifiedName(owner)).append('.');
        text.append(signature.name()).append('(');
        for (int i = 0; i < signature.parameters().size(); i++) {
            if (i > 0) text.append(", ");
            text.append(signature.parameters().get(i).display());
        }
        return text.append(')').toString();
    }

    /** Signature of a member declared with {@code ;@declare-own-property}, see {@link #signature}. */
    private static String declaredSignature(de.kumpewo.autohotkey.types.AhkDeclaredProperties.Property property) {
        StringBuilder text = new StringBuilder(property.statics() ? "static " : "");
        if (property.kind() == de.kumpewo.autohotkey.types.AhkDeclaredProperties.Kind.METHOD) {
            text.append(property.owner()).append('.').append(property.name()).append('(');
            List<AhkCommandInfo.Parameter> parameters = AhkCommandInfo.declaredSignature(property, null).parameters();
            for (int i = 0; i < parameters.size(); i++) {
                if (i > 0) text.append(", ");
                text.append(parameters.get(i).display());
            }
            return text.append(')').toString();
        }
        return text.append("property ").append(property.owner()).append('.').append(property.name())
                .append(property.bracketText()).toString();
    }

    /** {@code property Box.Item[index] (get, set)}: {@code static}, class, parameters, accessors ({@code =>} = get). */
    private static String propertySignature(AhkClassProperty property) {
        StringBuilder text = new StringBuilder(AhkTypeDeclarations.isStatic(property) ? "static property "
                : "property ");
        AhkClass owner = AhkDefinitions.ownerClass(property);
        if (owner != null) text.append(AhkTypeDeclarations.qualifiedName(owner)).append('.');
        text.append(property.getName());
        ASTNode parameters = property.getNode().findChildByType(AhkTypes.INDEX_PARAMETER_LIST);
        if (parameters != null) text.append(parameters.getText().replaceAll("\\s+", " "));
        List<String> accessors = new ArrayList<>();
        ASTNode block = property.getNode().findChildByType(AhkTypes.PROPERTY_BLOCK);
        if (block == null) {
            accessors.add("get");
        } else {
            for (ASTNode accessor : block.getChildren(com.intellij.psi.tree.TokenSet.create(AhkTypes.ACCESSOR))) {
                ASTNode name = accessor.findChildByType(AhkTypes.IDENTIFIER);
                if (name != null) accessors.add(name.getText().toLowerCase(java.util.Locale.ROOT));
            }
        }
        if (!accessors.isEmpty()) text.append(" (").append(String.join(", ", accessors)).append(')');
        return text.toString();
    }

    /**
     * Declared type of a property or field, also a static one ({@code ;@declare-member-type},
     * {@code ;@declare-type Class.member}): at a use after the dot of an expression with a declared type that of the
     * expression's class, otherwise that of the defining class; for a member declared with
     * {@code ;@declare-own-property} the type after {@code as}; {@code null} for other definitions and undeclared ones.
     * {@code context} = token under the caret (or {@code null}).
     */
    public static @Nullable List<String> memberType(@NotNull PsiElement definition, @Nullable PsiElement context) {
        String name;
        boolean statics;
        if (definition instanceof AhkDeclaredPropertyTarget declared) {
            String type = declared.property().type();
            return type == null ? null : List.of(type);
        }
        if (definition instanceof AhkFieldTarget target) {
            name = target.getName();
            statics = target.field().isStatic();
        } else if (definition instanceof AhkClassProperty property) {
            name = property.getName();
            statics = AhkTypeDeclarations.isStatic(property);
        } else {
            return null;
        }
        AhkClass owner = ownerOf(definition);
        PsiFile file = context != null && context.getContainingFile() != null ? context.getContainingFile()
                : definition.getContainingFile();
        if (owner == null || file == null || name == null) return null;
        AhkTypeDeclarations.Declared receiver = null;
        PsiElement parent = context == null ? null : context.getParent();
        if (parent instanceof AhkMemberExpr && parent.getFirstChild() != context) {
            receiver = AhkTypeDeclarations.typeOf(parent.getFirstChild());
        }
        if (receiver == null) {
            receiver = new AhkTypeDeclarations.Declared(List.of(AhkTypeDeclarations.qualifiedName(owner)), true,
                    statics, null);
        }
        AhkTypeDeclarations.Declared type = AhkTypeDeclarations.memberType(file, receiver, name);
        return type == null ? null : type.classes();
    }

    /** Short info (Ctrl+hover): the signature, for a member with a declared type {@code signature : Type}. */
    public static @NotNull String shortInfo(@NotNull PsiElement definition, @Nullable PsiElement context) {
        List<String> type = memberType(definition, context);
        return signature(definition) + (type == null ? "" : " : " + String.join("|", type));
    }

    /** The documentation page of one definition (without a place of use). */
    public static @NotNull String render(@NotNull PsiElement definition) {
        return render(definition, null);
    }

    /** The documentation page of one definition; {@code context} = token under the caret for the member type. */
    public static @NotNull String render(@NotNull PsiElement definition, @Nullable PsiElement context) {
        AhkDocComment doc = AhkDocComment.of(definition);
        PsiFile file = definition.getContainingFile();
        StringBuilder html = new StringBuilder(DocumentationMarkup.DEFINITION_START)
                .append(escape(signature(definition)));
        if (doc != null && doc.returns() != null && !doc.returns().types().isEmpty()) {
            html.append(" → ").append(escape(typeText(doc.returns().types())));
        }
        html.append(DocumentationMarkup.DEFINITION_END);
        if (doc != null && !doc.description().isEmpty()) {
            html.append(DocumentationMarkup.CONTENT_START).append(markdown(definition, doc.description()))
                    .append(DocumentationMarkup.CONTENT_END);
        }
        html.append(DocumentationMarkup.SECTIONS_START);
        List<String> type = memberType(definition, context);
        if (type != null) section(html, AhkBundle.message("doc.section.type"), escape(String.join("|", type)));
        if (doc != null) {
            if (doc.deprecated() != null) {
                section(html, AhkBundle.message("doc.section.deprecated"),
                        doc.deprecated().isEmpty() ? "" : markdown(definition, doc.deprecated()));
            }
            if (!doc.params().isEmpty()) {
                StringBuilder params = new StringBuilder();
                for (AhkDocComment.Param param : doc.params()) {
                    params.append("<p><code>").append(escape(param.name())).append("</code>");
                    if (!param.types().isEmpty()) params.append(" (").append(escape(typeText(param.types()))).append(')');
                    if (!param.text().isEmpty()) params.append(" – ").append(inline(definition, param.text()));
                }
                section(html, AhkBundle.message("doc.section.params"), params.toString());
            }
            if (doc.returns() != null && !doc.returns().text().isEmpty()) {
                section(html, AhkBundle.message("doc.section.returns"), inline(definition, doc.returns().text()));
            }
            if (!doc.throwsList().isEmpty()) {
                StringBuilder text = new StringBuilder();
                for (String t : doc.throwsList()) text.append("<p>").append(inline(definition, t));
                section(html, AhkBundle.message("doc.section.throws"), text.toString());
            }
            if (!doc.examples().isEmpty()) {
                StringBuilder text = new StringBuilder();
                for (String code : doc.examples()) text.append("<pre><code>").append(escape(code)).append("</code></pre>");
                section(html, AhkBundle.message("doc.section.example"), text.toString());
            }
            if (!doc.sees().isEmpty()) {
                StringBuilder text = new StringBuilder();
                for (String see : doc.sees()) text.append("<p>").append(see(definition, see));
                section(html, AhkBundle.message("doc.section.see"), text.toString());
            }
            // tolerated tags (@author ...): one section per tag, in the order of the list
            for (String tag : AhkDocComment.TOLERATED_TAGS) {
                StringBuilder text = new StringBuilder();
                for (AhkDocComment.Other other : doc.others()) {
                    if (other.tag().equals(tag)) text.append("<p>").append(inline(definition, other.text()));
                }
                if (!text.isEmpty()) section(html, AhkBundle.message("doc.section." + tag), text.toString());
            }
        }
        if (file != null) section(html, AhkBundle.message("doc.section.file"), escape(file.getName()));
        return html.append(DocumentationMarkup.SECTIONS_END).toString();
    }

    /** Overview for several definitions with the same name: one link each. */
    public static @NotNull String overview(@NotNull String name, @NotNull List<PsiElement> definitions) {
        StringBuilder html = new StringBuilder(DocumentationMarkup.DEFINITION_START).append(escape(name))
                .append(DocumentationMarkup.DEFINITION_END).append(DocumentationMarkup.CONTENT_START)
                .append("<p>").append(escape(AhkBundle.message("doc.variants.intro"))).append("</p><ul>");
        for (PsiElement definition : definitions) {
            PsiFile file = definition.getContainingFile();
            html.append("<li><a href=\"psi_element://").append(escape(link(definition))).append("\">")
                    .append(escape(signature(definition))).append("</a>");
            if (file != null) html.append(" – ").append(escape(file.getName()));
            html.append("</li>");
        }
        return html.append("</ul>").append(DocumentationMarkup.CONTENT_END).toString();
    }

    /** Link target of a definition: {@code ahkdef:<offset>:<url>}. */
    static @NotNull String link(@NotNull PsiElement definition) {
        PsiFile file = definition.getContainingFile();
        VirtualFile virtualFile = file == null ? null : file.getOriginalFile().getVirtualFile();
        String url = virtualFile == null ? "" : virtualFile.getUrl();
        return LINK_PREFIX + definition.getTextOffset() + ":" + url;
    }

    /** The definition of a link {@code ahkdef:<offset>:<url>}; the context file if the url is empty or unknown. */
    static @Nullable PsiElement resolveLink(@NotNull String link, @NotNull PsiElement context) {
        if (!link.startsWith(LINK_PREFIX)) return null;
        String rest = link.substring(LINK_PREFIX.length());
        int colon = rest.indexOf(':');
        if (colon < 0) return null;
        int offset;
        try {
            offset = Integer.parseInt(rest.substring(0, colon));
        } catch (NumberFormatException e) {
            return null;
        }
        String url = rest.substring(colon + 1);
        PsiFile file = null;
        VirtualFile virtualFile = url.isEmpty() ? null : VirtualFileManager.getInstance().findFileByUrl(url);
        if (virtualFile != null) file = PsiManager.getInstance(context.getProject()).findFile(virtualFile);
        if (file == null) file = context.getContainingFile();
        if (file == null) return null;
        PsiElement leaf = file.findElementAt(offset);
        if (leaf == null) return null;
        AhkDeclaredPropertyTarget declared = AhkDeclaredPropertyTarget.of(leaf);
        if (declared != null) return declared.getTextOffset() == offset ? declared : null;
        AhkDefinitions.Field field = AhkDefinitions.field(leaf);
        if (field != null) return new AhkFieldTarget(field);
        PsiElement definition = PsiTreeUtil.getParentOfType(leaf, AhkFunc.class, AhkClass.class, AhkClassProperty.class);
        return definition != null && definition.getTextOffset() == offset ? definition : null;
    }

    /** One row of the sections table. */
    private static void section(StringBuilder html, String header, String content) {
        html.append(DocumentationMarkup.SECTION_HEADER_START).append(escape(header)).append(':')
                .append(DocumentationMarkup.SECTION_SEPARATOR).append(content).append(DocumentationMarkup.SECTION_END);
    }

    /** Types as written: {@code Gui|Menu}. */
    private static String typeText(List<AhkDocComment.Type> types) {
        return String.join("|", types.stream().map(AhkDocComment.Type::name).toList());
    }

    /**
     * Markdown to HTML (the platform's converter, as for other languages), after {@link #withoutSourceBreaks}.
     * {@code <br />} and {@code <br/>} become {@code <br>}, which the popup surely shows as a line break.
     */
    private static String markdown(PsiElement context, String text) {
        return BR_XHTML.matcher(DocMarkdownToHtmlConverter.convert(context.getProject(), withoutSourceBreaks(text)))
                .replaceAll("<br>");
    }

    /** {@code <br/>} and {@code <br />} as the converter or the author writes them. */
    private static final Pattern BR_XHTML = Pattern.compile("<br\\s*/>", Pattern.CASE_INSENSITIVE);

    /**
     * Two spaces or a backslash at the end of a line only keep the line in the source (formatter); in the popup they
     * are no line break, only {@code <br>} is. So a single backslash at the end of a line with text, before another
     * line, is removed (the converter would make a line break of it); two spaces are ignored by the converter anyway.
     * Code blocks (fenced or indented by 4 or a tab) stay as they are; an even number of backslashes is escaped text.
     */
    public static @NotNull String withoutSourceBreaks(@NotNull String text) {
        String[] lines = text.split("\n", -1);
        StringBuilder result = new StringBuilder();
        String fence = null;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.strip();
            if (fence == null && (trimmed.startsWith("```") || trimmed.startsWith("~~~"))) {
                fence = trimmed.substring(0, 3);
            } else if (fence != null && trimmed.startsWith(fence)) {
                fence = null;
            } else if (fence == null && i < lines.length - 1 && !trimmed.isEmpty()
                    && !line.startsWith("    ") && !line.startsWith("\t")) {
                int slashes = trimmed.length() - trimmed.replaceAll("\\\\+$", "").length();
                if (slashes % 2 == 1 && !trimmed.equals("\\")) {
                    line = line.stripTrailing();
                    line = line.substring(0, line.length() - 1).stripTrailing();
                }
            }
            if (i > 0) result.append('\n');
            result.append(line);
        }
        return result.toString();
    }

    /**
     * Markdown of a short text without the surrounding paragraph (the converter returns {@code <p>text}, without
     * {@code </p>}), so that it continues the line of the tag. Several paragraphs stay as they are.
     */
    static String inline(PsiElement context, String text) {
        String html = markdown(context, text).strip();
        if (html.startsWith("<p>") && html.indexOf("<p>", 3) < 0) {
            html = html.substring(3);
            if (html.endsWith("</p>")) html = html.substring(0, html.length() - 4);
        }
        return html.strip();
    }

    /**
     * {@code @see}: an url = external link; a name ({@code Box.Open}, {@code MsgBox}) = link to the own definition or
     * else to the help page; otherwise text. The rest after the url or name is shown as text.
     */
    private static String see(PsiElement context, String text) {
        Matcher url = URL.matcher(text);
        if (url.matches()) {
            return "<a href=\"" + escape(url.group(1)) + "\">" + escape(url.group(1)) + "</a>" + escape(url.group(2));
        }
        Matcher name = SEE_NAME.matcher(text);
        if (name.matches()) {
            String target = seeTarget(context, name.group(1));
            if (target != null) {
                return "<a href=\"psi_element://" + escape(target) + "\"><code>" + escape(name.group(1)) + "</code></a>"
                        + escape(name.group(2));
            }
        }
        return escape(text);
    }

    /**
     * Link target for a name in {@code @see}: own function or class ({@code Helper}, {@code Box}, {@code Outer.Inner}),
     * method or nested class of an own class ({@code Box.Open}) in the file of the comment and the files
     * it includes; otherwise a help page ({@code MsgBox}, {@code Gui.Add}); {@code null} = none.
     */
    static @Nullable String seeTarget(@NotNull PsiElement context, @NotNull String name) {
        PsiFile file = context.getContainingFile();
        if (file == null) return null;
        PsiElement own = ownDefinition(context, file, name);
        if (own != null) return link(own);
        de.kumpewo.autohotkey.parser.AhkLanguageLevel level = de.kumpewo.autohotkey.parser.AhkLanguageLevel.of(file);
        // the whole name without a class (MsgBox, nested classes such as Gui.Button)
        for (AhkHelpRepository.Topic topic : AhkHelpRepository.topics(level, name)) {
            if (topic.className() == null) return topic.link();
        }
        // Class.Member: the entry of the word with this class (Gui.Add)
        int dot = name.lastIndexOf('.');
        if (dot < 0) return null;
        String owner = name.substring(0, dot);
        for (AhkHelpRepository.Topic topic : AhkHelpRepository.topics(level, name.substring(dot + 1))) {
            if (owner.equalsIgnoreCase(topic.className())) return topic.link();
        }
        return null;
    }

    /**
     * Own definition for a name in {@code @see}, see {@link #seeTarget}; a nested function only where it is known
     * ({@link AhkLocals#nestedFunction}, e.g. in the doc comment of another nested function of the same function).
     */
    private static @Nullable PsiElement ownDefinition(PsiElement context, PsiFile file, String name) {
        AhkClass cls = AhkTypeDeclarations.ownClass(file, name);
        if (cls != null) return cls;
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            AhkFunc nested = AhkLocals.nestedFunction(name, context);
            if (nested != null) return nested;
            List<PsiFile> files = new ArrayList<>();
            files.add(file);
            files.addAll(AhkInclude.visibleFiles(file));
            for (PsiFile source : files) {
                for (AhkFunc func : PsiTreeUtil.findChildrenOfType(source, AhkFunc.class)) {
                    if (AhkDefinitions.ownerClass(func) == null && !AhkLocals.isNestedFunction(func)
                            && name.equalsIgnoreCase(func.getName())) {
                        return func;
                    }
                }
            }
            return null;
        }
        AhkClass owner = AhkTypeDeclarations.ownClass(file, name.substring(0, dot));
        if (owner == null) return null;
        String member = name.substring(dot + 1);
        for (AhkFunc func : PsiTreeUtil.findChildrenOfType(owner, AhkFunc.class)) {
            if (AhkDefinitions.ownerClass(func) == owner && member.equalsIgnoreCase(func.getName())) return func;
        }
        return null;
    }

    /** Escapes text for HTML. */
    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
