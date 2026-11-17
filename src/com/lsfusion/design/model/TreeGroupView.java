package com.lsfusion.design.model;

import com.intellij.designer.model.Property;
import com.intellij.openapi.project.Project;
import com.intellij.ui.components.JBScrollPane;
import com.lsfusion.LSFIcons;
import com.lsfusion.design.FormView;
import com.lsfusion.design.model.entity.FormEntity;
import com.lsfusion.design.model.entity.GroupObjectEntity;
import com.lsfusion.design.model.entity.TreeGroupEntity;
import com.lsfusion.design.properties.ReflectionProperty;
import com.lsfusion.design.ui.FlexAlignment;
import com.lsfusion.design.ui.JComponentPanel;

import javax.swing.*;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/*adding new property:
1. add to PROPERTIES
2. create field
3. create getter if needed for old design preview (not expert)
4. create setter in Proxy*/

public class TreeGroupView extends ComponentView implements PropertyGroupContainerView {
    public static final List<Property> PROPERTIES = addToList(
            ComponentView.PROPERTIES,
            new ReflectionProperty("autoSize").setExpert(),
            new ReflectionProperty("boxed").setExpert(),
            new ReflectionProperty("expandOnClick"), //deprecated since 6.2
            new ReflectionProperty("hierarchicalWidth").setExpert(),
            new ReflectionProperty("hierarchicalCaption").setExpert(),
            new ReflectionProperty("headerHeight").setExpert(), //deprecated since 6.2
            new ReflectionProperty("captionHeight").setExpert(),
            new ReflectionProperty("resizeOverflow").setExpert(),
            new ReflectionProperty("resizeShrink").setExpert(),
            new ReflectionProperty("lineWidth").setExpert(),
            new ReflectionProperty("lineHeight").setExpert()
    );

    @Override
    public List<Property> getProperties() {
        return PROPERTIES;
    }
    
    public TreeGroupEntity entity;

    public ToolbarView toolbarSystem;
    public ContainerView filtersContainer;
    public ComponentView filterControls;
    public ComponentView orders;

    private TreeGroupTableModel model = new TreeGroupTableModel();

    public boolean autoSize;

    public boolean boxed;

    public boolean expandOnClick;
    public int hierarchicalWidth;
    public String hierarchicalCaption;

    public int headerHeight;
    public int captionHeight;

    public boolean resizeOverflow;
    public boolean resizeShrink;

    public int lineWidth;
    public int lineHeight;

    public TreeGroupView(TreeGroupEntity entity) {
        super(entity.sID);

        this.entity = entity;
        toolbarSystem = new ToolbarView(true);

        filtersContainer = new ContainerView();
        filtersContainer.horizontal = true;
        filtersContainer.setAlignment(FlexAlignment.STRETCH);
        filtersContainer.setCaption("Filters");

        filterControls = new FilterControlsView();
        filterControls.setAlignment(FlexAlignment.STRETCH);

        orders = new OrdersView();
        orders.setAlignment(FlexAlignment.STRETCH);
    }

    @Override
    public double getBaseDefaultFlex(FormEntity formEntity) {
        return 1;
    }

    @Override
    public FlexAlignment getBaseDefaultAlignment(ContainerView container) {
        return FlexAlignment.STRETCH;
    }

    @Override
    public String getCaption() {
        return "Tree";
    }

    @Override
    public Icon getIcon() {
        return LSFIcons.Design.TREE_GROUP;
    }

    @Override
    protected JComponentPanel createWidgetImpl(Project project, FormEntity formEntity, Map<ComponentView, Boolean> selection, Map<ComponentView, JComponentPanel> componentToWidget, JComponentPanel oldWidget, HashSet<ComponentView> recursionGuard) {
        JBScrollPane scrollPane = new JBScrollPane(new TreeGroupTable(this, model)) {
            @Override
            public boolean isValidateRoot() {
                return false;
            }
        };

        return new JComponentPanel(scrollPane);
    }

    public void addPropertyDraw(GroupObjectView groupObject, PropertyDrawView property, List<PropertyDrawView> formProperties) {
        model.addPropertyDraw(groupObject, property, formProperties);
        toolbarSystem.visible = true;
    }

    public int calculateSize() {
        int size = 0;
        for (GroupObjectEntity groupObject : entity.groups) {
            size += groupObject.isParent ? 35 * 4 : 35;
        }
        return size;
    }

    @Override
    public String getPropertyGroupContainerSID() {
        return FormView.getTreeSID(entity.sID);
    }

    @Override
    public ContainerView getFiltersContainer() {
        return filtersContainer;
    }

    @Override
    public ComponentView getFilterControlsComponent() {
        return filterControls;
    }

    @Override
    public ComponentView getOrdersComponent() {
        return orders;
    }

    public void addFilter(FilterView filter) {
        filtersContainer.add(filter);
    }
}
