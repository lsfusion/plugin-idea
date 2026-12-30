package com.lsfusion.mcp;

import com.intellij.find.TextSearchService;
import com.intellij.find.impl.FindInProjectUtil;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Computable;
import com.intellij.openapi.util.Condition;
import com.intellij.openapi.util.Conditions;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiReference;
import com.intellij.psi.SmartPointerManager;
import com.intellij.psi.SmartPsiElementPointer;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.ProjectScope;
import com.intellij.psi.search.PsiSearchScopeUtil;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.util.MergeQuery;
import com.intellij.util.PairProcessor;
import com.intellij.util.Processor;
import com.intellij.util.Query;
import com.intellij.util.containers.ContainerUtil;
import com.lsfusion.lang.LSFFileType;
import com.lsfusion.lang.classes.CustomClassSet;
import com.lsfusion.lang.classes.DataClass;
import com.lsfusion.lang.classes.LSFClassSet;
import com.lsfusion.lang.classes.LSFValueClass;
import com.lsfusion.lang.psi.*;
import com.lsfusion.lang.psi.declarations.*;
import com.lsfusion.lang.psi.extend.LSFExtend;
import com.lsfusion.lang.psi.indexes.LSFStringStubIndex;
import com.lsfusion.lang.psi.references.LSFGlobalReference;
import com.lsfusion.lang.psi.stubs.types.FullNameStubElementType;
import com.lsfusion.lang.psi.stubs.types.GlobalDeclStubElementType;
import com.lsfusion.lang.psi.stubs.types.LSFStubElementTypes;
import com.lsfusion.refactoring.CanonicalNameUtils;
import com.lsfusion.refactoring.PropertyCanonicalNameUtils;
import com.lsfusion.util.BaseUtils;
import com.lsfusion.util.LSFFileUtils;
import com.lsfusion.util.LSFPsiUtils;
import com.lsfusion.util.Pair;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * MCPSearchService: findElements for MCP server consumption.
 * This is a best-effort initial implementation that relies on available indices and resolvers in the plugin.
 * It supports filters: modules, names, elementTypes, excludedElements, and maxSymbols (approximate early-stop).
*/
public class MCPSearchUtils {
    private static final Logger LOG = Logger.getInstance(MCPSearchUtils.class);

    private static final List<LSFMCPDeclaration.ElementType> priorityTypes = BaseUtils.toList(
        LSFMCPDeclaration.ElementType.MODULE,
        LSFMCPDeclaration.ElementType.CLASS,
        LSFMCPDeclaration.ElementType.PROPERTY,
        LSFMCPDeclaration.ElementType.ACTION,
        LSFMCPDeclaration.ElementType.FORM);

    private static final int TYPES = 5; // the priorities of the types (see getPriority)
    private static final int STEPS = 10; // the steps from what the call gives that are told apart, the last one with all beyond it
    private static final int REST = STEPS * TYPES; // added to the priority of what the call does not name (see Filter.isNamed)
    private static final int PRIORITIES = 2 * REST; // 1 is the highest

    private static int getPriority(LSFMCPDeclaration.ElementType type) {
        if (type == null) return 5;
        switch (type) {
            case MODULE:
            case CLASS:
                return 1;
            case PROPERTY:
                return 2;
            case ACTION:
                return 3;
            case FORM:
                return 4;
            default:
                return 5;
        }
    }

    public static final int DEFAULT_MAX_SYMBOLS = 200_000; // fail-safe
    public static final int DEFAULT_MIN_SYMBOLS = 1_000; // fail-safe
    public static final int DEFAULT_TIMEOUT_SECS = 10; // default 10 seconds
    // A larger timeoutSeconds is lowered to it, not rejected: a client that aborts a long call leaves the agent with
    // nothing, not even what the search has found by then. Many clients abort a call after 60 s (Claude Code over HTTP,
    // Cursor CLI, the MCP SDK default), and several after 30 s; the answer comes by this deadline, so 25 keeps a few
    // seconds of the shorter limit for the work outside the timer
    public static final int MAX_TIMEOUT_SECS = 25;

    // How often the search checks whether the caller has given up on the call
    private static final long CANCEL_POLL_MILLIS = 100;

    private static final class SelectedStatement {
        private final @NotNull LSFMCPDeclaration decl;
        private final @NotNull List<LSFMCPStatement> withExtends;
        private final @NotNull JSONObject json;
        private final int jsonSize; // without the extends: they get the room that all the selected statements leave
        private final int priority;

        // extendsScope is `scope`, not narrowed by `modules` (see Filter)
        // sizeLimit - the room left in maxSymbols: the extends past it never fit, so the json is built without them
        private SelectedStatement(@NotNull LSFMCPDeclaration decl, GlobalSearchScope extendsScope, int sizeLimit, int priority) {
            this.decl = decl;
            this.withExtends = getElementWithExtends(decl, extendsScope);
            this.json = getJsonFromStatement(decl, withExtends, 1, sizeLimit);
            this.jsonSize = cutExtends(this.json, 0).toString().length();
            this.priority = priority;
        }

        private int getExtendsTotal() {
            return withExtends.size() - 1;
        }

        // The json with the first maxExtends of the extends only, and with their number if there are more
        private JSONObject cutExtends(JSONObject json, int maxExtends) {
            if (getExtendsTotal() <= maxExtends)
                return json;
            JSONObject cut = new JSONObject(json, JSONObject.getNames(json)).put("extendsTotal", getExtendsTotal());
            JSONArray extend = (JSONArray) cut.remove("extends");
            for (int i = 0; extend != null && i < Math.min(maxExtends, extend.length()); i++)
                cut.append("extends", extend.get(i));
            return cut;
        }

        // write actions run during the search (see readAction), so the statement may have changed since it was selected
        private boolean isValid() {
            if (!decl.isValid()) return false;
            for (LSFMCPStatement statement : withExtends)
                if (!statement.isValid()) return false;
            return true;
        }
    }

    /**
     * Main entry: executes search based on provided JSON query.
     * Expected structure (simplified):
     * {
     *   modules: "ModuleA, ModuleB", // optional, CSV; filter results by these modules
     *   scope: "project" | "project and libraries" | "modules", // optional; SearchScope concept from IDEA
     *     // omitted scope or "project and libraries" -> allScope (includes libraries)
     *     // scope=project -> projectOnly scope (excludes libraries)
     *     // otherwise, scope can be a CSV list of IDEA module names (e.g. "my-idea-module1,my-idea-module2")
     *   requiredModules: true, // optional (default: true); if true, include REQUIRE-d modules for modules in `modules`
     *   names: "cust,Order", // optional, CSV; filters by element name
     *   contains: "(?i)cust.*", // optional, CSV; filters by element code
     *   elementTypes: "class,property,action", // optional, CSV
     *   classes: "MyNS.MyClass, MyOtherNS.OtherClass", // optional, CSV canonical names
     *   relatedElements: "property:MyNS.myProp[MyNS.MyClass], MyModule(10:5)", // optional, CSV
     *   relatedDirection: "both" | "uses" | "used", // optional, applies to ALL relatedElements (default: both)
     *   moreFilters: [ { ... }, { ... } ], // optional: additional filter objects, or their JSON text; results are merged (OR)
     *   maxSymbols: 100000 // approximate cap for total result code length
     * }
     * A CSV field may also be a list of strings, read as the comma-joined string; any other shape of a CSV field or
     * of moreFilters fails the query with an InvalidQueryException naming the field. A name in scope / modules /
     * classes / relatedElements (of any filter object) that does not resolve fails the query with an
     * InvalidQueryException naming it.
     * callCancelled - whether the caller has given up on the call: the search then stops and a CancellationException
     * is thrown.
     */
    public static JSONObject findElements(@NotNull Project project, @NotNull JSONObject query, @NotNull BooleanSupplier callCancelled) {
        // Parse everything
        int maxSymbols = Math.max(1, query.optInt("maxSymbols", DEFAULT_MAX_SYMBOLS));
        int minSymbols = Math.max(0, query.optInt("minSymbols", DEFAULT_MIN_SYMBOLS));

        // Timeout parsing simplified: only timeoutSeconds is supported; default to 10s
        int sec = query.optInt("timeoutSeconds", DEFAULT_TIMEOUT_SECS);
        final long timeoutMillis = (long) Math.min(MAX_TIMEOUT_SECS, Math.max(1, sec)) * 1000L;

        // Allocate 90% of timeout for the search stage and 10% for post-processing (expand / minSymbols fill).
        // Do NOT sprinkle timeout checks through the search loops: keep the search logic as-is and only bound it
        // by executor termination time.
        // Both deadlines count from the start of the call, parsing the query included
        final long startMillis = System.currentTimeMillis();
        final long searchDeadlineMillis = startMillis + Math.max(1L, (timeoutMillis * 9L) / 10L);
        final long deadlineMillis = startMillis + timeoutMillis;
        final BooleanSupplier stopPostProcessing = () -> isTimedOut(deadlineMillis) || callCancelled.getAsBoolean();

        SearchState state = new SearchState(maxSymbols);
        List<String> errors = Collections.synchronizedList(new ArrayList<>());
        AtomicBoolean timeoutHit = new AtomicBoolean(false);

        List<Filter> filters = searchElements(project, query, state, searchDeadlineMillis, callCancelled, timeoutHit, errors);
        checkCallCancelled(callCancelled);

        // Taken before the statements are: what a traversal has passed by the time it tells so is among them then
        String relatedCut = state.related.getCut();
        List<SelectedStatement> bestStatements = sortAndTruncate(state);
        int maxExtends = getMaxExtends(bestStatements, maxSymbols);
        JSONArray best = new JSONArray(ContainerUtil.map(bestStatements, st -> st.cutExtends(st.json, maxExtends)));
        boolean cut = state.isCut() || ContainerUtil.exists(bestStatements, st -> st.getExtendsTotal() > maxExtends);

        int bestTotal = best.toString().length();

        // 1) First, try to expand shortCode for the selected set under maxSymbols.
        if (bestTotal < maxSymbols) {
            try {
                JSONArray expanded = tryExpandShortCodeUntilBudget(bestStatements, maxExtends, maxSymbols, stopPostProcessing);
                if (expanded != null) {
                    best = expanded;
                    bestTotal = expanded.toString().length();
                }
            } catch (Throwable t) {
                handleError(t, "Error expanding short code", errors);
            }
        }

        final AtomicBoolean nonMatchingStatementsAdded = new AtomicBoolean(false);
        // 2) If still below minSymbols, append neighboring declarations (in-file PSI order) with full code.
        // Not when the answer is empty: there are no neighbors then, only unrelated declarations of the scope, and the
        // caller would take them for an answer instead of learning that nothing matches.
        // Not when the answer is cut either: it is small because what matched did not fit, not because little matched,
        // and the meta, a single reason, has to say that rather than that elements were added.
        if (!timeoutHit.get() && !bestStatements.isEmpty() && !cut && minSymbols > 0 && bestTotal < minSymbols && bestTotal < maxSymbols) {
            try {
                // Neighbor fill ignores the original filter predicate by design; report this to the caller.
                fillNeighborsUntilMinSymbols(bestStatements, best, bestTotal,
                        GlobalSearchScope.union(ContainerUtil.map(filters, Filter::searchScope)),
                        GlobalSearchScope.union(ContainerUtil.map(filters, Filter::baseScope)),
                        minSymbols, maxSymbols, stopPostProcessing, nonMatchingStatementsAdded);
            } catch (Throwable t) {
                handleError(t, "Error filling neighbors", errors);
            }
        }
        checkCallCancelled(callCancelled);

        // A cut answer looks the same as one for a query that matches only what is in it, an answer left empty by the
        // cut as one for a query nothing matches: the meta tells them apart
        String meta = getMetaReason(timeoutHit.get(), cut || best.toString().length() >= maxSymbols, nonMatchingStatementsAdded.get(), relatedCut);
        return assembleResult(best, meta, errors);
    }

    // A query that cannot be applied as given: the caller's mistake, not an internal error
    static final class InvalidQueryException extends IllegalArgumentException {
        InvalidQueryException(String message) {
            super(message);
        }
    }

    private static void checkCallCancelled(@NotNull BooleanSupplier callCancelled) {
        if (callCancelled.getAsBoolean())
            throw new CancellationException("The caller has given up on the call");
    }

