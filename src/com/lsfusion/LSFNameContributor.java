package com.lsfusion;

import com.intellij.navigation.ChooseByNameContributorEx;
import com.intellij.navigation.NavigationItem;
import com.intellij.openapi.project.Project;
import com.intellij.psi.codeStyle.MinusculeMatcher;
import com.intellij.psi.codeStyle.NameUtil;
import com.intellij.psi.search.DelegatingGlobalSearchScope;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.util.Processor;
import com.intellij.util.indexing.FindSymbolParameters;
import com.intellij.util.indexing.IdFilter;
import com.lsfusion.lang.psi.LSFGlobalResolver;
import com.lsfusion.lang.psi.LSFLocalSearchScope;
import com.lsfusion.lang.psi.LSFStubbedElement;
import com.lsfusion.lang.psi.indexes.LSFStringStubIndex;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Predicate;

public abstract class LSFNameContributor implements ChooseByNameContributorEx {


    protected abstract Collection<LSFStringStubIndex> getIndices();


    protected Processor<? super String> getProcessor(LSFStringStubIndex index, Processor<? super String> processor,
                                                     GlobalSearchScope scope) {
        return processor;
    }

    @Override
    public void processNames(@NotNull Processor<? super String> processor, @NotNull GlobalSearchScope scope, @Nullable IdFilter filter) {

        for (LSFStringStubIndex index : getIndices()) {
            // collect keys first, then process them once processAllKeys has returned : getProcessor() results
            // (e.g. LSFSymbolContributor's) can issue their own stub index queries, and nesting those under
            // processAllKeys's own stub index traversal throws IllegalStateException (deadlock guard)
            Collection<String> keys = new ArrayList<>();
            index.processAllKeys(scope.getProject(), key -> {
                keys.add((String) key);
                return true;
            });

            Processor<? super String> keyProcessor = getProcessor(index, processor, scope);
            for (String key : keys) {
                if (!keyProcessor.process(key)) {
                    break;
                }
            }
        }
    }

    @Override
    public void processElementsWithName(@NotNull String name, @NotNull Processor<? super NavigationItem> processor, @NotNull FindSymbolParameters parameters) {

        for (LSFStringStubIndex index : getIndices()) {
            Collection<NavigationItem> navigationItems = getItemsFromIndex(index, name, parameters.getProject(), parameters.getSearchScope());
            for (NavigationItem itemsFromIndex : navigationItems) {
                processor.process(itemsFromIndex);
            }
        }
    }

    protected <G extends LSFStubbedElement> Collection<G> getItemsFromIndex(LSFStringStubIndex<G> index, String name, Project project, GlobalSearchScope scope) {
        return LSFGlobalResolver.getItemsFromIndex(index, name, project, withoutForcedLibrarySources(scope), LSFLocalSearchScope.GLOBAL);
    }

    // "All Places" (EverythingGlobalScope) forces library sources into the search, and LSFSourceFilterScope lets them
    // through then, so a platform element would be listed twice: from the jar and from the -sources.jar next to it
    private static GlobalSearchScope withoutForcedLibrarySources(GlobalSearchScope scope) {
        return new DelegatingGlobalSearchScope(scope) {
            @Override
            public boolean isForceSearchingInLibrarySources() {
                return false;
            }
        };
    }

    // Matches the names that match the pattern or the pattern without some of its last words. Built once for a pattern,
    // as it is tried on many names
    protected static Predicate<String> getMatcher(String pattern) {
        List<MinusculeMatcher> matchers = new ArrayList<>();
        matchers.add(NameUtil.buildMatcher(pattern).build());

        String[] words = pattern.split("(?=\\p{Upper})");

        String cutPattern = pattern;
        for (int i = words.length - 1; i > 0; i--) {
            String word = words[i];
            cutPattern = cutPattern.substring(0, cutPattern.lastIndexOf(word));
            matchers.add(NameUtil.buildMatcher(cutPattern).build());
        }
        return name -> {
            for (MinusculeMatcher matcher : matchers) {
                if (matcher.matches(name)) {
                    return true;
                }
            }
            return false;
        };
    }
}
