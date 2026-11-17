package com.lsfusion.design.model;

import com.intellij.openapi.project.Project;
import com.lsfusion.LSFIcons;
import com.lsfusion.design.model.entity.FormEntity;
import com.lsfusion.design.ui.FlexPanel;
import com.lsfusion.design.ui.JComponentPanel;
import com.lsfusion.design.ui.ToolbarGridButton;

import javax.swing.*;
import java.util.HashSet;
import java.util.Map;

public class OrdersView extends ComponentView {
    public OrdersView() {
        super("");
    }

    @Override
    public String getCaption() {
        return "Orders";
    }

    @Override
    public Icon getIcon() {
        return LSFIcons.NUMBER_SORT;
    }

    @Override
    protected JComponentPanel createWidgetImpl(Project project, FormEntity formEntity, Map<ComponentView, Boolean> selection, Map<ComponentView, JComponentPanel> componentToWidget, JComponentPanel oldWidget, HashSet<ComponentView> recursionGuard) {
        FlexPanel panel = new FlexPanel(false);
        panel.add(new ToolbarGridButton(LSFIcons.NUMBER_SORT));
        return panel;
    }
}