    private static @NotNull List<Filter> searchElements(@NotNull Project project, @NotNull JSONObject query, SearchState state, long searchDeadlineMillis, BooleanSupplier callCancelled, AtomicBoolean timeoutHit, List<String> errors) {
        // An invalid query fails before the executor is created: after a throw nothing would shut it down, and the
        // tasks of the filters before the invalid one would keep running
        List<String> problems = new ArrayList<>();
        List<Filter> filters = new ArrayList<>();
        filters.add(parseFilter(project, query, "", problems));
        JSONArray moreFilters = parseMoreFilters(query.opt("moreFilters"));
        for (int i = 0; i < moreFilters.length(); i++) {
            if (!(moreFilters.get(i) instanceof JSONObject moreFilter))
                throw new InvalidQueryException("`moreFilters[" + i + "]`: expected a filter object, got " + describeJsonValue(moreFilters.get(i)));
            filters.add(parseFilter(project, moreFilter, "moreFilters[" + i + "].", problems));
        }
        if (!problems.isEmpty())
            throw new InvalidQueryException("Unresolved names in filters:\n" + String.join("\n", problems));

        // Build iterations: run all applicable types simultaneously with in-iteration filtering

        // Executor and dynamic scheduling support
        ExecutorService exec = createPriorityExecutor(Math.min(6, Math.max(1, Runtime.getRuntime().availableProcessors() - 1)));
        // Tasks run under this indicator: PSI / search code reacts to its cancellation (checkCanceled),
        // while it ignores the Thread.interrupt() from exec.shutdownNow()
        ProgressIndicator indicator = new EmptyProgressIndicator();
        Runnable awaitAll = createAwaitAll(exec, searchDeadlineMillis, callCancelled, timeoutHit, state.stopRequested, indicator);
        // helper to submit tasks with accounting
        TaskSubmitter submit = createSubmit(exec, state, errors, indicator);

        for (Filter filter : filters)
            run(project, filter, state, submit);
        state.allSubmitted();

        // Wait for all tasks to complete (but keep a reserve for post-processing)
        awaitAll.run();

        return filters;
    }

    private static List<SelectedStatement> sortAndTruncate(SearchState state) {
        int currentTotalSymbols = 0;
        List<SelectedStatement> best = new ArrayList<>();

        // a task the search has stopped may still be adding a statement (exec.shutdownNow() does not wait for it)
        synchronized (state) {
            List<SelectedStatement> statements = new ArrayList<>(state.selected.values());
            statements.sort(Comparator.comparingInt(selSt -> selSt.priority)); // those of one priority stay in the order they were found
            for (SelectedStatement selSt : statements) {
                currentTotalSymbols += selSt.jsonSize;
                if (currentTotalSymbols > state.maxSymbols)
                    return best;

                best.add(selSt);
            }
        }
        return best;
    }

    // The greatest limit of the extends, the same for each statement, that the statements fit into maxSymbols with, as in
    // the server's tool of the same name. Without the extends they do (see sortAndTruncate)
    private static int getMaxExtends(List<SelectedStatement> statements, int maxSymbols) {
        int fits = 0, over = statements.stream().mapToInt(SelectedStatement::getExtendsTotal).max().orElse(0) + 1;
        for (int limit = over - 1; over - fits > 1; limit = (fits + over) / 2) { // all of them first
            int maxExtends = limit;
            if (statements.stream().mapToInt(st -> st.cutExtends(st.json, maxExtends).toString().length()).sum() <= maxSymbols)
                fits = limit;
            else
                over = limit;
        }
        return fits;
    }

    private static String getMetaReason(boolean timeoutHit, boolean maxSymbolsHit, boolean nonMatchingAdded, @Nullable String relatedCut) {
        // Single-line meta reason (exactly one string).
        // Priority: timeout > maxSymbols > nonMatching elements added.
        if (timeoutHit) {
            // A usage search tells how far it got; what it found is not all in the answer if maxSymbols is hit as well
            return "too long - timeout hit" + (relatedCut == null ? "" : ": " + relatedCut + (maxSymbolsHit ? "; max symbols hit too" : ""));
        } else if (maxSymbolsHit) {
            return "too large - max symbols hit";
        } else if (nonMatchingAdded) {
            return "too small - non matching elements added";
        }
        return null;
    }

    private static JSONObject assembleResult(JSONArray items, String meta, List<String> errors) {
        JSONObject resultObject = new JSONObject()
                .put("items", items);
        if (meta != null)
            resultObject.put("meta", meta);
        if (!errors.isEmpty()) {
            resultObject.put("errors", new JSONArray(new LinkedHashSet<>(errors)));
        }
        return resultObject;
    }

    // Takes a statement the search has reached, with the steps to it from what the call gives; false stops the search
    private static PairProcessor<LSFMCPDeclaration, Integer> createSearchProcessor(SearchState state, Filter filter) {
        // Per filter object: a statement another filter object rejected can match this one, or go higher by it. With the
        // steps: a statement reached again by fewer of them is processed again
        Map<LSFMCPDeclaration, Integer> seen = new ConcurrentHashMap<>();
        return (st, steps) -> {
            if (state.stopRequested.get()) {
                return false;
            }
            assert getStatement(st) == st; // is not extend
            Integer seenSteps = seen.get(st);
            if (seenSteps != null && seenSteps <= steps)
                return true; // already processed

            Integer classSteps = matchesFilters(st, filter) ? getClassSteps(st, filter) : null;
            if (classSteps != null) {
                // the nearest to what the call gives go first, the equally near ones by type
                int p = (filter.isNamed(st) ? 0 : REST) + Math.min(steps + classSteps, STEPS - 1) * TYPES + getPriority(st.getMCPType());
                int room = state.room(p);
                if (room > 0 && !state.isSelected(st, p)) // else it is there already, or nothing of this priority fits into maxSymbols any more
                    state.add(new SelectedStatement(st, filter.baseScope(), room, p));
            }
            seen.merge(st, steps, Math::min); // only now: a task may be stopped or restarted before it, and another one has to process st then
            return true; // continue search
        };
    }

    private static Runnable createAwaitAll(ExecutorService exec, long searchDeadlineMillis, BooleanSupplier callCancelled, AtomicBoolean timeoutHit, AtomicBoolean stopRequested, ProgressIndicator indicator) {
        return () -> {
            try {
                exec.shutdown();
                try {
                    // Reserve time for post-processing by waiting only until the search deadline, in slices: the
                    // caller may give up on the call before it
                    while (!callCancelled.getAsBoolean()) {
                        long remaining = searchDeadlineMillis - System.currentTimeMillis();
                        if (remaining <= 0) {
                            timeoutHit.set(true);
                            break;
                        }
                        if (exec.awaitTermination(Math.min(CANCEL_POLL_MILLIS, remaining), TimeUnit.MILLISECONDS))
                            break;
                    }
                } catch (InterruptedException ie) {
                    // Requested: treat interruption of awaitTermination as a timeout hit.
                    timeoutHit.set(true);
                    Thread.currentThread().interrupt();
                }
            } finally {
                stopRequested.set(true);
                indicator.cancel();
                exec.shutdownNow();
            }
        };
    }

    private static TaskSubmitter createSubmit(ExecutorService exec, SearchState state, List<String> errors, ProgressIndicator indicator) {
        return (priority, r) -> {
            state.pendingTasksByPriority[priority].incrementAndGet();
            exec.execute(new PriorityTask(priority, () -> {
                try {
                    ProgressManager.getInstance().executeProcessUnderProgress(r, indicator);
                } catch (ProcessCanceledException e) {
                    // search budget timeout / explicit stop cancelled the indicator (see createAwaitAll);
                    // this is the top of our own executor task, so there is nobody to rethrow to
                } catch (Throwable t) {
                    // exec.shutdownNow() (search budget timeout / explicit stop, see createAwaitAll) interrupts
                    // in-flight tasks; the platform's concurrent PSI search surfaces that as a wrapped
                    // InterruptedException rather than ProcessCanceledException. That's expected cancellation,
                    // not a real failure, so don't log it as an error.
                    if (!isInterruption(t)) {
                        handleError(t, "Error executing MCP search task", errors);
                    }
                } finally {
                    state.pendingTasksByPriority[priority].decrementAndGet();
                    state.checkAllPBetterDone();
                }
            }));
        };
    }

    // Search tasks may run for a long time, and a long blocking read action delays every write action (VFS refresh,
    // for example), with the EDT stuck behind that pending write action. A non-blocking read action is cancelled by
    // a write action and restarted after it, so the tasks must tolerate repeating: statements are deduplicated by
    // `seen` and the related traversal by its visited marks, so a restart mostly skips the work already done.
    // inSmartMode: the change that caused the restart can also start indexing, and indices are unavailable then.
    private static void readAction(Project project, Runnable r) {
        readAction(project, () -> {
            r.run();
            return null;
        });
    }

    private static <T> T readAction(Project project, Callable<T> c) {
        return ReadAction.nonBlocking(c).inSmartMode(project).executeSynchronously();
    }

    // Query targets (filter classes / related elements) are used in many later read actions with write actions in
    // between, and PSI kept from an earlier read action can be invalidated by them. So the targets are stored as smart
    // pointers created in the same read action that resolves them, and restored inside each read action using them.
    private static final class QueryTargets {
        final List<SmartPsiElementPointer<LSFClassDeclaration>> classes;
        final List<SmartPsiElementPointer<LSFMCPDeclaration>> related;
        final Direction relatedDirection;

        QueryTargets(Set<LSFClassDeclaration> classes, Set<LSFMCPDeclaration> related, Direction relatedDirection) {
            this.classes = ContainerUtil.map(classes, SmartPointerManager::createPointer);
            this.related = ContainerUtil.map(related, SmartPointerManager::createPointer);
            this.relatedDirection = relatedDirection;
        }

        // null if there is no classes filter (empty if all its classes are gone)
        @Nullable Set<LSFClassDeclaration> getClasses() {
            if (classes.isEmpty()) return null;
            Set<LSFClassDeclaration> result = new HashSet<>();
            for (SmartPsiElementPointer<LSFClassDeclaration> pointer : classes) {
                LSFClassDeclaration cls = pointer.getElement();
                if (cls != null)
                    result.add(cls);
            }
            return result;
        }
    }

    // The kinds of global declarations, each in an index by its name, whose names a statement of the type has (see
    // LSFMCPDeclaration.getNameDeclarations): its own kind and the ones the grammar puts inside it - a module's NAMESPACE,
    // a property's AGGR parameters and AGGR and NONULL events, and every kind in a META declaration
    private static List<GlobalDeclStubElementType<?, ?>> getNameDeclTypes(LSFMCPDeclaration.ElementType type) {
        return switch (type) {
            case MODULE -> List.of(LSFStubElementTypes.MODULE, LSFStubElementTypes.EXPLICIT_NAMESPACE);
            case PROPERTY -> List.of(LSFStubElementTypes.STATEMENTPROP, LSFStubElementTypes.AGGRPARAMPROP, LSFStubElementTypes.BASEEVENTACTION);
            case META -> List.of(LSFStubElementTypes.MODULE, LSFStubElementTypes.EXPLICIT_NAMESPACE, LSFStubElementTypes.CLASS, LSFStubElementTypes.GROUP,
                    LSFStubElementTypes.STATEMENTPROP, LSFStubElementTypes.AGGRPARAMPROP, LSFStubElementTypes.STATEMENTACTION, LSFStubElementTypes.BASEEVENTACTION,
                    LSFStubElementTypes.FORM, LSFStubElementTypes.NAVIGATORELEMENT, LSFStubElementTypes.META, LSFStubElementTypes.WINDOW, LSFStubElementTypes.TABLE);
            default -> List.of(type.stubType);
        };
    }

    // Without names, every declaration of the type is loaded, and processing it loads its file. With names, only the
    // declarations whose name matches are loaded, from the index of each kind a statement of the type takes names from
    private static boolean submitTypeTasks(Project project, GlobalSearchScope searchScope, Set<LSFMCPDeclaration.ElementType> elementTypes, List<NameFilter> nameFilters, Processor<LSFMCPDeclaration> processor, TaskSubmitter submit) {
        boolean typesFullyStreamable = !elementTypes.isEmpty();
        for (LSFMCPDeclaration.ElementType et : elementTypes.isEmpty() ? priorityTypes : (Collection<LSFMCPDeclaration.ElementType>) elementTypes) {
            GlobalDeclStubElementType<?, ?> stubType = et.stubType;
            if (stubType != null) { // only index-backed types
                submit.submit(getPriority(et), () -> readAction(project, () -> {
                    for (GlobalDeclStubElementType<?, ?> declType : nameFilters.isEmpty() ? List.of(stubType) : getNameDeclTypes(et)) {
                        LSFStringStubIndex<? extends LSFGlobalDeclaration> index = declType.getGlobalIndex();
                        for (String key : index.getAllKeys(project)) {
                            if (!nameFilters.isEmpty() && !ContainerUtil.exists(nameFilters, f -> f.matches(key)))
                                continue;
                            if (declType == stubType) {
                                for (LSFGlobalDeclaration<?, ?> it : LSFGlobalResolver.getItemsFromIndex(index, key, project, searchScope, LSFLocalSearchScope.GLOBAL)) {
                                    if (!processStatement(it, processor))
                                        return; // stop this iteration
                                }
                            } else {
                                // inside a META declaration too: it names that META statement
                                for (LSFGlobalDeclaration<?, ?> it : index.getElements(key, project, searchScope)) {
                                    LSFMCPDeclaration statement = getStatementOfType(it, et);
                                    if (statement != null && !processor.process(statement))
                                        return;
                                }
                            }
                        }
                    }
                }));
            } else {
                typesFullyStreamable = false;
            }
        }
        return typesFullyStreamable;
    }

