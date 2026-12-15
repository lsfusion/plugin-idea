package com.lsfusion;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.QueryExecutorBase;
import com.intellij.openapi.application.ReadAction;
import com.intellij.psi.PsiElement;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.util.Processor;
import com.lsfusion.lang.psi.LSFId;
import com.lsfusion.lang.psi.declarations.LSFDeclaration;
import org.jetbrains.annotations.NotNull;

public class ImplementationsSearch extends QueryExecutorBase<PsiElement, PsiElement> {
    @Override
    public void processQuery(@NotNull PsiElement sourceElement, @NotNull Processor<? super PsiElement> consumer) {
        if (sourceElement instanceof LSFId) {
            // Go to Implementation and Find Usages call this on a background thread under their own progress: a
            // non-blocking read action lets their Cancel stop the search, and an edit restart it rather than wait
            // until the search is over
            PsiElement[] implementations = ApplicationManager.getApplication().isReadAccessAllowed()
                    ? findImplementations(sourceElement)
                    : ReadAction.nonBlocking(() -> findImplementations(sourceElement)).executeSynchronously();
            for (PsiElement implementation : implementations) {
                // an edit after the search may have invalidated what it found
                if (!ReadAction.compute(() -> !implementation.isValid() || consumer.process(implementation))) {
                    return;
                }
            }
        }
    }

    private static PsiElement[] findImplementations(PsiElement sourceElement) {
        LSFDeclaration declParent = PsiTreeUtil.getParentOfType(sourceElement, LSFDeclaration.class);
        return declParent != null ? declParent.processImplementationsSearch() : PsiElement.EMPTY_ARRAY;
    }
}
