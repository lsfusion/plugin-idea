package com.lsfusion.dependencies;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.FileEditorManagerEvent;
import com.intellij.openapi.fileEditor.FileEditorManagerListener;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.progress.impl.BackgroundableProcessIndicator;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.util.Disposer;
import com.intellij.psi.*;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.jcef.JBCefApp;
import com.intellij.ui.jcef.JBCefBrowser;
import com.lsfusion.LSFIcons;
import com.lsfusion.design.ui.FlexPanel;
import com.lsfusion.lang.classes.LSFClassSet;
import com.lsfusion.lang.psi.*;
import com.lsfusion.lang.psi.declarations.*;
import com.lsfusion.lang.psi.impl.LSFClassStatementImpl;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.*;
import java.awt.event.HierarchyEvent;
import java.util.*;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static java.util.stream.Collectors.joining;

public class UMLDiagramView implements Disposable {
    // an exact version with its subresource integrity hash, so that the CDN cannot hand over different code
    private static final String MERMAID_URL = "https://cdn.jsdelivr.net/npm/mermaid@10.9.8/dist/mermaid.min.js";
    private static final String MERMAID_INTEGRITY = "sha384-N3QqR/7q+xm3BGX+CBbNI8AUmRRqcsDzToy+0z1NLDI0QmTKW8zvwLvqulJgk3dP";

    private final Project project;
    // null when the IDE runs without JCEF: the diagram is not shown, the Mermaid export still works
    private final @Nullable JBCefBrowser browser;
    private final JPanel mainPanel;

    JBCheckBox requiredCheckBox;