    // An event can be given a name: WHEN name = ..., CONSTRAINT name = ..., ON name ..., AGGR name = Cls WHERE ...
    // The name is in the index of the actions, and it is a name of the statement the event is written in.
    // submitTypeTasks looks for it only in a property and in a META declaration (see getNameDeclTypes).
    // This task finds the statements of the other types:
    // - an event or a constraint: they have no index, and the names of events are the only names they can have;
    // - a form, an action or another statement with an expression, where the event comes with [AGGR name = Cls WHERE ...]
    private static void submitBaseEventNameTask(Project project, GlobalSearchScope searchScope, Set<LSFMCPDeclaration.ElementType> types, List<NameFilter> nameFilters, Processor<LSFMCPDeclaration> processor, TaskSubmitter submit) {
        LSFStringStubIndex<? extends LSFGlobalDeclaration> index = LSFStubElementTypes.BASEEVENTACTION.getGlobalIndex();
        boolean notIndexed = ContainerUtil.exists(types, et -> et.stubType == null);
        submit.submit(5, () -> readAction(project, () -> {
            for (String key : index.getAllKeys(project)) {
                if (!ContainerUtil.exists(nameFilters, f -> f.matches(key)))
                    continue;
                for (LSFGlobalDeclaration<?, ?> it : index.getElements(key, project, searchScope)) {
                    if (!(it instanceof LSFBaseEventActionDeclaration))
                        continue; // an action
                    // told without loading the file: the statement is not asked for, or the task of its type reaches it
                    LSFMCPDeclaration statement = getStubStatement(it);
                    LSFMCPDeclaration.ElementType type = statement == null ? null : statement.getMCPType();
                    if (type == null || type.stubType == null ? !notIndexed : !types.contains(type) || getNameDeclTypes(type).contains(LSFStubElementTypes.BASEEVENTACTION))
                        continue;
                    if (!processStatement((PsiElement) it, processor))
                        return;
                }
            }
        }));
    }

    // The statement getMCPDeclaration finds around a declaration, but through the stub tree while the file is not
    // loaded. Only stubbed elements are seen then: a statement of a type with an index is one, of a type without is not
    private static @Nullable LSFMCPDeclaration getStubStatement(PsiElement decl) {
        LSFMCPDeclaration statement = null;
        for (PsiElement element = decl; element != null && !(element instanceof PsiFile); element = PsiTreeUtil.getStubOrPsiParent(element)) {
            if (element instanceof LSFMetaDeclaration meta) // the statement of everything inside it
                return meta;
            if (statement == null && element instanceof LSFMCPDeclaration nearest)
                statement = nearest;
        }
        return statement;
    }

    // That statement if it is of the type: most of the declarations of another kind are in statements of other types
    // (events, for example), and the statements they name (see getNameDeclTypes) are stubbed
    private static @Nullable LSFMCPDeclaration getStatementOfType(PsiElement decl, LSFMCPDeclaration.ElementType type) {
        LSFMCPDeclaration statement = getStubStatement(decl);
        return statement != null && statement.getMCPType() == type ? statement : null;
    }

    private static boolean submitClassTasks(Project project, GlobalSearchScope searchScope, QueryTargets targets, Processor<LSFMCPDeclaration> processor, TaskSubmitter submit, boolean onlyPropertiesClassesActions) {
        for (SmartPsiElementPointer<LSFClassDeclaration> classPointer : targets.classes) {
            submit.submit(1, () -> readAction(project, () -> {
                LSFClassDeclaration targetClass = classPointer.getElement();
                if (targetClass == null) return;
                for (LSFValueClass vc : CustomClassSet.getClassParentsRecursively(targetClass)) {
                    if (vc instanceof LSFClassDeclaration cls && !processStatement(cls, processor)) return; // early stop
                }
                // actually declarations
                for (PsiElement item : LSFPsiUtils.getPropertiesApplicableToClass(targetClass, project, searchScope, LSFLocalSearchScope.GLOBAL, true, true)) {
                    if (!processStatement(item, processor)) return; // early stop for this task
                }
                for (PsiElement item : LSFPsiUtils.getActionsApplicableToClass(targetClass, project, searchScope, LSFLocalSearchScope.GLOBAL, true, true)) {
                    if (!processStatement(item, processor)) return; // early stop for this task
                }
                if (!onlyPropertiesClassesActions) {
                    for (LSFMCPDeclaration item : nextUsed(getStatement(targetClass), searchScope))
                        if (!processor.process(item)) return;
                }
            }));
        }
        return !targets.classes.isEmpty();
    }

    // A statement is related to an element if it is reached from the element along the `uses` references only, or along
    // the `used` ones only, so `both` runs the two traversals. What a traversal reaches is the result, no statement
    // is checked against the elements afterwards: that check runs the traversal backwards, and along `used` - a search
    // for references per statement - it costs far more than the forward run.
    private static void submitRelatedTasks(Project project, Filter filter, PairProcessor<LSFMCPDeclaration, Integer> processor, TaskSubmitter submit, RelatedProgress progress) {
        QueryTargets targets = filter.targets();
        if (targets.relatedDirection != Direction.USED) {
            Traversal uses = progress.start(targets.related);
            submit.submit(1, () -> streamRelated(project, uses, cur -> nextUses(cur, filter.baseScope()), processor)); // read actions per node inside
        }
        if (targets.relatedDirection == Direction.USES)
            return;

        Traversal used = progress.start(targets.related);
        if (filter.searchScope() == filter.baseScope()) { // no `modules` (see Filter)
            submit.submit(1, () -> streamRelated(project, used, cur -> nextUsed(cur, filter.baseScope()), processor));
            return;
        }

        // With `modules`, each statement on a `used` path from a related element to a statement of `modules` is used by
        // that statement, directly or not. So a forward run from the statements of `modules`, which is cheap (references
        // are resolved, not searched), passes all such paths. It records the reverse of each step, and the `used` result
        // is what reaches a related element along these records, instead of a traversal searching references, which
        // per statement costs far more and, for a widely used element, goes through most of a large project. The two
        // differ where the search accepts a reference that resolves to another element (an overload, for example): such
        // a step is not made. The result is kept up to date as the run goes, not computed after it: with many modules
        // the run is long, and what it has found by the deadline is answered. A statement is passed on
        // again when a shorter way to it is found.
        Set<LSFMCPDeclaration> collected = Collections.newSetFromMap(new ConcurrentHashMap<>()); // the statements run from
        UsedReach reach = new UsedReach();
        Processor<LSFMCPDeclaration> usedProcessor = st -> processor.process(st, reach.getSteps(st));
        // The related elements are reached before the run, so that it passes on what it finds from the start (the
        // executor takes the tasks of a priority in the order they are submitted); reached later, they would only find
        // more at once
        submit.submit(1, () -> {
            Deque<LSFMCPDeclaration> found = new ArrayDeque<>();
            readAction(project, () -> {
                for (SmartPsiElementPointer<LSFMCPDeclaration> start : targets.related) {
                    LSFMCPDeclaration decl = start.getElement();
                    if (decl != null)
                        reach.reach(decl, 0, found);
                }
                processFound(found, usedProcessor);
            });
        });
        List<SmartPsiElementPointer<LSFFile>> filePointers = ApplicationManager.getApplication().runReadAction((Computable<List<SmartPsiElementPointer<LSFFile>>>) () ->
                ContainerUtil.map(LSFFileUtils.getLsfFiles(filter.searchScope()), file -> SmartPointerManager.createPointer(file)));
        // Until the run ends, any usage of any related element can be missing
        AtomicInteger filesLeft = new AtomicInteger(filePointers.size());
        progress.files.addAndGet(filePointers.size());
        for (SmartPsiElementPointer<LSFFile> filePointer : filePointers) {
            submit.submit(1, () -> {
                List<SmartPsiElementPointer<LSFMCPDeclaration>> statements = readAction(project, () -> {
                    LSFFile file = filePointer.getElement();
                    return file == null ? Collections.<SmartPsiElementPointer<LSFMCPDeclaration>>emptyList()
                            : ContainerUtil.map(LSFMCPDeclaration.getMCPDeclarations(file), st -> SmartPointerManager.createPointer(st));
                });
                for (SmartPsiElementPointer<LSFMCPDeclaration> statement : statements)
                    if (!collectUses(project, statement, filter.baseScope(), collected, reach, usedProcessor))
                        return;
                progress.filesDone.incrementAndGet();
                if (filesLeft.decrementAndGet() == 0) {
                    used.direct.set(used.starts.size());
                    used.finished = true;
                }
            });
        }
    }

    // The reversed steps of the forward run (see submitRelatedTasks), and the statements reaching a related element along
    // them, kept up to date as the steps are recorded. A restarted or concurrent run of a statement records the same
    // steps again, which changes nothing.
    private static final class UsedReach {
        private final Map<LSFMCPDeclaration, Set<LSFMCPDeclaration>> usedBy = new HashMap<>();
        private final Map<LSFMCPDeclaration, Integer> reached = new HashMap<>(); // with the steps

        synchronized int getSteps(LSFMCPDeclaration decl) {
            return reached.get(decl);
        }

        // user uses used; adds to `found` the statements reaching a related element from now on, or by fewer steps
        synchronized void step(LSFMCPDeclaration used, LSFMCPDeclaration user, Collection<LSFMCPDeclaration> found) {
            usedBy.computeIfAbsent(used, k -> new HashSet<>()).add(user);
            Integer steps = reached.get(used);
            if (steps != null)
                reach(user, steps + 1, found);
        }

        synchronized void reach(LSFMCPDeclaration decl, int declSteps, Collection<LSFMCPDeclaration> found) {
            Deque<LSFMCPDeclaration> dq = new ArrayDeque<>();
            dq.add(decl);
            for (int steps = declSteps; !dq.isEmpty(); steps++) {
                int curSteps = Math.min(steps, STEPS - 1); // more are not told apart, so fewer of them change nothing
                for (int left = dq.size(); left > 0; left--) { // those as many steps from `decl`
                    LSFMCPDeclaration cur = dq.removeFirst();
                    if (curSteps < reached.getOrDefault(cur, STEPS)) {
                        reached.put(cur, curSteps);
                        found.add(cur);
                        dq.addAll(usedBy.getOrDefault(cur, Collections.emptySet()));
                    }
                }
            }
        }
    }

    // Passes the found statements to `out`, each removed only once passed: `found` is kept outside the read action, which
    // may be restarted, while UsedReach reports a statement once. A statement found by an earlier read action may be gone.
    private static boolean processFound(Deque<LSFMCPDeclaration> found, Processor<LSFMCPDeclaration> out) {
        while (!found.isEmpty()) {
            LSFMCPDeclaration decl = found.peekFirst();
            if (decl.isValid() && !out.process(decl))
                return false;
            found.removeFirst();
        }
        return true;
    }

    // Forward run from `start`, adding the statements it runs from to `collected` and its steps to `reach`, and passing
    // to `out` what reaches a related element by them. Returns false if `out` stops the search.
    private static boolean collectUses(Project project, SmartPsiElementPointer<LSFMCPDeclaration> start, GlobalSearchScope scope, Set<LSFMCPDeclaration> collected, UsedReach reach, Processor<LSFMCPDeclaration> out) {
        Deque<SmartPsiElementPointer<LSFMCPDeclaration>> dq = new ArrayDeque<>();
        dq.add(start);
        Deque<LSFMCPDeclaration> found = new ArrayDeque<>();
        while (!dq.isEmpty()) {
            SmartPsiElementPointer<LSFMCPDeclaration> curPointer = dq.removeFirst();
            RelatedStep step = readAction(project, () -> {
                LSFMCPDeclaration cur = curPointer.getElement();
                RelatedStep result = RelatedStep.SKIP;
                if (cur != null && !collected.contains(cur)) {
                    List<SmartPsiElementPointer<LSFMCPDeclaration>> next = new ArrayList<>();
                    for (LSFMCPDeclaration neighbor : nextUses(cur, scope)) {
                        reach.step(neighbor, cur, found);
                        if (!collected.contains(neighbor))
                            next.add(SmartPointerManager.createPointer(neighbor));
                    }
                    result = new RelatedStep(cur, next);
                }
                // with what a cancelled read action found, even if cur has been run from since
                return processFound(found, out) ? result : null;
            });
            if (step == null)
                return false;
            if (step.decl() != null && collected.add(step.decl()))
                dq.addAll(step.next());
        }
        return true;
    }

