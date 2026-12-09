package com.lsfusion.design.view;

import com.intellij.execution.actions.ConfigurationContext;
import com.intellij.ide.DataManager;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.wm.ex.ToolWindowEx;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiTreeChangeEvent;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.ui.components.JBTabbedPane;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.lsfusion.lang.psi.LSFDesignStatement;
import com.lsfusion.lang.psi.LSFFile;
import com.lsfusion.lang.psi.LSFLocalSearchScope;
import com.lsfusion.lang.psi.declarations.LSFFormDeclaration;
import com.lsfusion.lang.psi.declarations.LSFModuleDeclaration;
import com.lsfusion.lang.psi.extend.LSFFormExtend;
import com.lsfusion.lang.psi.impl.LSFFormStatementImpl;
import com.lsfusion.util.BaseUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.concurrency.CancellablePromise;

import javax.swing.*;
import java.awt.*;
import java.util.function.Consumer;

public class DesignView extends JBTabbedPane implements Disposable {
    private final Project project;
    private final ToolWindowEx toolWindow;
    private EmbeddedDesign embeddedDesign;
    private LiveDesign liveDesign;
    private ReportsPanel reportsPanel;

    private final TimerListener timerListener;
    private CancellablePromise<TargetForm> readingForm;

    private LSFFormDeclaration currentForm;
    private LSFModuleDeclaration currentModule;

    public DesignView(@NotNull Project project, final ToolWindowEx toolWindow) {
        this.project = project;
        this.toolWindow = toolWindow;

        liveDesign = new LiveDesign(project, toolWindow);
        Disposer.register(this, liveDesign);
        addTab("Live", liveDesign.getComponent());

        embeddedDesign = new EmbeddedDesign(project, toolWindow);
        Disposer.register(this, embeddedDesign);
        addTab("Embedded", embeddedDesign.getComponent());

        reportsPanel = new ReportsPanel(project);
        addTab("Jasper Reports", reportsPanel);

        timerListener = new TimerListener() {
            @Override
            public ModalityState getModalityState() {
                return ModalityState.stateForComponent(toolWindow.getComponent());
            }

            @Override
            public void run() {
                if (toolWindow.isVisible()) {
                    maybeUpdateView();
                }
            }
        };
        // ActionManager is application-level: without removal in dispose() the listener would keep the
        // whole closed project reachable and keep firing on timer.
        ActionManager.getInstance().addTimerListener(timerListener);

        addChangeListener(e -> {
            if (isEmbeddedDesignEnabled()) {
                embeddedDesign.onActivated();
            } else if (isReportsTabEnabled()) {
                reportsPanel.onActivated();
            }
        });
    }

    @Override
    public void dispose() {
        ActionManager.getInstance().removeTimerListener(timerListener);
    }
    
    public void toolWindowInitialized() {
        if (isLiveDesignEnabled()) {
            liveDesign.onActivated();
        }
    }

    public void designCodeChanged(PsiTreeChangeEvent event) {
        PsiElement element = event.getChild();
        PsiFile file = event.getFile();

        if (isLiveDesignEnabled()) {
            if (!liveDesign.isManualMode()) {
                liveDesign.scheduleRebuild(element, file);
            }
        } else if (isEmbeddedDesignEnabled()) {
            embeddedDesign.scheduleRebuild(element, file);
        }
    }

    private void maybeUpdateView() {
        if (project.isDisposed()) return;

        final Component owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        final boolean insideToolwindow = SwingUtilities.isDescendingFrom(toolWindow.getComponent(), owner);
        if (insideToolwindow || JBPopupFactory.getInstance().isPopupActive()) {
            return;
        }

        final DataContext dataContext = DataManager.getInstance().getDataContext(owner);
        if (CommonDataKeys.PROJECT.getData(dataContext) != project) return;

        // the form of an earlier tick is still being read: while the project is indexed it waits for the end of the
        // indexing, and every tick would add one more
        if (readingForm != null && !readingForm.isDone()) return;

        final boolean viewHasFocus = hasFocus();

        // A non-blocking read action, not a background task: it shows no progress in the status bar twice a second,
        // gives way to writes, and waits for the end of indexing without holding a thread
        readingForm = ReadAction.nonBlocking(() -> {
                    // Resolve off the EDT: ConfigurationContext.getFromContext() resolves the module for the file
                    // via the workspace index (a slow operation prohibited on the EDT). The data context is a
                    // pre-cached snapshot, so its slow rules can be computed here on a background thread.
                    PsiElement targetElement = ConfigurationContext.getFromContext(dataContext, ActionPlaces.UNKNOWN).getPsiLocation();
                    VirtualFile[] files = viewHasFocus ? null : CommonDataKeys.VIRTUAL_FILE_ARRAY.getData(dataContext);
                    if (files == null || files.length != 1) {
                        return null;
                    }
                    TargetForm targetForm = getTargetForm(project, targetElement);
                    if (targetForm == null || targetForm.form == null || targetForm.form.getDeclName() == null || targetForm.module == null) {
                        return null;
                    }
                    return targetForm;
                })
                .inSmartMode(project)
                .expireWith(this)
                .finishOnUiThread(ModalityState.defaultModalityState(), targetForm -> {
                    try {
                        // additional check to avoid reading the aggregate form and comparing it later
                        if (targetForm != null && (currentForm != targetForm.form || currentModule != targetForm.module)) {
                            formUnderCaretChanged(targetForm);
                        }
                    } catch (Exception ignored) {
                    }
                })
                .submit(AppExecutorUtil.getAppExecutorService());
    }
    