    public UMLDiagramView(Project project) {
        this.project = project;
        this.browser = JBCefApp.isSupported() ? new JBCefBrowser() : null;

        mainPanel = new JPanel(new BorderLayout());

        FlexPanel toolboxPanel = new FlexPanel(false);

        JButton updateButton = new JButton(LSFIcons.Design.REFRESH);
        updateButton.addActionListener(e -> updateDiagram());
        toolboxPanel.add(updateButton);

        JButton zoomInButton = new JButton(LSFIcons.DEPENDENCY_ZOOM_IN);
        zoomInButton.addActionListener(e -> zoom(1));
        toolboxPanel.add(zoomInButton);

        JButton resetZoomButton = new JButton(LSFIcons.DEPENDENCY_ACTUAL_ZOOM);
        resetZoomButton.addActionListener(e -> zoom(0));
        toolboxPanel.add(resetZoomButton);

        JButton zoomOutButton = new JButton(LSFIcons.DEPENDENCY_ZOOM_OUT);
        zoomOutButton.addActionListener(e -> zoom(-1));
        toolboxPanel.add(zoomOutButton);

        requiredCheckBox = new JBCheckBox("Include Required");
        requiredCheckBox.setBorder(BorderFactory.createEmptyBorder(6, 0, 6, 0));
        toolboxPanel.add(requiredCheckBox);

        JButton exportButton = new JButton(LSFIcons.GRAPH_EXPORT);
        exportButton.addActionListener(e -> export());
        toolboxPanel.add(exportButton);

        mainPanel.add(toolboxPanel, BorderLayout.NORTH);
        if (browser == null) {
            mainPanel.add(new JBLabel("The class diagram needs JCEF, which is not available in this IDE", SwingConstants.CENTER), BorderLayout.CENTER);
            return;
        }
        mainPanel.add(browser.getComponent(), BorderLayout.CENTER);

        updateDiagram();

        // The subscription lives from the first opening of the tool window until the project is closed, also while the
        // tool window is hidden or shows another tab: an editor switch rebuilds only a diagram on screen, and one that
        // missed a switch is rebuilt once it is shown again
        project.getMessageBus().connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, new FileEditorManagerListener() {
            @Override
            public void selectionChanged(@NotNull FileEditorManagerEvent event) {
                if (mainPanel.isShowing())
                    updateDiagram();
                else
                    stale = true;
            }
        });
        mainPanel.addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && mainPanel.isShowing() && stale) {
                // later: selecting the Class Diagram tab rebuilds the diagram anyway (redraw), right after this event
                ApplicationManager.getApplication().invokeLater(() -> {
                    if (stale && mainPanel.isShowing())
                        updateDiagram();
                });
            }
        });
    }

    // the editor selected changed while the diagram was off screen; touched on the EDT only
    private boolean stale;
    private @Nullable ProgressIndicator updating;

    @Override
    public void dispose() {
        if (browser != null) {
            Disposer.dispose(browser);
        }
    }

    public void redraw() {
        updateDiagram();
    }

    public JPanel getComponent() {
        return mainPanel;
    }

    private void updateDiagram() {
        if (browser == null) {
            return;
        }
        stale = false;
        zoomLevel = 1;
        // the update for an editor selected earlier is of no use anymore, and finished after this one it would show its diagram
        if (updating != null) {
            updating.cancel();
        }
        Task.Backgroundable task = new Task.Backgroundable(project, "Updating UML Diagram", true) {
            @Override
            public void run(@NotNull ProgressIndicator progressIndicator) {
                ApplicationManager.getApplication().runReadAction(() -> {
                    String uml = generateUML();
                    progressIndicator.checkCanceled();
                    browser.loadHTML(uml != null ? ("<!DOCTYPE html>\n" +
                            "<html>\n" +
                            "<head>\n" +
                            "  <meta charset=\"UTF-8\">\n" +
                            "  <style>\n" +
                            "    #diagram-container {\n" +
                            "      overflow: auto;\n" +
                            "      height: 95vh;\n" +
                            "    }\n" +
                            "\n" +
                            "    #diagram-scale-wrapper {\n" +
                            "      transform-origin: top left;\n" +
                            "    }\n" +
                            "  </style>\n" +
                            "</head>\n" +
                            "<body>\n" +
                            "  <div id=\"diagram-container\">\n" +
                            "    <div id=\"diagram-scale-wrapper\">\n" +
                            "      <div class=\"mermaid\">\n" + uml + "</div>\n" +
                            "    </div>\n" +
                            "  </div>\n" +
                            // after the container, so that onerror finds it; it also fires when the integrity check fails
                            "  <script src=\"" + MERMAID_URL + "\" integrity=\"" + MERMAID_INTEGRITY + "\" crossorigin=\"anonymous\"\n" +
                            "          onerror=\"document.getElementById('diagram-container').textContent = 'Mermaid could not be loaded from " + MERMAID_URL + ". The class diagram needs access to it.'\"></script>\n" +
                            "  <script>\n" +
                            "    if (window.mermaid) mermaid.initialize({ maxTextSize: 150000, startOnLoad: true });\n" +
                            "  </script>\n" +
                            "</body>\n" +
                            "</html>") : "");
                });
            }
        };
        updating = new BackgroundableProcessIndicator(task);
        ProgressManager.getInstance().runProcessWithProgressAsynchronously(task, updating);
    }

    private void export() {
        String uml = generateUML();
        if (uml != null) {
            new ExportUMLDialog(uml).show();
        }
    }

    private String generateUML() {
        AtomicReference<String> result = new AtomicReference<>();
        Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
        if (editor != null) {
            PsiFile file = PsiManager.getInstance(project).findFile(editor.getVirtualFile());
            if (file instanceof LSFFile) {
                Map<String, List<PropertyOrAction>> classPropOrActionMap = new LinkedHashMap<>();
                Map<String, List<String>> classExtendsMap = new LinkedHashMap<>();

                for (LSFFile moduleFile : getModuleFiles((LSFFile) file, requiredCheckBox.isSelected(), new LinkedHashSet<>())) {
                    for (PsiElement child : (moduleFile).getStatements()) {
                        ProgressManager.checkCanceled();
                        if (child instanceof LSFClassStatementImpl cls) {
                            if (!cls.isInMetaDecl()) {
                                String className = cls.getClassName();
                                // getClassName() is null for incomplete declarations (e.g. mid-typing)
                                if (className != null && !classPropOrActionMap.containsKey(className)) {
                                    classPropOrActionMap.put(className, new ArrayList<>());
                                    List<String> classExtends = cls.getExtends().stream().map(c -> c.name).filter(Objects::nonNull).collect(Collectors.toList());
                                    if (!classExtends.isEmpty()) {
                                        classExtendsMap.put(className, classExtends);
                                    }
                                }
                            }
                        } else if (child instanceof LSFExplicitInterfaceActionOrPropStatement property) {
                            if (!property.isInMetaDecl()) {
                                List<LSFClassSet> params = property.getDeclaration().resolveParamClasses();
                                if (params != null && !params.isEmpty()) {
                                    String signature = params.size() > 1 ?
                                            "(" + params.subList(1, params.size()).stream().map(c -> c != null ? String.valueOf(c) : "?").collect(joining(", ")) + ")"
                                            : "";

                                    String value = null;
                                    if (property instanceof LSFExplicitInterfacePropStatement) {
                                        Set<String> valueClasses = ((LSFExplicitInterfacePropStatement) property).getExplicitValues();
                                        if (!valueClasses.isEmpty())
                                            value = String.join(",", valueClasses);
                                    } else {
                                        value = "";
                                    }
                                    if (value != null) {
                                        PropertyOrAction propertyOrAction = new PropertyOrAction(property.getName(), signature, value, property.isAction());
                                        classPropOrActionMap.computeIfAbsent(String.valueOf(params.get(0)), k -> new ArrayList<>()).add(propertyOrAction);
                                    }
                                }
                            }
                        }
                    }
                }

                StringBuilder mermaid = new StringBuilder();
                for (Map.Entry<String, List<PropertyOrAction>> entry : classPropOrActionMap.entrySet()) {
                    String properties = entry.getValue().stream().filter(p -> !p.isAction).map(String::valueOf).collect(Collectors.joining("\n"));
                    String actions = entry.getValue().stream().filter(p -> p.isAction).map(String::valueOf).collect(Collectors.joining("\n"));
                    String fields = (properties.isEmpty() && actions.isEmpty() ? "" : ("{\n" + properties + actions + "\n}"));
                    String classEntry = "class " + getClassName(entry.getKey()) + fields + "\n";
                    mermaid.append(classEntry);
                }
                for (Map.Entry<String, List<String>> entry : classExtendsMap.entrySet()) {
                    for (String extend : entry.getValue()) {
                        String extendClassEntry = getClassName(entry.getKey()) + " --> " + getClassName(extend) + "\n";
                        mermaid.append(extendClassEntry);
                    }
                }
                result.set(mermaid.isEmpty() ? null : ("classDiagram\n" + mermaid));
            }
        }
        return result.get();
    }

    double zoomLevel = 1;

    private void zoom(int iterations) {
        if (browser == null) {
            return;
        }
        switch (iterations) {
            case 1:
                zoomLevel = zoomLevel * 1.2;
                break;
            case 0:
                zoomLevel = 1;
                break;
            case -1:
                zoomLevel = zoomLevel * 0.8;
                break;
        }
        browser.getCefBrowser().executeJavaScript(
                "document.getElementById(\"diagram-scale-wrapper\").style.transform = `scale(" + zoomLevel + ")`;",
                browser.getCefBrowser().getURL(), 0
        );
    }

    private LinkedHashSet<LSFFile> getModuleFiles(LSFFile file, boolean required, LinkedHashSet<LSFFile> files) {
        if (!files.contains(file)) {
            files.add(file);
            if (required) {
                for (LSFModuleDeclaration module : file.getModuleDeclaration().getRequireModules()) {
                    files.addAll(getModuleFiles(module.getLSFFile(), true, files));
                }
            }
        }
        return files;
    }

    private String getClassName(String className) {
        //forbidden symbols: []
        return className.matches(".*[\\[\\]].*") ? ("`" + className + "`") : className;
    }

    private static class PropertyOrAction {
        private final String name;
        private final String signature;
        private final String value;
        private final boolean isAction;

        public PropertyOrAction(String name, String signature, String value, boolean isAction) {
            this.name = name;
            this.signature = signature;
            this.value = value;
            this.isAction = isAction;
        }

        public String toString() {
            return "+ " + name + signature + (value.isEmpty() ? "" : (" : " + value));
        }
    }

    public class ExportUMLDialog extends DialogWrapper {
        private final String text;

        public ExportUMLDialog(String text) {
            super(project);
            this.text = text;
            init();
            setTitle("UML Diagram");
        }

        @Override
        protected @Nullable JComponent createCenterPanel() {
            JTextPane sourceTextPane = new JTextPane();
            sourceTextPane.setText(text);
            sourceTextPane.setBackground(null);
            sourceTextPane.setEditable(false);
            return new JBScrollPane(sourceTextPane);
        }
    }
}