    private static void submitFileTasks(Project project, GlobalSearchScope searchScope, Processor<LSFMCPDeclaration> processor, TaskSubmitter submit) {
        // pointers, since the files are used in later read actions (see QueryTargets)
        List<SmartPsiElementPointer<LSFFile>> filePointers = ApplicationManager.getApplication().runReadAction((Computable<List<SmartPsiElementPointer<LSFFile>>>) () ->
                ContainerUtil.map(LSFFileUtils.getLsfFiles(searchScope), file -> SmartPointerManager.createPointer(file)));
        for (SmartPsiElementPointer<LSFFile> filePointer : filePointers) {
            submit.submit(5, () -> readAction(project, () -> {
                LSFFile lsfFile = filePointer.getElement();
                if (lsfFile == null) return;
                for (LSFMCPDeclaration st : LSFMCPDeclaration.getMCPDeclarations(lsfFile)) {
                    if (!processor.process(st)) break;
                }
            }));
        }
    }

    // What the modules of givenScope declare or extend
    private static void submitGivenTask(Project project, GlobalSearchScope givenScope, Processor<LSFMCPDeclaration> processor, TaskSubmitter submit) {
        submit.submit(1, () -> readAction(project, () -> {
            for (LSFFile file : LSFFileUtils.getLsfFiles(givenScope))
                for (LSFMCPStatement st : PsiTreeUtil.findChildrenOfType(file, LSFMCPStatement.class))
                    if (!processStatement(st, processor)) return;
        }));
    }

    // A statement matches `contains` if its text or the text of one of its extensions does (see matchesCode), so it is
    // enough to go through the statements whose own text matches, the extensions among them. Their files are found
    // without parsing: a match has the plain texts of its filter in it (see getPlainTexts), and the IDE's index of
    // trigrams gives the files that can have a text. A file that index does not cover, and every file when a filter
    // has no text to look up, is read
    private static void submitCodeTasks(Project project, GlobalSearchScope searchScope, List<NameFilter> filters, Processor<LSFMCPDeclaration> processor, TaskSubmitter submit) {
        List<List<String>> plainTexts = ContainerUtil.map(filters, filter -> getPlainTexts(project, filter));
        // pointers, since the files are used in later read actions (see QueryTargets)
        List<SmartPsiElementPointer<LSFFile>> filePointers = readAction(project, () -> {
            Set<VirtualFile> indexed = getFilesWithPlainTexts(searchScope, plainTexts);
            TextSearchService textSearch = TextSearchService.getInstance();
            List<SmartPsiElementPointer<LSFFile>> pointers = new ArrayList<>();
            for (LSFFile file : LSFFileUtils.getLsfFiles(searchScope)) {
                VirtualFile virtualFile = file.getVirtualFile();
                if (indexed == null || indexed.contains(virtualFile) || !textSearch.isInSearchableScope(virtualFile, project))
                    pointers.add(SmartPointerManager.createPointer(file));
            }
            return pointers;
        });
        for (SmartPsiElementPointer<LSFFile> filePointer : filePointers) {
            submit.submit(5, () -> readAction(project, () -> {
                LSFFile file = filePointer.getElement();
                if (file == null) return;
                // the index tells that the file has the trigrams of the texts, not the texts; a file is not parsed for its text
                String text = file.getText();
                if (!ContainerUtil.exists(plainTexts, texts -> ContainerUtil.and(texts, plain -> StringUtil.containsIgnoreCase(text, plain))))
                    return;
                for (LSFMCPStatement st : PsiTreeUtil.findChildrenOfType(file, LSFMCPStatement.class))
                    if (ContainerUtil.exists(filters, f -> f.matches(LSFMCPStatement.getCode(st))) && !processStatement(st, processor))
                        return;
            }));
        }
    }

    // The texts that every match of the filter has in it, whatever the case: the word itself; of a regex, the plain
    // characters outside its groups, classes and quantifiers, as the IDE's search in files takes them for its index
    // (none when the regex has alternatives at the top level)
    private static List<String> getPlainTexts(Project project, NameFilter filter) {
        return StringUtil.split(filter.word != null ? filter.word : FindInProjectUtil.extractStringToFind(filter.regex.pattern(), project), " ");
    }

    // The files that have the trigrams of all the plain texts of one of the filters; null if a filter has no trigram to
    // look up (it takes three letters or digits in a row), so that any file can have its match
    private static @Nullable Set<VirtualFile> getFilesWithPlainTexts(GlobalSearchScope searchScope, List<List<String>> plainTexts) {
        GlobalSearchScope scope = GlobalSearchScope.getScopeRestrictedByFileTypes(searchScope, LSFFileType.INSTANCE);
        Set<VirtualFile> files = new HashSet<>();
        for (List<String> texts : plainTexts)
            if (TextSearchService.getInstance().processFilesWithText(String.join(" ", texts), file -> {
                files.add(file);
                return true;
            }, scope) == TextSearchService.TextSearchResult.NO_TRIGRAMS)
                return null;
        return files;
    }

    // One filter object of the query (the root or an entry of `moreFilters`) with its names resolved. baseScope is
    // `scope`, searchScope is `scope` narrowed by `modules` (the same object without `modules`), which restricts the
    // result only: classes and related elements are resolved in all of `scope`, since a related element is usually
    // declared outside `modules` (which elements of B and C does A use), and the related traversal follows references
    // there too. The extensions of a found element (`+=` implementations of an `ABSTRACT`, `EXTEND`s) are looked up in
    // all of `scope` too: they usually lie in the modules that require the element's module, outside `modules`.
    // givenScope is `modules` without those they require (null without `modules`).
    private record Filter(GlobalSearchScope searchScope,
                          GlobalSearchScope baseScope,
                          @Nullable GlobalSearchScope givenScope,
                          List<NameFilter> nameFilters,
                          List<NameFilter> containsFilters,
                          Set<LSFMCPDeclaration.ElementType> elementTypes,
                          QueryTargets targets) {

        // The result is cut to maxSymbols, so what the call names goes first in it: what the given modules declare or
        // extend, and the names given whole
        boolean isNamed(LSFMCPDeclaration stmt) {
            return givenScope != null && (PsiSearchScopeUtil.isInScope(givenScope, stmt) || getElementWithExtends(stmt, givenScope).size() > 1) ||
                    LSFMCPDeclaration.getNameDeclarations(stmt).stream().limit(1) // its own, then go those inside it
                            .anyMatch(decl -> ContainerUtil.exists(nameFilters, f -> f.isWholeName(decl)));
        }
    }

    // Each name in `scope`, `modules`, `classes` and `relatedElements` must resolve, or the query fails: a name dropped
    // unnoticed would narrow the filter, and with none left `classes` / `relatedElements` would filter nothing, while
    // `scope` / `modules` would match nothing. Classes and related elements are resolved in `scope` (see Filter), so
    // they are checked only once the `scope` names resolve: in a scope the caller did not mean they could be reported
    // in vain.
    private static @Nullable Filter parseFilter(@NotNull Project project, @NotNull JSONObject query, @NotNull String paramPrefix, @NotNull List<String> problems) {
        return ApplicationManager.getApplication().runReadAction((Computable<Filter>) () -> {
            List<String> unknownScope = new ArrayList<>();
            GlobalSearchScope baseScope = buildScope(project, csvParam(query, "scope", paramPrefix), unknownScope);
            if (addUnresolved(problems, paramPrefix + "scope", unknownScope, "not an IDEA module of the project (lsFusion modules go to `modules`)"))
                return null;

            String modules = csvParam(query, "modules", paramPrefix);
            GlobalSearchScope searchScope = baseScope;
            GlobalSearchScope givenScope = null;
            if (!modules.isEmpty()) {
                List<String> unknownModules = new ArrayList<>();
                searchScope = baseScope.intersectWith(buildModulesFilter(project, modules, query.optBoolean("requiredModules", true), baseScope, unknownModules));
                givenScope = buildModulesFilter(project, modules, false, baseScope, new ArrayList<>());
                addUnresolved(problems, paramPrefix + "modules", unknownModules, "no such lsFusion module in `scope`");
            }

            List<String> unknownClasses = new ArrayList<>();
            List<String> builtInClasses = new ArrayList<>();
            Set<LSFClassDeclaration> classes = parseClasses(project, baseScope, csvParam(query, "classes", paramPrefix), unknownClasses, builtInClasses);
            addUnresolved(problems, paramPrefix + "classes", unknownClasses, "no such class in `scope` (`modules` does not narrow this lookup)");
            addUnresolved(problems, paramPrefix + "classes", builtInClasses, "a built-in class; only custom classes (declared with `CLASS`) filter here");

            List<String> unknownRelated = new ArrayList<>();
            Set<LSFMCPDeclaration> related = parseRelated(project, baseScope, csvParam(query, "relatedElements", paramPrefix), unknownRelated);
            Direction relatedDirection = parseDirection(csvParam(query, "relatedDirection", paramPrefix));
            addUnresolved(problems, paramPrefix + "relatedElements", unknownRelated, "no such element in `scope` (`modules` does not narrow this lookup); an item is `type:name` or `<module>(<line>:<col>)`");

            return new Filter(searchScope,
                    baseScope,
                    givenScope,
                    parseNames(csvParam(query, "names", paramPrefix)),
                    ContainerUtil.mapNotNull(parseCsv(csvParam(query, "contains", paramPrefix)), MCPSearchUtils::parseMatcher),
                    parseElementTypes(csvParam(query, "elementTypes", paramPrefix)),
                    new QueryTargets(classes, related, relatedDirection));
        });
    }

    private static boolean addUnresolved(List<String> problems, String param, List<String> names, String reason) {
        if (names.isEmpty()) return false;
        problems.add("`" + param + "`: " + String.join(", ", ContainerUtil.map(names, name -> "`" + name + "`")) + " - " + reason);
        return true;
    }

    private static void run(@NotNull Project project,
                            @NotNull Filter filter,
                            @NotNull SearchState state,
                            @NotNull TaskSubmitter firstSubmit) {
        GlobalSearchScope searchScope = filter.searchScope();
        List<NameFilter> nameFilters = filter.nameFilters();
        List<NameFilter> containsFilters = filter.containsFilters();
        Set<LSFMCPDeclaration.ElementType> elementTypes = filter.elementTypes();
        QueryTargets targets = filter.targets();

        // Shared processor that applies all filters and returns false to stop the current iteration
        final PairProcessor<LSFMCPDeclaration, Integer> stepProcessor = createSearchProcessor(state, filter);
        final Processor<LSFMCPDeclaration> searchProcessor = st -> stepProcessor.process(st, 0);
        // The same for the tasks that search for the rest: a statement there is no more room for is not even matched
        final Processor<LSFMCPDeclaration> processor = st -> state.room(REST + getPriority(st.getMCPType())) > 0 ? searchProcessor.process(st) : !state.stopRequested.get();

        // The related traversal reaches every related statement, and the processor has no check of its own for them
        // (see submitRelatedTasks): another iteration would only bring statements to reject
        if (!targets.related.isEmpty()) {
            submitRelatedTasks(project, filter, stepProcessor, firstSubmit, state.related);
            return;
        }

        // What the call names is found by tasks of its own, which the search waits for. The others go through all of
        // searchScope, but only while there is room
        if (filter.givenScope() != null)
            submitGivenTask(project, filter.givenScope(), searchProcessor, firstSubmit);
        List<NameFilter> wholeNames = ContainerUtil.mapNotNull(nameFilters, f -> f.word == null ? null : new NameFilter(f.word, Pattern.compile("(?i)^" + f.word + "$")));
        if (!wholeNames.isEmpty())
            submitTypeTasks(project, searchScope, EnumSet.allOf(LSFMCPDeclaration.ElementType.class), wholeNames, searchProcessor, firstSubmit);
        final TaskSubmitter submit = (priority, r) -> firstSubmit.submit(REST + priority, r);

        // With names, the type iterations reach every statement of their types a name matches (see submitTypeTasks), and
        // the base event one the statements of the other types (see submitBaseEventNameTask): the word search and the
        // other iterations would only bring statements to reject
        if (!nameFilters.isEmpty()) {
            Set<LSFMCPDeclaration.ElementType> types = elementTypes.isEmpty() ? EnumSet.allOf(LSFMCPDeclaration.ElementType.class) : elementTypes;
            submitTypeTasks(project, searchScope, types, nameFilters, processor, submit);
            submitBaseEventNameTask(project, searchScope, types, nameFilters, processor, submit);
            return;
        }

        // With `contains`, the code tasks reach every statement whose code matches (see submitCodeTasks): the other
        // iterations would only bring statements to reject
        if (!containsFilters.isEmpty()) {
            submitCodeTasks(project, searchScope, containsFilters, processor, submit);
            return;
        }

        // Element-type iterations (only for index-backed types): the requested types or, without them, priorityTypes
        boolean typesFullyStreamable = submitTypeTasks(project, searchScope, elementTypes, nameFilters, processor, submit);

        // Classes-based iterations
        boolean classesFullyStreamable = submitClassTasks(project, searchScope, targets, processor, submit, isOnlyPropertiesClassesActions(elementTypes));

        // Per-file iterations (fallback) — run only if no block is fully streamable
        if (!classesFullyStreamable && !typesFullyStreamable) {
            submitFileTasks(project, searchScope, processor, submit);
        }
    }

