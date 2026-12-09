package com.lsfusion;

import com.intellij.codeInsight.daemon.LineMarkerInfo;
import com.intellij.codeInsight.daemon.LineMarkerProviderDescriptor;
import com.intellij.lang.injection.InjectedLanguageManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import org.jetbrains.annotations.NotNull;

import java.awt.*;
import java.util.Collection;
import java.util.List;

public abstract class LSFLineMarkerProviderDescriptor extends LineMarkerProviderDescriptor {

    protected static Font textFont = new Font("Dialog", Font.BOLD, 11);

    @Override
    public final LineMarkerInfo<?> getLineMarkerInfo(@NotNull PsiElement element) {
        // The fast pass calls this for every element of the file, and finding the file of an element goes up the whole
        // tree, so the check is made only for the few elements that get a marker
        LineMarkerInfo<?> info = getLSFLineMarkerInfo(element);
        if (info != null && InjectedLanguageManager.getInstance(element.getProject()).isInjectedFragment(element.getContainingFile())) {
            return null;
        }
        return info;
    }

    protected abstract LineMarkerInfo<?> getLSFLineMarkerInfo(@NotNull PsiElement element);

    @Override
    public final void collectSlowLineMarkers(@NotNull List<? extends PsiElement> elements, @NotNull Collection<? super LineMarkerInfo<?>> result) {
        if (elements.isEmpty()) {
            return;
        }
        PsiFile containingFile = elements.get(0).getContainingFile();
        if (InjectedLanguageManager.getInstance(containingFile.getProject()).isInjectedFragment(containingFile)) {
            return;
        }
        collectSlowLSFLineMarkers(elements, result);
    }

    protected void collectSlowLSFLineMarkers(@NotNull List<? extends PsiElement> elements, @NotNull Collection<? super LineMarkerInfo<?>> result) {
    }
}
