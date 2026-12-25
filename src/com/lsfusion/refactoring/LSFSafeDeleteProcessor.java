package com.lsfusion.refactoring;

import com.intellij.openapi.module.Module;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiElement;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.refactoring.safeDelete.NonCodeUsageSearchInfo;
import com.intellij.refactoring.safeDelete.SafeDeleteProcessorDelegateBase;
import com.intellij.usageView.UsageInfo;
import com.intellij.util.CommonProcessors;
import com.intellij.util.IncorrectOperationException;
import com.intellij.util.containers.MultiMap;
import com.lsfusion.lang.LSFLanguage;
import com.lsfusion.lang.psi.*;
import com.lsfusion.lang.psi.declarations.*;
import com.lsfusion.usage.LSFFindUsagesHandler;
import com.lsfusion.usage.LSFFindUsagesOptions;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

public class LSFSafeDeleteProcessor extends SafeDeleteProcessorDelegateBase {
    @Override
    public @Nullable Collection<? extends PsiElement> getElementsToSearch(@NotNull PsiElement element, @Nullable Module module, @NotNull Collection<? extends PsiElement> allElementsToDelete) {
        return Arrays.asList(getElementToDelete(element));
    }

    @Override
    public boolean handlesElement(PsiElement element) {
        return element.getLanguage().is(LSFLanguage.INSTANCE) && (!(element instanceof LSFFile) || ((LSFFile) element).getModuleDeclaration() != null);
    }

    @Override
    public @Nullable NonCodeUsageSearchInfo findUsages(@NotNull PsiElement element, @NotNull PsiElement[] allElementsToDelete, @NotNull List<? super UsageInfo> result) {
        Project project = element.getProject();
        element = getNameIdentifier(element);
        new LSFFindUsagesHandler(element).processElementUsages(element, new CommonProcessors.CollectProcessor<>(result), new LSFFindUsagesOptions(project));
        return null;
    }

    @Override
    public @Nullable Collection<PsiElement> getAdditionalElementsToDelete(@NotNull PsiElement element, @NotNull Collection<? extends PsiElement> allElementsToDelete, boolean askUser) {
        return null;
    }

    @Override
    public void findConflicts(@NotNull PsiElement element, PsiElement @NotNull [] allElementsToDelete, UsageInfo @NotNull [] usages, @NotNull MultiMap<PsiElement, String> conflicts) {
        List<UsageInfo> elementUsages = new ArrayList<>();
        findUsages(element, allElementsToDelete, elementUsages);
        if (!elementUsages.isEmpty()) {
            conflicts.putValue(element, "Element '" + getNameIdentifier(element).getText() + "' has some usages.");
        }
    }

    @Nullable
    @Override
    public UsageInfo[] preprocessUsages(Project project, UsageInfo[] usages) {
        return new UsageInfo[0];
    }
    
    private static LSFId getNameIdentifier(PsiElement element) {
        if (element instanceof LSFClassStatement) {
            return ((LSFClassStatement) element).getClassDecl().getNameIdentifier();
        } else if (element instanceof LSFFormStatement) {
            LSFFormDecl formDecl = ((LSFFormStatement) element).getFormDecl();
            return formDecl != null ? formDecl.getNameIdentifier() : null; // EXTEND FORM has no name of its own
        } else if (element instanceof LSFWindowStatement) {
            // only a declaration has a name to delete; EXTEND WINDOW and HIDE WINDOW name a window declared elsewhere
            LSFWindowCreateStatement createStatement = ((LSFWindowStatement) element).getWindowCreateStatement();
            return createStatement != null ? createStatement.getNameIdentifier() : null;
        } else if (element instanceof LSFExplicitInterfaceActionOrPropStatement) {
            return ((LSFExplicitInterfaceActionOrPropStatement) element).getDeclaration().getNameIdentifier();
        } else if (element instanceof LSFNewComponentStatement) {
            return ((LSFNewComponentStatement) element).getComponentDecl().getNameIdentifier();
        } else if (element instanceof LSFFile) {
            LSFModuleDeclaration moduleDeclaration = ((LSFFile) element).getModuleDeclaration();
            return moduleDeclaration.getNameIdentifier();
        } else {
            return ((LSFDeclaration) element).getNameIdentifier();
        }
    }
    
    public static PsiElement getElementToDelete(PsiElement element) {
        if (element instanceof LSFFile) {
            return element;
        }
        PsiElement parentOfType = PsiTreeUtil.getParentOfType(element, LSFExplicitInterfacePropertyStatement.class, LSFClassStatement.class, LSFTableStatement.class,
                LSFFormStatement.class, LSFGroupStatement.class, LSFWindowStatement.class, LSFMetaCodeDeclarationStatement.class,
                
                LSFNewComponentStatement.class, LSFNavigatorElementDeclaration.class, LSFGroupObjectDeclaration.class,
                LSFPropertyDrawMappedDeclaration.class, LSFPropertyDrawNameDeclaration.class, LSFStaticObjectDecl.class);
        
        // null for what is declared inside it, as a parameter or a LOCAL
        return parentOfType != null && getNameIdentifier(parentOfType) == element ? parentOfType : null;
    }

    @Override
    public void prepareForDeletion(PsiElement element) throws IncorrectOperationException {
    }

    @Override
    public boolean isToSearchInComments(PsiElement element) {
        return false;
    }

    @Override
    public void setToSearchInComments(PsiElement element, boolean enabled) {

    }

    @Override
    public boolean isToSearchForTextOccurrences(PsiElement element) {
        return false;
    }

    @Override
    public void setToSearchForTextOccurrences(PsiElement element, boolean enabled) {

    }
}