    private static boolean isOnlyPropertiesClassesActions(Set<LSFMCPDeclaration.ElementType> elementTypes) {
        boolean onlyPropertiesClassesActions = !elementTypes.isEmpty();
        for (LSFMCPDeclaration.ElementType et : elementTypes) {
            onlyPropertiesClassesActions &= et.equals(LSFMCPDeclaration.ElementType.PROPERTY) || et.equals(LSFMCPDeclaration.ElementType.CLASS) || et.equals(LSFMCPDeclaration.ElementType.ACTION);
        }
        return onlyPropertiesClassesActions;
    }

    private static boolean isTimedOut(long deadlineMillis) {
        return System.currentTimeMillis() > deadlineMillis;
    }

    private static final int FULL_TEXT_SHORT_CODE_FACTOR = 1_000_000_000;

    // Post-processing runs on the caller's thread after the search. Like the search, it reads in non-blocking read
    // actions, which a write action cancels and restarts (see readAction), each short - one statement or one file - so
    // that a restart repeats little. Not inSmartMode: waiting for indexing to end does not check expireWhen, and would
    // hold the answer past the deadline. Expired (the deadline, the caller has given up on the call), it throws
    // ProcessCanceledException, and the post-processing keeps what it has by then.
    private static <T> T postReadAction(@NotNull BooleanSupplier stop, @NotNull Callable<T> c) {
        return ReadAction.nonBlocking(c).expireWhen(stop).executeSynchronously();
    }

    private static void fillNeighborsUntilMinSymbols(@NotNull List<SelectedStatement> selected,
                                                     @NotNull JSONArray selectedJson,
                                                     int selectedLen,
                                                     @NotNull GlobalSearchScope searchScope,
                                                     @NotNull GlobalSearchScope extendsScope,
                                                     int minSymbols,
                                                     int maxSymbols,
                                                     @NotNull BooleanSupplier stop,
                                                     @NotNull AtomicBoolean nonMatchingStatementsAdded) {
        // Best-effort: keep already selected JSON (typically expanded shortCode) and append neighboring declarations
        // in the same file (in-file PSI order) until reaching minSymbols (maxSymbols is a hard cap).
        // Neighbor code is generated with a large factor to effectively include full text.
        // A write action between two read actions can change the files, so a declaration listed in one read action is
        // checked for validity in the read action that uses it.
        record IndexRef(LSFFile file, int idx) {}

        Set<LSFMCPDeclaration> added = new HashSet<>();
        for (SelectedStatement st : selected)
            added.add(st.decl);

        try {
            // Per-file ordered declarations, and the neighbors of the selected ones to start from: idx-1/idx+1 for each
            // included declaration, then iteratively the neighbors of the added ones too.
            Map<LSFFile, List<LSFMCPDeclaration>> fileDecls = new HashMap<>();
            ArrayDeque<IndexRef> queue = new ArrayDeque<>();
            postReadAction(stop, () -> {
                fileDecls.clear(); // a restarted read action starts over
                queue.clear();
                for (SelectedStatement st : selected) {
                    if (!st.isValid()) continue;
                    LSFFile file = (LSFFile) st.decl.getContainingFile();
                    int idx = fileDecls.computeIfAbsent(file, LSFMCPDeclaration::getMCPDeclarationsInFileOrder).indexOf(st.decl);
                    if (idx < 0) continue;

                    queue.addLast(new IndexRef(file, idx - 1));
                    queue.addLast(new IndexRef(file, idx + 1));
                }
                return null;
            });

            int totalLen = selectedLen;
            while (!queue.isEmpty()) {
                if (stop.getAsBoolean()) return;
                IndexRef ref = queue.removeFirst();
                List<LSFMCPDeclaration> decls = fileDecls.get(ref.file);
                if (ref.idx < 0 || ref.idx >= decls.size()) continue;

                LSFMCPDeclaration cand = decls.get(ref.idx);

                if (!added.add(cand)) {
                    continue;
                }

                int room = maxSymbols - totalLen;
                JSONObject json = postReadAction(stop, () -> cand.isValid() ? getNeighborJson(cand, extendsScope, room) : null);
                if (json == null)
                    continue;
                totalLen += json.toString().length();
                if (totalLen > maxSymbols)
                    return;
                selectedJson.put(json);
                nonMatchingStatementsAdded.set(true);
                if (totalLen > minSymbols)
                    return;

                queue.addLast(new IndexRef(ref.file, ref.idx - 1));
                queue.addLast(new IndexRef(ref.file, ref.idx + 1));
            }

            List<LSFFile> files = postReadAction(stop, () -> LSFFileUtils.getLsfFiles(searchScope));
            for (LSFFile file : files) {
                if (fileDecls.containsKey(file)) {
                    continue;
                }

                List<LSFMCPDeclaration> decls = postReadAction(stop, () -> file.isValid() ? LSFMCPDeclaration.getMCPDeclarationsInFileOrder(file) : List.<LSFMCPDeclaration>of());
                for (LSFMCPDeclaration cand : decls) {
                    int room = maxSymbols - totalLen;
                    JSONObject json = postReadAction(stop, () -> cand.isValid() ? getNeighborJson(cand, extendsScope, room) : null);
                    if (json == null)
                        continue;
                    totalLen += json.toString().length();
                    if (totalLen > maxSymbols)
                        return;
                    selectedJson.put(json);
                    nonMatchingStatementsAdded.set(true);
                    if (totalLen > minSymbols)
                        return;
                }
            }
        } catch (ProcessCanceledException e) {
            // stopped (see postReadAction): the neighbors added by then stay
        }
    }

    private static @Nullable JSONArray tryExpandShortCodeUntilBudget(@NotNull List<SelectedStatement> selected,
                                                                    int maxExtends,
                                                                    int maxSymbols,
                                                                    @NotNull BooleanSupplier stop) {
        // Rebuild the same set of statements with progressively larger "keepPrefixLength" values
        // (x10 each iteration) while staying within the maxSymbols budget.
        JSONArray best = null;
        int bestLen = -1;

        int factor = 1;
        try {
            while (true) {
                JSONArray cur = new JSONArray();
                int totalLen = 0;
                for (SelectedStatement st : selected) {
                    int curFactor = factor;
                    int room = maxSymbols - totalLen;
                    // a changed statement keeps the json computed when it was selected
                    JSONObject json = st.cutExtends(postReadAction(stop, () -> st.isValid() ? getJsonFromStatement(st.decl, ContainerUtil.getFirstItems(st.withExtends, maxExtends + 1), curFactor, room) : st.json), maxExtends);
                    cur.put(json);
                    totalLen += json.toString().length();
                    if (totalLen > maxSymbols) {
                        break;
                    }
                }

                if (totalLen > maxSymbols) {
                    break;
                }
                if (totalLen == bestLen) {
                    break; // no further expansion changes the output size
                }

                best = cur;
                bestLen = totalLen;

                if (factor >= 1_000_000_000) {
                    break;
                }
                factor = factor * 10;
            }
        } catch (ProcessCanceledException e) {
            // stopped (see postReadAction): the last complete expansion stays
        }
        return best;
    }

    // region Parsing & filters

    // Models for filters (direct PSI declarations)
    private enum Direction { USES, USED, BOTH }

