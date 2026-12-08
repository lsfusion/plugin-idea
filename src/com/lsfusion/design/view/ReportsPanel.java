package com.lsfusion.design.view;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.MessageType;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiFile;
import com.lsfusion.LSFIcons;
import com.lsfusion.design.ui.FlexPanel;
import com.lsfusion.lang.psi.declarations.LSFFormDeclaration;
import com.lsfusion.reports.ReportUtils;
import lsfusion.server.physics.dev.debug.DebuggerService;
import org.jetbrains.annotations.NotNull;

import javax.swing.*;
import java.awt.*;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static com.lsfusion.debug.DebugUtils.debugProcess;
import static com.lsfusion.debug.DebugUtils.getDebuggerService;

// The report files are searched for, created and deleted in background tasks, and those hand every change of the
// panel, popups and dialogs included, to the EDT
public class ReportsPanel extends FlexPanel {
    private Project project;

    protected boolean wasActivated = false;
    
    private JLabel formNameLabel;
    private final String formLabelFormat = "Form: %s";
    
    private JButton createReportButton;
    private JButton editReportButton;
    private JButton deleteReportButton;

    private LSFFormDeclaration form;
    
    public ReportsPanel(Project project) {
        super(true);
        this.project = project;

        formNameLabel = new JLabel(String.format(formLabelFormat, ""));
        formNameLabel.setBorder(BorderFactory.createEmptyBorder(2, 3, 3, 0));

        createReportButton = new JButton("Create Report", LSFIcons.EDIT_AUTO_REPORT);
        createReportButton.setToolTipText("Create Default Report Design");
        createReportButton.addActionListener(e -> {
            createReports();
        });

        editReportButton = new JButton("Edit Report", LSFIcons.EDIT_REPORT);
        editReportButton.setToolTipText("Edit Report Design");
        editReportButton.addActionListener(e -> {
            editReports();
        });

        deleteReportButton = new JButton("Delete Report", LSFIcons.DELETE_REPORT);
        deleteReportButton.setToolTipText("Delete Report Design");
        deleteReportButton.addActionListener(e -> {
            deleteReports();
        });

        add(formNameLabel);
        add(createReportButton);
        add(editReportButton);
        add(deleteReportButton);
        
        refreshButtons();
    }

    public void onActivated() {
        if (!wasActivated) {
            wasActivated = true;
            DesignView.openFormUnderCaretDesign(project, targetForm -> update(targetForm.form));
        }
    }
    
    public void update(LSFFormDeclaration form) {
        this.form = form;
        formNameLabel.setText(String.format(formLabelFormat, form.getDeclName()));
        refreshButtons();
    }
    
    private boolean hasReportFiles(LSFFormDeclaration form) {
        return form != null && DumbService.getInstance(project).runReadActionInSmartMode(() -> ReportUtils.hasReportFiles(form));
    }

    private void refreshButtons() {
        LSFFormDeclaration form = this.form;
        new Task.Backgroundable(project, "Searching for report files") {
            private boolean hasReportFiles;

            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                hasReportFiles = hasReportFiles(form);
            }

            @Override
            public void onSuccess() {
                refreshButtons(form, hasReportFiles);
            }
        }.queue();
    }

    // the searches for the forms set one after another run in parallel and may end in any order, so the answer about
    // a form set earlier is dropped
    private void refreshButtons(LSFFormDeclaration form, boolean hasReportFiles) {
        if (form != this.form) {
            return;
        }

        createReportButton.setText(hasReportFiles ? "Re-create Report" : "Create Report");
        createReportButton.setEnabled(form != null);

        editReportButton.setEnabled(hasReportFiles);

        deleteReportButton.setEnabled(hasReportFiles);
    }
    
    private void createReports() {
        if (debugProcess == null) {
            JBPopupFactory.getInstance().createHtmlTextBalloonBuilder("Start server to create reports", MessageType.ERROR, null).createBalloon().showInCenterOf(createReportButton);
            return;
        }

        LSFFormDeclaration form = this.form;
        new Task.Backgroundable(project, "Creating report files") {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                try {
                    if (hasReportFiles(form) && confirmDeleteLater()) {
                        deleteReportFiles(form);
                    }

                    DebuggerService debuggerService = getDebuggerService();
                    if (debuggerService != null) {
                        String reportFiles = (String) debuggerService.evalServer("run() {createAutoReport('" +
                                DumbService.getInstance(project).runReadActionInSmartMode(() -> form.getCanonicalName()) +
                                "');}");
                        if (reportFiles != null) {
                            for (String file : reportFiles.split(";")) {
                                Desktop.getDesktop().open(new File(file));
                            }
                            ApplicationManager.getApplication().invokeLater(() -> refreshButtons(form, true));
                        }
                    }
                } catch (Exception ex) {
                    ApplicationManager.getApplication().invokeLater(() -> JBPopupFactory.getInstance().createMessage("Can't create report files: " + ex.getMessage()).show(createReportButton));
                }
            }
        }.queue();
    }

    private void editReports() {
        new Task.Backgroundable(project, "Searching for report files") {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                for (PsiFile file : ReportUtils.findReportFiles(form)) {
                    String path = file.getVirtualFile().getCanonicalPath();
                    if(path != null) {
                        try {
                            Desktop.getDesktop().open(new File(path));
                        } catch (Exception ex) {
                            ApplicationManager.getApplication().invokeLater(() -> JBPopupFactory.getInstance().createMessage("Can't open report files: " + ex.getMessage()).show(editReportButton));
                        }
                    }
                }
            }
        }.queue();
    }

    private void deleteReports() {
        if (!confirmDelete()) {
            return;
        }

        LSFFormDeclaration form = this.form;
        new Task.Backgroundable(project, "Searching for report files") {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                deleteReportFiles(form);
            }
        }.queue();
    }

    private boolean confirmDelete() {
        return JOptionPane.showConfirmDialog(JOptionPane.getRootFrame(),
                "Are you sure you want to delete existing report design?", "Jasper reports", JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION;
    }

    // asks on the EDT from a background task, which waits for the answer
    private boolean confirmDeleteLater() {
        boolean[] confirmed = new boolean[1];
        ApplicationManager.getApplication().invokeAndWait(() -> confirmed[0] = confirmDelete());
        return confirmed[0];
    }

    // Through the VFS, not past it: the IDE then forgets the files at once (the buttons, which search the IDE's index,
    // and the editors open on them), and the deletion goes to Local History. Called from a background task.
    private void deleteReportFiles(LSFFormDeclaration form) {
        List<VirtualFile> files = new ArrayList<>();
        for (PsiFile file : ReportUtils.findReportFiles(form)) {
            VirtualFile virtualFile = file.getVirtualFile();
            if (virtualFile != null) {
                files.add(virtualFile);
            }
        }
        if (files.isEmpty()) {
            return;
        }

        ApplicationManager.getApplication().invokeAndWait(() -> {
            boolean deleted = false;
            for (VirtualFile file : files) {
                if (file.isValid()) {
                    try {
                        WriteCommandAction.writeCommandAction(project).withName("Delete Report Design").run(() -> file.delete(this));
                        deleted = true;
                    } catch (IOException ex) {
                        JBPopupFactory.getInstance().createMessage("Can't delete report files: " + ex.getMessage()).show(deleteReportButton);
                    }
                }
            }
            if (deleted) {
                refreshButtons(form, false);
            }
        });
    }
}
