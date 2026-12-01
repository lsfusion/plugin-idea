package com.lsfusion;

import com.intellij.ide.util.gotoByName.ChooseByNamePopup;
import com.intellij.navigation.ItemPresentation;
import com.intellij.navigation.NavigationItem;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.CachedValue;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import com.intellij.psi.util.PsiModificationTracker;
import com.intellij.util.OpenSourceUtil;
import com.intellij.util.Processor;
import com.intellij.util.containers.ContainerUtil;
import com.intellij.util.indexing.FindSymbolParameters;
import com.lsfusion.lang.classes.LSFClassSet;
import com.lsfusion.lang.psi.declarations.LSFActionOrGlobalPropDeclaration;
import com.lsfusion.lang.psi.indexes.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Predicate;

public class LSFSymbolContributor extends LSFNameContributor {

    @Override
    protected Collection<LSFStringStubIndex> getIndices() {
        List<LSFStringStubIndex> indices = new ArrayList<>();
        indices.add(ClassIndex.getInstance());
        indices.add(ModuleIndex.getInstance());
        indices.add(ExplicitNamespaceIndex.getInstance());
        indices.add(MetaIndex.getInstance());
        indices.add(PropIndex.getInstance());
        indices.add(ActionIndex.getInstance());
        indices.add(FormIndex.getInstance());
        indices.add(GroupIndex.getInstance());
        indices.add(TableIndex.getInstance());
        indices.add(WindowIndex.getInstance());
        indices.add(NavigatorElementIndex.getInstance());
//        indices.add(ComponentIndex.getInstance());
        return indices;
    }

    private static class ActionOrPropFullNavigationItem implements NavigationItem {
        private final String fullName;
        private final NavigationItem decl;

        public ActionOrPropFullNavigationItem(String fullName, LSFActionOrGlobalPropDeclaration decl) {
            this.fullName = fullName;
            this.decl = (NavigationItem) decl;
        }

        @Nullable
        @Override
        public String getName() {
            return fullName;
        }

        @Nullable
        @Override
        public ItemPresentation getPresentation() {
            return decl.getPresentation();
        }

        @Override
        public void navigate(boolean requestFocus) {
            OpenSourceUtil.navigate(requestFocus, decl);
        }

        @Override
        public boolean canNavigate() {
            return decl.canNavigate();
        }

        @Override
        public boolean canNavigateToSource() {
            return decl.canNavigateToSource();
        }
    }

    @Override
    protected Processor<? super String> getProcessor(LSFStringStubIndex index,
                                                     Processor<? super String> processor,
                                                     GlobalSearchScope scope) {

        String pattern = scope.getProject().getUserData(ChooseByNamePopup.CURRENT_SEARCH_PATTERN);

        if (index instanceof ActionOrPropIndex) {
            Predicate<String> matcher = pattern != null ? getMatcher(pattern) : null;
            return (Processor<String>) s -> {
                if (matcher != null && matcher.test(s)) {
                    for (String nameWithParams : getDeclsByNameWithParams(s, scope.getProject()).keySet()) {
                        processor.process(nameWithParams);
                    }
                    return true;
                }
                return true;
            };
        }
        return super.getProcessor(index, processor, scope);
    }

    // A property or an action is listed under its name followed by the classes of its parameters
    private static String getNameWithParams(String name, LSFActionOrGlobalPropDeclaration decl) {
        StringBuilder withParams = new StringBuilder(name);
        List<LSFClassSet> paramClasses = decl.resolveParamClasses();
        if (paramClasses != null) {
            for (LSFClassSet classSet : paramClasses) {
                if (classSet != null) {
                    withParams.append(classSet);
                }
            }
        }
        return withParams.toString();
    }

    private static final Key<CachedValue<Map<String, Map<String, List<LSFActionOrGlobalPropDeclaration>>>>> DECLS_BY_NAME_WITH_PARAMS = Key.create("lsf.symbol.declsByNameWithParams");

    // The properties and the actions of that name, by their name with parameters. The elements of the names a search
    // lists are asked for one name at a time, and a name such as `name` may have hundreds of overloads to tell apart, so
    // the result is kept for the project until its PSI changes. It depends on the PSI alone, so searches that overlap,
    // as a keystroke starts a new one before the last one is over, cannot change what another one gets. Kept softly: a
    // search for a short pattern goes through most of the declarations, and holding them would hold their files' trees
    private Map<String, List<LSFActionOrGlobalPropDeclaration>> getDeclsByNameWithParams(String name, Project project) {
        Map<String, Map<String, List<LSFActionOrGlobalPropDeclaration>>> cache = CachedValuesManager.getManager(project).getCachedValue(project, DECLS_BY_NAME_WITH_PARAMS,
                () -> CachedValueProvider.Result.create(ContainerUtil.createConcurrentSoftValueMap(), PsiModificationTracker.MODIFICATION_COUNT), false);
        Map<String, List<LSFActionOrGlobalPropDeclaration>> decls = cache.get(name);
        if (decls == null) {
            decls = new LinkedHashMap<>();
            GlobalSearchScope scope = GlobalSearchScope.allScope(project);
            for (ActionOrPropIndex<?> index : List.of(PropIndex.getInstance(), ActionIndex.getInstance())) {
                for (LSFActionOrGlobalPropDeclaration decl : getItemsFromIndex(index, name, project, scope)) {
                    decls.computeIfAbsent(getNameWithParams(name, decl), k -> new ArrayList<>()).add(decl);
                }
            }
            Map<String, List<LSFActionOrGlobalPropDeclaration>> computed = cache.putIfAbsent(name, decls);
            if (computed != null) {
                decls = computed;
            }
        }
        return decls;
    }

    // The properties and the actions getProcessor() listed under that name. The name does not show where the classes of
    // the parameters start, so each beginning of it that matches the pattern is looked up as the name of a declaration.
    // The pattern comes with the call, as one instance serves every search of the IDE. It is the pattern the names were
    // listed for: the platform puts it to CURRENT_SEARCH_PATTERN of the project before listing them
    // (DefaultChooseByNameItemProvider.filterElements)
    private List<NavigationItem> getActionsAndPropsWithParams(String name, FindSymbolParameters parameters) {
        Project project = parameters.getProject();
        Predicate<String> matcher = getMatcher(parameters.getCompletePattern());
        List<NavigationItem> items = new ArrayList<>();
        for (int i = 1; i <= name.length(); i++) {
            String declName = name.substring(0, i);
            if (!matcher.test(declName)) {
                continue;
            }
            List<LSFActionOrGlobalPropDeclaration> decls = getDeclsByNameWithParams(declName, project).get(name);
            if (decls != null) {
                for (LSFActionOrGlobalPropDeclaration decl : decls) {
                    items.add(new ActionOrPropFullNavigationItem(name, decl));
                }
            }
        }
        return items;
    }

    @Override
    public void processElementsWithName(@NotNull String name, @NotNull Processor<? super NavigationItem> processor, @NotNull FindSymbolParameters parameters) {
        List<NavigationItem> actionsAndProps = getActionsAndPropsWithParams(name, parameters);
        for (LSFStringStubIndex index : getIndices()) {
            Collection<NavigationItem> items;
            if (index instanceof ActionOrPropIndex && !actionsAndProps.isEmpty()) {
                // they are found in both indices at once, so they go out on one turn, and the name is not looked up as it is
                items = index == PropIndex.getInstance() ? actionsAndProps : Collections.emptyList();
            } else {
                items = getItemsFromIndex(index, name, parameters.getProject(), parameters.getSearchScope());
            }
            for (NavigationItem item : items) {
                processor.process(item);
            }
        }
    }
}