    private static boolean isWordSearch(@NotNull String s) {
        // Treat as a "word" ONLY when it matches lsFusion ID tokenization.
        // lsFusion ID (see LSF.flex): FIRST_ID_LETTER=[a-zA-Z], NEXT_ID_LETTER=[a-zA-Z_0-9]
        // Everything else is treated as regex.
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (i == 0) {
                if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'))) return false;
            } else {
                boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
                if (!ok) return false;
            }
        }
        return true;
    }

    // An item of `names` up to its comma: a name with its namespace (1, its own name is 2) or anything else (3). The
    // commas of a signature are inside the item: it holds the names of the parameters' classes, those of a CONCAT with
    // brackets of their own (`STRING[10]`)
    private static final Pattern NAME_ITEM = Pattern.compile("\\s*(?:([a-zA-Z]\\w*\\.([a-zA-Z]\\w*)(?:\\[(?:[\\w\\s.,?(){}]|\\[[\\w,]*])*+])?)\\s*|([^,]*))(?:,|$)");

    // A name with its namespace is a canonical name, a property's or an action's with its signature or without;
    // anything else is looked for in the element's own name, as in the server's tool of the same name
    private static @NotNull List<NameFilter> parseNames(@NotNull String csv) {
        return ContainerUtil.mapNotNull(NAME_ITEM.matcher(csv).results().toList(), item -> {
            if (item.group(1) != null)
                return new NameFilter(item.group(2), null, item.group(1).replaceAll("\\s", ""));
            String token = item.group(3).trim();
            return token.isEmpty() ? null : parseMatcher(token);
        });
    }

    private static @Nullable NameFilter parseMatcher(@NotNull String token) {
        if (isWordSearch(token))
            return new NameFilter(token, null);
        try {
            return new NameFilter(null, Pattern.compile(token));
        } catch (Exception ignore) {
            return null; // ignore invalid regex
        }
    }

    // A CSV parameter of a filter object. Agents often send a list of strings instead: it means the same as the
    // comma-joined string, so both MCP endpoints (the IDE toolset forwards the value as it came) read it alike.
    private static @NotNull String csvParam(@NotNull JSONObject query, @NotNull String key, @NotNull String paramPrefix) {
        Object value = query.opt(key);
        if (value == null || value == JSONObject.NULL)
            return "";
        if (value instanceof String string)
            return string;
        if (value instanceof JSONArray array) {
            List<String> items = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) {
                if (!(array.get(i) instanceof String item))
                    throw new InvalidQueryException("`" + paramPrefix + key + "`: expected a comma-separated string or a list of strings, got a list with " + describeJsonValue(array.get(i)));
                items.add(item);
            }
            return String.join(",", items);
        }
        throw new InvalidQueryException("`" + paramPrefix + key + "`: expected a comma-separated string or a list of strings, got " + describeJsonValue(value));
    }

    private static @NotNull JSONArray parseMoreFilters(@Nullable Object value) {
        if (value == null || value == JSONObject.NULL || "".equals(value))
            return new JSONArray();
        if (value instanceof JSONArray array)
            return array;
        if (value instanceof String string) {
            try {
                return new JSONArray(string);
            } catch (JSONException e) {
                throw new InvalidQueryException("`moreFilters`: expected a list of filter objects or its JSON text, got a string that is not a JSON array: " + e.getMessage());
            }
        }
        throw new InvalidQueryException("`moreFilters`: expected a list of filter objects or its JSON text, got " + describeJsonValue(value));
    }

    private static @NotNull String describeJsonValue(@NotNull Object value) {
        if (value == JSONObject.NULL) return "null";
        if (value instanceof JSONObject) return "an object";
        if (value instanceof JSONArray) return "a list";
        if (value instanceof Boolean) return "a boolean";
        if (value instanceof Number) return "a number";
        return "a string";
    }

    private static @NotNull List<String> parseCsv(@Nullable String csv) {
        if (csv == null) return Collections.emptyList();
        String s = csv.trim();
        if (s.isEmpty()) return Collections.emptyList();

        List<String> res = new ArrayList<>();
        for (String part : s.split(",", -1)) {
            String v = part.trim();
            if (!v.isEmpty()) res.add(v);
        }
        return res;
    }

    // region Parse + generate

    // A signature `property:MyNS.myProp[MyNS.A, MyNS.B]`, a class `NUMERIC[10,2]` or a class set `(MyNS.A,MyNS.B)` has
    // commas of its own, so only the commas outside brackets separate the items. The end of the list ends the last item
    // even inside an unclosed bracket: that item then fails to resolve and is reported, instead of being lost with the
    // items after it
    private static @NotNull List<String> splitOutsideBrackets(@NotNull String csv) {
        List<String> res = new ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i <= csv.length(); i++) {
            boolean end = i == csv.length();
            char c = end ? ',' : csv.charAt(i);
            if (c == '[' || c == '(') {
                depth++;
            } else if (c == ']' || c == ')') {
                depth = Math.max(0, depth - 1);
            } else if (c == ',' && (depth == 0 || end)) {
                String v = csv.substring(start, i).trim();
                if (!v.isEmpty()) res.add(v);
                start = i + 1;
            }
        }
        return res;
    }

    // A built-in class name such as `DATE` goes to `builtIn`: the filter takes only custom classes, so it would never
    // resolve, in any scope
    private static Set<LSFClassDeclaration> parseClasses(Project project, GlobalSearchScope scope, @Nullable String classesCsv, List<String> unresolved, List<String> builtIn) {
        if (classesCsv.isEmpty()) return Collections.emptySet();

        Set<LSFClassDeclaration> res = new HashSet<>();
        for (String name : splitOutsideBrackets(classesCsv)) {
            if (resolveBuiltInClass(name) != null) {
                builtIn.add(name);
                continue;
            }
            Collection<LSFClassDeclaration> classes = resolveClassesByName(project, scope, name);
            if (classes.isEmpty())
                unresolved.add(name);
            res.addAll(classes);
        }
        return res;
    }

    private static Set<LSFMCPDeclaration> parseRelated(Project project,
                                                       GlobalSearchScope scope,
                                                       @Nullable String relatedElementsCsv,
                                                       List<String> unresolved) {
        if (relatedElementsCsv.isEmpty()) return Collections.emptySet();

        Set<LSFMCPDeclaration> units = new HashSet<>();
        for (String token : splitOutsideBrackets(relatedElementsCsv)) {
            Collection<LSFMCPDeclaration> stmts = getStatementsFromJson(project, scope, token);
            if (stmts.isEmpty())
                unresolved.add(token);
            units.addAll(stmts);
        }
        return units;
    }

    private static Direction parseDirection(String relatedDirection) {
        return switch (relatedDirection) {
            case "uses" -> Direction.USES;
            case "used" -> Direction.USED;
            default -> Direction.BOTH;
        };
    }

    private static Set<LSFMCPDeclaration> getStatementsFromName(Project project, GlobalSearchScope scope, LSFMCPDeclaration.ElementType type, String canonicalName) {
        Set<LSFMCPDeclaration> decls = new HashSet<>();
        for (LSFGlobalDeclaration<?, ?> d : getElementsFromName(project, scope, type, canonicalName))
            decls.add(getStatement(d));
        return decls;
    }

    private static @Nullable Collection<? extends LSFGlobalDeclaration> getElementsFromName(Project project, GlobalSearchScope scope, LSFMCPDeclaration.ElementType type, String name) {
        if (type == null) return Collections.emptyList();
        if (name == null || name.isEmpty()) return Collections.emptyList();

        Condition condition = Conditions.alwaysTrue();

        if (type == LSFMCPDeclaration.ElementType.PROPERTY || type == LSFMCPDeclaration.ElementType.ACTION) {
            int bracketPos = name.indexOf(PropertyCanonicalNameUtils.signatureLBracket);
            if (bracketPos >= 0) {
                int r = name.lastIndexOf(PropertyCanonicalNameUtils.signatureRBracket);
                if (r < bracketPos) return Collections.emptyList();

                // A parameter matches by its class name as the canonical name writes it (`STRING` for every string
                // class, `NUMERIC` for every numeric one, ...), so the names this tool returns resolve back. A class
                // written as in the code (`STRING[10]`, `NUMERIC[10,2]`, a class without its namespace) matches too
                List<Set<String>> signature = new ArrayList<>();
                for (String part : splitOutsideBrackets(name.substring(bracketPos + 1, r))) {
                    Set<String> classNames = new HashSet<>();
                    classNames.add(part);
                    DataClass dataClass = resolveBuiltInClass(part);
                    if (dataClass != null)
                        classNames.add(PropertyCanonicalNameUtils.createSignatureClassName(dataClass));
                    else
                        for (LSFClassDeclaration classDecl : resolveClassesByName(project, scope, part))
                            classNames.add(PropertyCanonicalNameUtils.createSignatureClassName(new CustomClassSet(classDecl)));
                    signature.add(classNames);
                }
                name = name.substring(0, bracketPos);
                condition = decl -> {
                    List<LSFClassSet> params = ((LSFActionOrGlobalPropDeclaration<?, ?>) decl).resolveParamClasses();
                    if (params == null) // the canonical name writes such a signature as `[]`
                        params = Collections.emptyList();
                    if (params.size() != signature.size())
                        return false;
                    for (int i = 0; i < params.size(); i++)
                        if (!signature.get(i).contains(PropertyCanonicalNameUtils.createSignatureClassName(params.get(i))))
                            return false;
                    return true;
                };
            }
        }

        GlobalDeclStubElementType stubType = type.stubType;
        if (stubType == null) return Collections.emptyList();

        Collection<? extends LSFGlobalDeclaration> elements;
        if(stubType instanceof FullNameStubElementType) {
            String namespace = null;
            if (CanonicalNameUtils.isCorrect(name)) {
                namespace = CanonicalNameUtils.getNamespace(name);
                name = CanonicalNameUtils.getName(name);
            }

            elements = LSFGlobalResolver.findElements(name, namespace, project, scope, (FullNameStubElementType<?, ?>) stubType, condition);
        } else
            elements = LSFGlobalResolver.findModules(name, project, scope);
        return elements;
    }

    /**
     * Single entry point: resolve an element (LSFFullNameDeclaration/LSFMCPStatement) from a related-element token.
     * Token contract:
     *  - Named elements: `type:name`, where `name` is canonicalName (best-effort).
     *  - Unnamed elements: `location` where location is "<module>(<line>:<symbolInLine>)", e.g. "MyModule(10:5)".
     */
    private static Collection<LSFMCPDeclaration> getStatementsFromJson(Project project, GlobalSearchScope scope, @Nullable String token) {
        String s = token.trim();
        if (s.isEmpty()) return Collections.emptySet();

        // 1) location-based resolution (for unnamed elements)
        // Try to parse/resolve as location first; if it doesn't work, fallback to `type:name`.
        LSFMCPDeclaration byLocation = getStatementByLocation(project, scope, s);
        if (byLocation != null) return Collections.singletonList(byLocation);

        // 2) name-based resolution using resolver + condition when possible (for named types)
        int colon = s.indexOf(':');
        if (colon <= 0 || colon >= s.length() - 1) return Collections.emptyList();

        String typeStr = s.substring(0, colon).trim();
        String name = s.substring(colon + 1).trim();
        if (typeStr.isEmpty() || name.isEmpty()) return Collections.emptyList();

        LSFMCPDeclaration.ElementType type = LSFMCPDeclaration.ElementType.fromString(typeStr);
        Set<LSFMCPDeclaration> byName = getStatementsFromName(project, scope, type, name);
        if (!byName.isEmpty()) return byName;

        return Collections.emptyList();
    }

    // Expected format: <module>(<line>:<symbolInLine>) e.g. MyModule(10:5)
    // line and symbolInLine are 1-based
    private static LSFMCPDeclaration getStatementByLocation(Project project, GlobalSearchScope scope, String location) {
        if (location == null) return null;
        String s = location.trim();
        if (s.isEmpty()) return null;

        int lParen = s.lastIndexOf('(');
        int rParen = s.endsWith(")") ? s.length() - 1 : -1;
        if (lParen <= 0 || rParen <= lParen) return null;

        String module = s.substring(0, lParen);

        String inside = s.substring(lParen + 1, rParen);
        int colon = inside.indexOf(':');
        if (colon <= 0 || colon >= inside.length() - 1) return null;

        int line0;
        int col0;
        try {
            int line1 = Integer.parseInt(inside.substring(0, colon));
            int col1 = Integer.parseInt(inside.substring(colon + 1));
            if (line1 <= 0 || col1 <= 0) return null;
            line0 = line1 - 1;
            col0 = col1 - 1;
        } catch (NumberFormatException ignore) {
            return null;
        }

        // Find the module file, then the position in the document by the given line+column
        Collection<LSFModuleDeclaration> decls = LSFGlobalResolver.findModules(module, project, scope);
        for (LSFModuleDeclaration md : decls) {
            LSFFile file = md.getLSFFile();
            if (file == null) continue;
            Document doc = file.getViewProvider().getDocument();
            if (doc == null) continue;
            int line = line0;
            if (line >= doc.getLineCount() || line < 0) continue;

            int lineStart = doc.getLineStartOffset(line);
            int lineEnd = doc.getLineEndOffset(line);

            int offset = lineStart + Math.max(0, col0);
            if (offset >= lineEnd) offset = lineStart;

            // Find the first non-whitespace element within the line
            PsiElement el = file.findElementAt(offset);
            while (offset < lineEnd && (el == null || el instanceof com.intellij.psi.PsiWhiteSpace)) {
                offset++;
                el = file.findElementAt(offset);
            }

            if (el == null) continue;

            LSFMCPDeclaration st = getStatement(el);
            if (st == null) continue;

            return st;
        }
        return null;
    }

    private static String getLocationByStatement(LSFMCPStatement stmt) {
        if (stmt == null) return null;

        Pair<LSFFile, TextRange> location = LSFMCPStatement.getLocation(stmt);
        LSFFile file = location.first;
        if (file == null) return null;

        LSFModuleDeclaration md = file.getModuleDeclaration();
        if (md == null) return null;

        Document doc = file.getViewProvider().getDocument();
        if (doc == null) return null;

        int startOffset = location.second.getStartOffset();
        int line0 = doc.getLineNumber(startOffset);
        int lineStart = doc.getLineStartOffset(line0);
        int col0 = Math.max(0, startOffset - lineStart);
        return md.getDeclName() + "(" + (line0 + 1) + ":" + (col0 + 1) + ")";
    }

    private static Collection<LSFClassDeclaration> resolveClassesByName(Project project, GlobalSearchScope scope, String canonicalName) {
        return (Collection<LSFClassDeclaration>) getElementsFromName(project, scope, LSFMCPDeclaration.ElementType.CLASS, canonicalName);
    }

    // null for a name that is not a built-in class, a malformed size (`STRING[x]`, `NUMERIC[10]`) included
    private static @Nullable DataClass resolveBuiltInClass(@NotNull String name) {
        try {
            return LSFPsiImplUtil.resolveDataClass(name, true);
        } catch (NumberFormatException | IndexOutOfBoundsException e) {
            return null;
        }
    }


    private static void handleError(Throwable t, String logMessage, List<String> errors) {
        LOG.error(logMessage, t);
        errors.add(t.getMessage() != null ? t.getMessage() : t.toString());
    }

    private static boolean isInterruption(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof InterruptedException) return true;
        }
        return false;
    }

    private static @NotNull JSONObject getNeighborJson(LSFMCPDeclaration stmt,
                                                       GlobalSearchScope extendsScope,
                                                       int sizeLimit) {
        return getJsonFromStatement(stmt, getElementWithExtends(stmt, extendsScope), MCPSearchUtils.FULL_TEXT_SHORT_CODE_FACTOR, sizeLimit);
    }

    // Once the json is over sizeLimit, the code of the remaining extends is not added: the json is longer than
    // sizeLimit all the same, and the caller cuts it or its extends off
    private static @NotNull JSONObject getJsonFromStatement(LSFMCPDeclaration decl,
                                                            List<LSFMCPStatement> withExtends,
                                                            int shortCodeFactor,
                                                            int sizeLimit) {
        JSONObject o = new JSONObject();
        LSFMCPDeclaration.ElementType t = decl.getMCPType();
        if (t != null)
            o.put("type", t.apiName);

        Collection<LSFGlobalDeclaration<?, ?>> nameDeclarations = LSFMCPDeclaration.getNameDeclarations(decl);
        Iterator<LSFGlobalDeclaration<?, ?>> nameDeclarationIterator = nameDeclarations.iterator();
        if (nameDeclarationIterator.hasNext()) {
            o.put("name", nameDeclarationIterator.next().getCanonicalName());

            if (nameDeclarationIterator.hasNext()) {
                JSONArray extendArray = new JSONArray();
                while (nameDeclarationIterator.hasNext())
                    extendArray.put(nameDeclarationIterator.next().getCanonicalName());
                o.put("moreNames", extendArray);
            }
        }

        fillJsonCodeFromStatement(withExtends.get(0), t, shortCodeFactor, o);
        if (withExtends.size() > 1) {
            int size = o.toString().length();
            JSONArray extendArray = new JSONArray();
            for (int i = 1; i < withExtends.size() && size <= sizeLimit; i++) {
                JSONObject co = new JSONObject();
                fillJsonCodeFromStatement(withExtends.get(i), t, shortCodeFactor, co);
                extendArray.put(co);
                size += co.toString().length();
            }
            o.put("extends", extendArray);
        }
        return o;
    }

    private static void fillJsonCodeFromStatement(LSFMCPStatement stmt, LSFMCPDeclaration.ElementType t, int shortCodeFactor, JSONObject co) {
        // location and code
        String location = getLocationByStatement(stmt);
        if (location != null)
            co.put("location", location);
        co.put("code", getShortCode(t, stmt, shortCodeFactor));

        JSONArray metacodeStack = LSFMCPStatement.getMetacodeStack(stmt);
        if (metacodeStack != null)
            co.put("metacodeStack", metacodeStack);
    }

    private static String getShortCode(LSFMCPDeclaration.ElementType t, @NotNull LSFMCPStatement stmt, int shortCodeFactor) {
        return LSFPsiImplUtil.getTextWithCutRules(stmt, scaleShortCodeRules(t.shortCodeRules, shortCodeFactor));
    }

    private static @NotNull LSFPsiImplUtil.TextCutRules scaleShortCodeRules(@NotNull LSFPsiImplUtil.TextCutRules base, int factor) {
        if(factor == 1) return base;

        LSFPsiImplUtil.TextCutRules.CutRule[] scaled = new LSFPsiImplUtil.TextCutRules.CutRule[base.cutRules.length];
        for (int i = 0; i < base.cutRules.length; i++) {
            LSFPsiImplUtil.TextCutRules.CutRule r = base.cutRules[i];
            int keepPrefixLength = r.keepPrefixLength;

            // NOTE: we intentionally use saturation here to avoid integer overflow.
            // Without it, e.g. 120 * 1_000_000_000 overflows int and may turn into a negative prefix,
            // which effectively becomes "cut the whole element".
            long basePrefix = (keepPrefixLength == 0 ? 1L : (long) keepPrefixLength);
            long scaledPrefix = basePrefix * (long) factor;
            int safePrefix = scaledPrefix >= FULL_TEXT_SHORT_CODE_FACTOR ? FULL_TEXT_SHORT_CODE_FACTOR : (int) scaledPrefix;

            scaled[i] = new LSFPsiImplUtil.TextCutRules.CutRule(r.ruleClass, safePrefix);
        }
        return new LSFPsiImplUtil.TextCutRules(scaled);
    }

    private static Set<LSFMCPDeclaration.ElementType> parseElementTypes(@Nullable String elementTypesCsv) {
        if (elementTypesCsv.isEmpty()) return Collections.emptySet();
        Set<LSFMCPDeclaration.ElementType> res = EnumSet.noneOf(LSFMCPDeclaration.ElementType.class);

        for (String s : parseCsv(elementTypesCsv)) {
            LSFMCPDeclaration.ElementType t = LSFMCPDeclaration.ElementType.fromString(s);
            if (t != null) res.add(t);
        }
        return res;
    }

    // endregion

    // region Scope by modules

    private static GlobalSearchScope buildScope(@NotNull Project project, @Nullable String scopeMode, List<String> unresolved) {
        if (scopeMode == null || scopeMode.isEmpty() || "project and libraries".equals(scopeMode)) {
            return ProjectScope.getAllScope(project);
        }
        if ("project".equals(scopeMode)) {
            return ProjectScope.getProjectScope(project);
        }

        GlobalSearchScope acc = null;
        ModuleManager moduleManager = ModuleManager.getInstance(project);
        for (String moduleName : parseCsv(scopeMode)) {
            Module module = moduleManager.findModuleByName(moduleName.trim());
            if (module != null) {
                GlobalSearchScope moduleScope = module.getModuleContentScope();
                acc = (acc == null) ? moduleScope : acc.union(moduleScope);
            } else {
                unresolved.add(moduleName);
            }
        }
        return acc != null ? acc : GlobalSearchScope.EMPTY_SCOPE;
    }

    private static GlobalSearchScope buildModulesFilter(@NotNull Project project, @NotNull String modules, boolean requiredModules, @NotNull GlobalSearchScope baseScope, List<String> unresolved) {
        GlobalSearchScope acc = null;
        for (String moduleName : parseCsv(modules)) {
            // We search for modules within the baseScope (which respects the 'scope' parameter)
            Collection<LSFModuleDeclaration> decls = LSFGlobalResolver.findModules(moduleName, project, baseScope);
            if (decls.isEmpty())
                unresolved.add(moduleName);
            for (LSFModuleDeclaration md : decls) {
                LSFFile file = md.getLSFFile();

                GlobalSearchScope scope;
                if (!requiredModules) {
                    VirtualFile vf = file.getVirtualFile();
                    if (vf == null) continue;
                    scope = GlobalSearchScope.fileScope(project, vf);
                } else {
                    scope = file.getRequireScope();
                    if (scope == null) continue;
                }

                acc = acc == null ? scope : acc.union(scope);
            }
        }

        return acc == null ? GlobalSearchScope.EMPTY_SCOPE : acc;
    }

    // endregion

    // region Matching

    // All the filters but the classes (see getClassSteps)
    private static boolean matchesFilters(LSFMCPDeclaration stmt, Filter filter) {
        GlobalSearchScope scope = filter.searchScope();
        LSFMCPDeclaration.ElementType t;
        // The index, word and file iterations see only the scope, but the related traversal and a class's parents
        // follow references wherever they lead. Related elements need no check: only their traversal runs with them
        // (see run)
        return PsiSearchScopeUtil.isInScope(scope, stmt) &&
                (filter.elementTypes().isEmpty() || ((t = stmt.getMCPType()) != null && filter.elementTypes().contains(t))) &&
                (filter.nameFilters().isEmpty() || matchesNames(stmt, filter.nameFilters())) &&
                (filter.containsFilters().isEmpty() || matchesCode(stmt, filter.containsFilters(), scope));
    }

    // The steps up from the classes of the filter to the closest of those the statement takes; null - it takes none
    private static @Nullable Integer getClassSteps(LSFMCPDeclaration stmt, Filter filter) {
        Set<LSFClassDeclaration> classDecls = filter.targets().getClasses();
        if (classDecls == null) return 0; // no filter
        if (classDecls.isEmpty()) return null; // all filter classes are gone (see QueryTargets)
        // Resolve candidate declarations (can be several)

        boolean hasClasses = false;
        Set<LSFClassDeclaration> classes = new HashSet<>();
        for (LSFGlobalDeclaration<?, ?> d : LSFMCPDeclaration.getNameDeclarations(stmt)) {
            if (d instanceof LSFClassDeclaration) {
                classes.add((LSFClassDeclaration) d);
                hasClasses = true;
            } else if (d instanceof LSFActionOrGlobalPropDeclaration) {
                List<LSFClassSet> resolve = ((LSFActionOrGlobalPropDeclaration<?, ?>) d).resolveParamClasses();
                if(resolve != null)
                    for (LSFClassSet paramClass : resolve)
                        if (paramClass instanceof CustomClassSet)
                            classes.addAll(((CustomClassSet) paramClass).getClasses());
                hasClasses = true;
            }
        }
        if(hasClasses)
            return classes.isEmpty() ? null : new CustomClassSet(classes).getStepsUp(classDecls);

        for(LSFMCPDeclaration useStmt : nextUses(stmt, filter.searchScope())) {
            for(LSFGlobalDeclaration<?, ?> use : LSFMCPDeclaration.getNameDeclarations(useStmt))
                if (use instanceof LSFClassDeclaration && classDecls.contains(use))
                    return 0;
        }
        return null;
    }

    private static boolean processStatement(LSFFullNameDeclaration element, Processor<LSFMCPDeclaration> out) {
        return out.process(getStatement(element));
    }
    private static boolean processStatement(LSFGlobalDeclaration element, Processor<LSFMCPDeclaration> out) {
        return out.process(getStatement(element));
    }
    private static boolean processStatement(PsiElement element, Processor<LSFMCPDeclaration> out) {
        LSFMCPDeclaration st = getStatement(element);
        return st == null || out.process(st);
    }

    private static LSFMCPDeclaration getStatement(LSFFullNameDeclaration decl) {
        return LSFMCPDeclaration.getMCPDeclaration(decl);
    }
    private static LSFMCPDeclaration getStatement(LSFGlobalDeclaration decl) {
        return LSFMCPDeclaration.getMCPDeclaration(decl);
    }
    private static LSFMCPDeclaration getStatement(PsiElement element) {
        return ApplicationManager.getApplication().runReadAction((Computable<LSFMCPDeclaration>) () -> {
            LSFExtend extend = PsiTreeUtil.getParentOfType(element, LSFExtend.class, false);
            if(extend != null) {
                LSFFullNameDeclaration extendDependent = extend.resolveExtendingDeclaration();
                if(extendDependent != null)
                    return getStatement(extendDependent);
            }
            return LSFMCPDeclaration.getMCPDeclaration(element);
        });
    }
    // Unified provider for a "mega element": the declaration itself + all extends/implementations
    private static List<LSFMCPStatement> getElementWithExtends(LSFMCPDeclaration stmt, GlobalSearchScope scope) {
        // assert is not extend
        // First element is the declaration itself; following are extends/implementations
        List<LSFMCPStatement> result = new ArrayList<>();
        result.add(stmt);
        for(LSFGlobalDeclaration<?, ?> gdecl : LSFMCPDeclaration.getNameDeclarations(stmt)) {
            if(gdecl instanceof LSFFullNameDeclaration decl) {
                Query<LSFExtend> extendElements = BaseUtils.immutableCast(LSFGlobalResolver.findExtendElements(decl, decl.getProject(), scope, LSFLocalSearchScope.GLOBAL));

                if (decl instanceof LSFFormDeclaration) // adding forms design
                    extendElements = new MergeQuery<>(extendElements, BaseUtils.immutableCast(LSFGlobalResolver.findExtendElements(decl, decl.getProject(), scope, LSFStubElementTypes.DESIGN, LSFLocalSearchScope.GLOBAL)));

                for (LSFExtend extend : extendElements.findAll()) {
                    if (extend != stmt)
                        result.add(extend);
                }
            }
        }
        return result;
    }
    private static List<String> getElementCodeWithExtends(LSFMCPDeclaration stmt, GlobalSearchScope scope) {
        // assert is not extend
        List<String> result = new ArrayList<>();
        for(LSFMCPStatement exStmt: getElementWithExtends(stmt, scope))
            result.add(LSFMCPStatement.getCode(exStmt));
        return result;
    }

    // endregion

    private static Collection<LSFMCPDeclaration> nextUses(LSFMCPDeclaration cur, GlobalSearchScope scope) {
        // Forward traversal: collect all full-name references inside a "mega element"
        // which includes the declaration itself and all its extends/implementations.
        List<LSFMCPDeclaration> out = new ArrayList<>();
        // Iterate over the unified mega elements (self + extends/implementations)
        for (LSFMCPStatement el : getElementWithExtends(cur, scope)) {
            for (LSFGlobalReference<?> ref : LSFMCPStatement.getNameReferences(el)) {
                LSFDeclaration resolved = ref.resolveDecl();
                if (resolved instanceof LSFGlobalDeclaration<?,?>) {
                    LSFMCPDeclaration st = getStatement((LSFGlobalDeclaration) resolved);
                    if (st != null) out.add(st);
                }
            }
        }

        return out;
    }

    private static Collection<LSFMCPDeclaration> nextUsed(LSFMCPDeclaration stmt,
                                                          GlobalSearchScope scope) {
        // Inline reverse traversal analogous to LSFActionOrGlobalPropDeclaration.getDependents()
        Set<LSFMCPDeclaration> result = new HashSet<>();
        for(LSFGlobalDeclaration<?, ?> cur : LSFMCPDeclaration.getNameDeclarations(stmt)) {
            for(PsiReference reference : LSFMCPStatement.getNameReferenced(cur, scope)) {
                LSFMCPDeclaration dependent = getStatement(reference.getElement());
                if (dependent != null)
                    result.add(dependent);
            };
        }
        return result;
    }

    private record RelatedStep(@Nullable LSFMCPDeclaration decl, List<SmartPsiElementPointer<LSFMCPDeclaration>> next) {
        static final RelatedStep SKIP = new RelatedStep(null, Collections.emptyList());
    }

    // A traversal from the related elements (see submitRelatedTasks)
    private static final class Traversal {
        private final List<SmartPsiElementPointer<LSFMCPDeclaration>> starts;
        // how many of the starts, from the first one, have all that one step from them finds passed to the result
        final AtomicInteger direct = new AtomicInteger();
        volatile boolean finished;

        private Traversal(List<SmartPsiElementPointer<LSFMCPDeclaration>> starts) {
            this.starts = starts;
        }
    }

    // The traversals of the query: what the meta tells of them when the deadline cuts the answer
    private static final class RelatedProgress {
        private static final int MAX_NAMED = 5;

        private final List<Traversal> traversals = new ArrayList<>();
        // with `modules`, the files whose statements the usages are searched from
        final AtomicInteger files = new AtomicInteger(), filesDone = new AtomicInteger();

        Traversal start(List<SmartPsiElementPointer<LSFMCPDeclaration>> starts) {
            Traversal traversal = new Traversal(starts);
            traversals.add(traversal);
            return traversal;
        }

        // null if the traversals have all finished
        @Nullable String getCut() {
            if (ContainerUtil.and(traversals, traversal -> traversal.finished))
                return null;
            List<SmartPsiElementPointer<LSFMCPDeclaration>> cut = traversals.stream().flatMap(traversal -> traversal.starts.stream().skip(traversal.direct.get())).distinct().toList();
            String text = "all directly related elements are found, indirectly related ones are not";
            if (!cut.isEmpty()) {
                // named by the locations: the answer gives them for its elements, and `relatedElements` takes them
                String named = ApplicationManager.getApplication().runReadAction((Computable<String>) () ->
                        String.join(", ", ContainerUtil.mapNotNull(cut.subList(0, Math.min(MAX_NAMED, cut.size())), element -> getLocationByStatement(element.getElement()))));
                text = "not all elements directly related to " + named + (cut.size() > MAX_NAMED ? " and " + (cut.size() - MAX_NAMED) + " more" : "") + " are found";
            }
            return text + (files.get() > 0 ? ", " + filesDone.get() + " of " + files.get() + " files of `modules` searched" : "");
        }
    }

    // Streaming traversal along one direction, `next` being its step: the nearest statements first
    private static void streamRelated(Project project,
                                      Traversal traversal,
                                      Function<LSFMCPDeclaration, Collection<LSFMCPDeclaration>> next,
                                      PairProcessor<LSFMCPDeclaration, Integer> out) {
        Set<LSFMCPDeclaration> visitedRelated = new HashSet<>();
        // A separate read action per node (the traversal can be long, see readAction), the queue is kept outside
        // as smart pointers (see QueryTargets), so a restart after a write action repeats only the current node
        Deque<SmartPsiElementPointer<LSFMCPDeclaration>> dq = new ArrayDeque<>(traversal.starts);
        if (!processRelated(project, dq, 0, out))
            return;
        for (int steps = 0; !dq.isEmpty(); steps++) {
            for (int left = dq.size(); left > 0; left--) { // those as many steps from the starts
                SmartPsiElementPointer<LSFMCPDeclaration> curPointer = dq.removeFirst();
                RelatedStep step = readAction(project, () -> {
                    LSFMCPDeclaration cur = curPointer.getElement();
                    if (cur == null || visitedRelated.contains(cur)) // element is gone / already reached
                        return RelatedStep.SKIP;
                    List<SmartPsiElementPointer<LSFMCPDeclaration>> nextPointers = new ArrayList<>();
                    for (LSFMCPDeclaration neighbor : next.apply(cur)) {
                        if (!visitedRelated.contains(neighbor))
                            nextPointers.add(SmartPointerManager.createPointer(neighbor));
                    }
                    return new RelatedStep(cur, nextPointers);
                });
                // What the step finds is passed at once, not when the step of each one comes: along `used` a step is a
                // search for references, so the statements already found would wait for the searches of those before
                // them, and an answer cut by the deadline would miss them
                if (!step.next().isEmpty() && !processRelated(project, step.next(), steps + 1, out))
                    return;
                // marked only when fully processed, so a cancelled node is not lost
                if (step.decl() != null && visitedRelated.add(step.decl()))
                    dq.addAll(step.next());
                if (steps == 0)
                    traversal.direct.incrementAndGet();
            }
        }
        traversal.finished = true;
    }

    // In a read action of its own: restarted by a write action, it repeats no search
    private static boolean processRelated(Project project, Collection<SmartPsiElementPointer<LSFMCPDeclaration>> pointers, int steps, PairProcessor<LSFMCPDeclaration, Integer> out) {
        return readAction(project, () -> {
            for (SmartPsiElementPointer<LSFMCPDeclaration> pointer : pointers) {
                LSFMCPDeclaration statement = pointer.getElement();
                if (statement != null && !out.process(statement, steps))
                    return false;
            }
            return true;
        });
    }

    private static boolean matchesNames(LSFMCPDeclaration stmt, List<NameFilter> nameFilters) {
        return ContainerUtil.exists(LSFMCPDeclaration.getNameDeclarations(stmt), decl -> ContainerUtil.exists(nameFilters, f -> f.matches(decl)));
    }

    private static boolean matchesCode(LSFMCPDeclaration stmt, List<NameFilter> containsFilters, GlobalSearchScope scope) {
        return ContainerUtil.exists(getElementCodeWithExtends(stmt, scope), code -> ContainerUtil.exists(containsFilters, f -> f.matches(code)));
    }

    // endregion

    // region Types mapping

    private static class NameFilter {
        final String word;
        final Pattern regex;
        private final String lowerWord; // matches runs on every key of the indices searched
        private final @Nullable String canonicalName; // of a name given with its namespace; `word` is its own name then

        boolean matches(String hay) {
            if (canonicalName != null)
                return hay.equals(word);
            return (lowerWord == null || hay.toLowerCase(Locale.ROOT).contains(lowerWord)) &&
                    (regex == null || regex.matcher(hay).find());
        }

        // The own name is checked first: the canonical one takes resolving the parameters' classes
        boolean matches(LSFGlobalDeclaration<?, ?> decl) {
            return matches(decl.getDeclName()) && (canonicalName == null || isCanonicalName(decl.getCanonicalName()));
        }

        private boolean isCanonicalName(String name) {
            return name.equals(canonicalName) || name.startsWith(canonicalName + PropertyCanonicalNameUtils.signatureLBracket);
        }

        boolean isWholeName(LSFGlobalDeclaration<?, ?> decl) {
            return canonicalName == null ? decl.getDeclName().equalsIgnoreCase(word) : matches(decl);
        }

        NameFilter(String word, Pattern regex) {
            this(word, regex, null);
        }

        NameFilter(String word, Pattern regex, @Nullable String canonicalName) {
            this.word = word;
            this.regex = regex;
            this.canonicalName = canonicalName;
            this.lowerWord = word != null ? word.toLowerCase(Locale.ROOT) : null;
        }
    }

    // endregion

    private static int getPriorityLimit(Set<LSFMCPDeclaration.ElementType> elementTypes) {
        if (elementTypes.isEmpty()) return 5;
        int limit = 0;
        for (LSFMCPDeclaration.ElementType et : elementTypes) {
            limit = Math.max(limit, getPriority(et));
        }
        return limit;
    }

    private static ExecutorService createPriorityExecutor(int threads) {
        return new ThreadPoolExecutor(threads, threads,
                0L, TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(),
                new ThreadFactory() {
                    private final AtomicInteger count = new AtomicInteger(0);
                    @Override
                    public Thread newThread(@NotNull Runnable r) {
                        Thread t = new Thread(r, "MCP-Search-" + count.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                });
    }

    private static class PriorityTask implements Runnable, Comparable<PriorityTask> {
        private static final AtomicLong seqSource = new AtomicLong(0);
        private final int priority;
        private final long seq = seqSource.getAndIncrement();
        private final Runnable runnable;

        PriorityTask(int priority, Runnable runnable) {
            this.priority = priority;
            this.runnable = runnable;
        }

        @Override
        public void run() {
            runnable.run();
        }

        @Override
        public int compareTo(@NotNull PriorityTask o) {
            int res = Integer.compare(this.priority, o.priority);
            if (res == 0) return Long.compare(this.seq, o.seq);
            return res;
        }
    }

    private static class SearchState {
        final AtomicBoolean stopRequested;
        final RelatedProgress related = new RelatedProgress();
        final AtomicInteger stopPriorityThreshold = new AtomicInteger(PRIORITIES);

        final AtomicInteger[] symbolsByPriority = new AtomicInteger[PRIORITIES + 1];
        final AtomicInteger[] pendingTasksByPriority = new AtomicInteger[PRIORITIES + 1];

        // The found statements: each filter object evaluates every statement its tasks reach (an OR), so a statement several
        // of them match, or one is related by several ways, takes the highest of the priorities they give
        private final Map<LSFMCPDeclaration, SelectedStatement> selected = new LinkedHashMap<>();

        final int maxSymbols;

        // While the tasks are being submitted, no pending tasks does not mean the search is done: the root filter's
        // tasks can finish before those of `moreFilters` (or a filter's per-file tasks, submitted last) are submitted,
        // and a stop requested then makes the processors of the later tasks reject everything.
        private volatile boolean submitting = true;

        SearchState(int maxSymbols) {
            this.maxSymbols = maxSymbols;
            this.stopRequested = new AtomicBoolean(false);
            for (int i = 0; i <= PRIORITIES; i++) {
                symbolsByPriority[i] = new AtomicInteger(0);
                pendingTasksByPriority[i] = new AtomicInteger(0);
            }
        }

        // Whether what matched is larger than maxSymbols, so that not all of it is in the result: a statement did not
        // fit when it was found (see add), or the statements found after it that go before it in the result have
        // taken its room (see sortAndTruncate)
        synchronized boolean isCut() {
            return room(PRIORITIES) < 0;
        }

        // maxSymbols less the statements of priority p and higher ones found so far, which all go before a statement
        // of priority p found now (see sortAndTruncate): a statement larger than that never fits
        int room(int p) {
            int total = 0;
            for (int i = 1; i <= p; i++)
                total += symbolsByPriority[i].get();
            return maxSymbols - total;
        }

        // with this priority or a higher one
        synchronized boolean isSelected(LSFMCPDeclaration decl, int p) {
            SelectedStatement selSt = selected.get(decl);
            return selSt != null && selSt.priority <= p;
        }

        // One that does not fit is added too: the result ends before it (see sortAndTruncate)
        synchronized void add(SelectedStatement selSt) {
            if (isSelected(selSt.decl, selSt.priority))
                return;
            SelectedStatement lower = selected.remove(selSt.decl);
            if (lower != null) // found before with a lower priority: moves up. The total does not fall: what it left no room for is not counted
                symbolsByPriority[lower.priority].addAndGet(-Math.min(lower.jsonSize, selSt.jsonSize));
            selected.put(selSt.decl, selSt);
            symbolsByPriority[selSt.priority].addAndGet(selSt.jsonSize);
            updateThreshold();
        }

        void updateThreshold() {
            int total = 0;
            for (int p = 1; p <= PRIORITIES; p++) {
                total += symbolsByPriority[p].get();
                if (total >= maxSymbols) {
                    int current = stopPriorityThreshold.get();
                    if (p < current) {
                        stopPriorityThreshold.compareAndSet(current, p);
                        checkAllPBetterDone();
                    }
                    break;
                }
            }
        }

        void allSubmitted() {
            submitting = false;
            checkAllPBetterDone(); // the tasks may have finished, or maxSymbols been hit, while the rest were submitted
        }

        private void checkAllPBetterDone() {
            if (submitting) return;
            int p = stopPriorityThreshold.get();

            boolean allPBetterDone = true;
            for (int i = 1; i <= p; i++) {
                if (pendingTasksByPriority[i].get() > 0) {
                    allPBetterDone = false;
                    break;
                }
            }
            if (allPBetterDone) {
                stopRequested.set(true);
            }
        }
    }

    @FunctionalInterface
    private interface TaskSubmitter {
        void submit(int priority, Runnable runnable);
    }
}

