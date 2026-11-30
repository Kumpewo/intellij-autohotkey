package de.kumpewo.autohotkey.navigation;

import com.intellij.openapi.util.Condition;
import com.intellij.psi.PsiElement;
import de.kumpewo.autohotkey.include.AhkIncludeDirectoryTarget;

/**
 * Forbids renaming targets that are no definitions (vetoRenameCondition): the help target of a built-in name
 * the directory hint of an {@code #Include} and a member declared with {@code ;@declare-own-property} (its name in the
 * {@code DefineProp} call is a string the plugin does not change).
 */
public class AhkRenameVeto implements Condition<PsiElement> {

    /** True = rename is not possible. */
    @Override
    public boolean value(PsiElement element) {
        return element instanceof AhkHelpTarget || element instanceof AhkIncludeDirectoryTarget
                || element instanceof AhkDeclaredPropertyTarget;
    }
}
