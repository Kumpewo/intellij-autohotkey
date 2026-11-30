package de.kumpewo.autohotkey.navigation;

import com.intellij.icons.AllIcons;
import com.intellij.navigation.ItemPresentation;
import com.intellij.ide.projectView.PresentationData;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.impl.FakePsiElement;
import de.kumpewo.autohotkey.AhkBundle;
import de.kumpewo.autohotkey.types.AhkDeclaredProperties;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;

/**
 * Navigation target for a member declared with {@code ;@declare-own-property} ({@link AhkDeclaredProperties}): the
 * definition is the name in the pragma comment. It is a target of a name after the dot
 * ({@link AhkDefinitionReference}; Find Usages from there) and carries the doc comment before the pragma. It cannot be
 * renamed ({@link AhkRenameVeto}): the name in the {@code DefineProp} call is a string the plugin does not know.
 */
public final class AhkDeclaredPropertyTarget extends FakePsiElement {

    private final AhkDeclaredProperties.Property property;

    /** Target for the declared member. */
    public AhkDeclaredPropertyTarget(@NotNull AhkDeclaredProperties.Property property) {
        this.property = property;
    }

    /** The declaration this target stands for. */
    public @NotNull AhkDeclaredProperties.Property property() {
        return property;
    }

    /** The target of the declaration in this comment, or {@code null} (no correct {@code ;@declare-own-property}). */
    public static @Nullable AhkDeclaredPropertyTarget of(@Nullable PsiElement comment) {
        AhkDeclaredProperties.Property property = AhkDeclaredProperties.of(comment);
        return property == null ? null : new AhkDeclaredPropertyTarget(property);
    }

    /** The pragma comment. */
    @Override
    public PsiElement getParent() {
        return property.comment();
    }

    /** The file of the pragma. */
    @Override
    public PsiFile getContainingFile() {
        return property.comment().getContainingFile();
    }

    /** AutoHotkey: Find Usages looks up its provider (AhkFindUsagesProvider) by the language. */
    @Override
    public @NotNull com.intellij.lang.Language getLanguage() {
        return de.kumpewo.autohotkey.AhkLanguage.INSTANCE;
    }

    /** Name of the member as written in the pragma. */
    @Override
    public @NotNull String getName() {
        return property.name();
    }

    /** Offset of the name in the pragma (for sorting, links and navigation). */
    @Override
    public int getTextOffset() {
        return property.nameRange().getStartOffset();
    }

    /** Range of the name in the pragma. */
    @Override
    public @NotNull TextRange getTextRange() {
        return property.nameRange();
    }

    /** The pragma comment, e.g. for "show usages" or the navigation of the platform. */
    @Override
    public @NotNull PsiElement getNavigationElement() {
        return property.comment();
    }

    /** Method or property icon. */
    @Override
    public @Nullable Icon getIcon(boolean open) {
        return property.kind() == AhkDeclaredProperties.Kind.METHOD ? AllIcons.Nodes.Method : AllIcons.Nodes.Property;
    }

    /** "name" with the class as location, like methods and properties of own classes. */
    @Override
    public @NotNull ItemPresentation getPresentation() {
        return new PresentationData(property.name(), AhkBundle.message("navigation.location.class", property.owner()),
                getIcon(false), null);
    }

    /** Navigable while the pragma exists. */
    @Override
    public boolean canNavigate() {
        return property.comment().isValid();
    }

    /** Opens the file at the name in the pragma. */
    @Override
    public void navigate(boolean requestFocus) {
        PsiFile file = getContainingFile();
        VirtualFile virtualFile = file == null ? null : file.getVirtualFile();
        if (virtualFile == null) return;
        new OpenFileDescriptor(file.getProject(), virtualFile, getTextOffset()).navigate(requestFocus);
    }

    /** Equal if it stands for the same pragma comment. */
    @Override
    public boolean equals(Object o) {
        return o instanceof AhkDeclaredPropertyTarget other && other.property.comment().equals(property.comment());
    }

    /** Hash of the pragma comment. */
    @Override
    public int hashCode() {
        return property.comment().hashCode();
    }
}
