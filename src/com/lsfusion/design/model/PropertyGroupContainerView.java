package com.lsfusion.design.model;

public interface PropertyGroupContainerView {
    String getSID();

    String getPropertyGroupContainerSID();
    
    ContainerView getFiltersContainer();
    ComponentView getFilterControlsComponent();
    ComponentView getOrdersComponent();
}