    public static TargetForm getTargetForm(Project project, PsiElement targetElement) {
        return DumbService.getInstance(project).runReadActionInSmartMode(() -> {
            if (targetElement != null) {
                LSFFormDeclaration formDeclaration = null;
                LSFModuleDeclaration module = null;
                LSFLocalSearchScope localScope = null;

                LSFFormExtend formExtend = PsiTreeUtil.getParentOfType(targetElement, LSFFormExtend.class);
                if (formExtend != null) {
                    localScope = LSFLocalSearchScope.createFrom(formExtend);
                    formDeclaration = ((LSFFormStatementImpl) formExtend).resolveFormDecl();
                } else {
                    LSFDesignStatement designStatement = PsiTreeUtil.getParentOfType(targetElement, LSFDesignStatement.class);
                    if (designStatement != null) {
                        localScope = LSFLocalSearchScope.createFrom(designStatement);
                        formDeclaration = designStatement.resolveFormDecl();
                    }
                }

                PsiFile containingFile = targetElement.getContainingFile();
                LSFFile file = null;
                if (containingFile instanceof LSFFile) {
                    module = ((LSFFile) containingFile).getModuleDeclaration();
                    file = (LSFFile) containingFile;
                }

                return new TargetForm(formDeclaration, module, localScope, file);
            }
            return null;
        });
    }
    
    private void formUnderCaretChanged(TargetForm targetForm) {
        if (!isLiveDesignEnabled() || !liveDesign.isManualMode()) {
            updateView(targetForm);
        }
    }

    public void updateView(TargetForm targetForm) {
        currentForm = targetForm.form;
        currentModule = targetForm.module;
        
        if (isLiveDesignEnabled()) {
            liveDesign.scheduleRebuild(targetForm.form, targetForm.file);
        } else if (isEmbeddedDesignEnabled()) {
            embeddedDesign.scheduleRebuild(targetForm);
        } else {
            reportsPanel.update(targetForm.form);
        }
    }

    public boolean isLiveDesignEnabled() {
        return getSelectedIndex() == 0;
    }
    
    public boolean isEmbeddedDesignEnabled() {
        return getSelectedIndex() == 1;
    }
    
    public boolean isReportsTabEnabled() {
        return getSelectedIndex() == 2;
    }
    
    public static void openFormUnderCaretDesign(Project project, Consumer<TargetForm> formConsumer) {
        Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();

        if (editor != null) {
            DataContext dataContext = DataManager.getInstance().getDataContext(editor.getComponent());

            new Task.Backgroundable(project, "Reading form") {
                PsiElement targetElement;
                TargetForm targetForm;

                @Override
                public void onSuccess() {
                    if (targetForm != null && targetForm.form != null) {
                        formConsumer.accept(targetForm);
                    }
                }

                @Override
                public void run(@NotNull ProgressIndicator indicator) {
                    targetElement = DumbService.getInstance(project).runReadActionInSmartMode(() -> ConfigurationContext.getFromContext(dataContext, ActionPlaces.UNKNOWN).getPsiLocation());
                    targetForm = DesignView.getTargetForm(project, targetElement);
                }
            }.queue();
        }
    }
    
    public static class TargetForm {
        public LSFFormDeclaration form;
        public LSFModuleDeclaration module;
        public LSFLocalSearchScope localScope;
        public LSFFile file;
        
        public TargetForm(LSFFormDeclaration form, LSFModuleDeclaration module, LSFLocalSearchScope localScope, LSFFile file) {
            this.form = form;
            this.module = module;
            this.localScope = localScope;
            this.file = file;
        }

        @Override
        public boolean equals(Object obj) {
            if (obj instanceof TargetForm) {   
                TargetForm tfObj = (TargetForm) obj;
                return tfObj.form == this.form 
                        && tfObj.module == this.module 
                        && BaseUtils.nullEquals(tfObj.localScope, this.localScope) 
                        && BaseUtils.nullEquals(tfObj.file, this.file);
            }
            return false;
        }
    }
}
