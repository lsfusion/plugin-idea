package com.lsfusion.lang.psi.declarations.impl;

import com.intellij.lang.ASTNode;
import com.lsfusion.lang.classes.LSFClassSet;
import com.lsfusion.lang.psi.LSFId;
import com.lsfusion.lang.psi.LSFSimpleName;
import com.lsfusion.lang.psi.LSFStringLiteral;
import com.lsfusion.lang.psi.declarations.LSFColumnDeclaration;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public abstract class LSFColumnDeclarationImpl extends LSFExprParamDeclarationImpl implements LSFColumnDeclaration {

    protected LSFColumnDeclarationImpl(@NotNull ASTNode node) {
        super(node);
    }

    @Nullable
    protected abstract LSFSimpleName getSimpleName();

    @Nullable
    protected abstract LSFStringLiteral getStringLiteral();

    @Nullable
    @Override
    public LSFId getNameIdentifier() {
        return getSimpleName();
    }

    @Override
    public String getDeclName() {
        LSFStringLiteral literal = getStringLiteral();
        return literal != null ? literal.getValue() : super.getDeclName();
    }

    @Nullable
    @Override
    public LSFClassSet resolveClass() {
        return null; // an ID is never an argument, so its class is not needed
    }
}
