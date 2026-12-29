package com.lsfusion.lang;

import com.intellij.codeInsight.FileModificationService;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInspection.util.IntentionFamilyName;
import com.intellij.codeInspection.util.IntentionName;
import com.intellij.lang.annotation.AnnotationBuilder;
import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.Annotator;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.lang.properties.psi.PropertiesFile;
import com.intellij.lang.properties.references.I18nUtil;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.CommandProcessor;
import com.intellij.openapi.command.undo.UndoUtil;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.colors.CodeInsightColors;
import com.intellij.openapi.editor.colors.TextAttributesKey;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtil;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Pair;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiReference;
import com.intellij.psi.impl.source.tree.LeafPsiElement;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.util.IncorrectOperationException;
import com.lsfusion.actions.ShowErrorsAction;
import com.lsfusion.completion.ASTCompletionContributor;
import com.lsfusion.design.model.ContainerType;
import com.lsfusion.design.model.FontInfo;
import com.lsfusion.design.ui.FlexAlignment;
import com.lsfusion.lang.classes.*;
import com.lsfusion.lang.meta.MetaNestingLineMarkerProvider;
import com.lsfusion.lang.highlight.LSFHighlightingColors;
import com.lsfusion.lang.psi.*;
import com.lsfusion.lang.psi.context.FormContext;
import com.lsfusion.lang.psi.context.ExprsContextModifier;
import com.lsfusion.lang.psi.declarations.*;
import com.lsfusion.lang.psi.extend.LSFClassExtend;
import com.lsfusion.lang.psi.extend.LSFExtend;
import com.lsfusion.lang.psi.impl.LSFClassDeclImpl;
import com.lsfusion.lang.psi.impl.LSFLocalPropertyDeclarationNameImpl;
import com.lsfusion.lang.psi.declarations.impl.LSFStatementActionDeclarationImpl;
import com.lsfusion.lang.psi.references.*;
import com.lsfusion.lang.psi.references.impl.LSFFullNameReferenceImpl;
import com.lsfusion.lang.psi.references.impl.LSFReferenceImpl;
import com.lsfusion.lang.typeinfer.LSFExClassSet;
import com.lsfusion.util.BaseUtils;
import com.lsfusion.inspections.LSFProblemsVisitor;
import com.lsfusion.util.LSFPsiUtils;
import com.lsfusion.util.LSFStringUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.*;
import java.util.List;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.lsfusion.util.JavaPsiUtils.hasSuperClass;
import static java.lang.String.format;

public class LSFReferenceAnnotator extends LSFVisitor implements Annotator {
    public static final String ACTION_FQN = "lsfusion.server.logics.action.Action";

    private AnnotationHolder myHolder;
    public boolean errorsSearchMode = false;
    public boolean warningsSearchMode = false;
    public SearchMessageConsumer searchMessageConsumer;

    public interface SearchMessageConsumer {
        void accept(PsiElement element, String text, LSFErrorLevel level);
    }

    private final LSFProblemsVisitor.DeprecationConsumer deprecationLiveSink = (element, version, text, fix) -> {
        if (warningsSearchMode) {
            addWarningAnnotation(element, text, CodeInsightColors.DEPRECATED_ATTRIBUTES, fix != null ? Collections.singletonList(fix) : null);
        }
    };

    @Override
    public void annotate(@NotNull PsiElement psiElement, AnnotationHolder holder) {
        if (psiElement instanceof LSFElement lsfElement && lsfElement.isInLibrarySources()) {
            return;
        }

        // The platform keeps one instance of an annotator and calls it from several threads at once, so the holder
        // goes to a visitor of this call rather than to a field of the shared instance
        LSFReferenceAnnotator visitor = new LSFReferenceAnnotator();
        visitor.errorsSearchMode = errorsSearchMode;
        visitor.warningsSearchMode = warningsSearchMode;
        visitor.searchMessageConsumer = searchMessageConsumer;
        visitor.myHolder = holder;
        try {
            psiElement.accept(visitor);
            LSFProblemsVisitor.visitDeprecations(psiElement, visitor.deprecationLiveSink);
        } finally {
            visitor.myHolder = null;
        }
    }

    @Override
    public void visitElement(@NotNull PsiElement o) {
        if (o instanceof LeafPsiElement) { // фокус в том что побеждает наибольший приоритет, но важно следить что у верхнего правила всегда приоритет выше, так как в противном случае annotator просто херится
            TextAttributesKey metaBackground = getMetaBackground(o);
            if (metaBackground != null) {
                addSilentInfoAnnotation(o, metaBackground);
            }
        }
    }

    @Override
    public void visitPropertyUsage(@NotNull LSFPropertyUsage o) {
        super.visitPropertyUsage(o);
        checkIndirectUsage(o);
    }

    @Override
    public void visitActionUsage(@NotNull LSFActionUsage o) {
        super.visitActionUsage(o);
        checkIndirectUsage(o);
    }

    @Override
    public void visitNoParamsActionUsage(@NotNull LSFNoParamsActionUsage o) {
        super.visitNoParamsActionUsage(o);
        LSFActionDeclaration actionDecl = o.getActionUsage().resolveDecl();
        if (actionDecl != null) {
            List<LSFClassSet> paramClasses = actionDecl.resolveParamClasses();
            if (paramClasses != null && !paramClasses.isEmpty()) {
                addUnderscoredError(o, "Action cannot have parameters in NAVIGATOR");
            }
        }
    }

    @Override
    public void visitPropertyElseActionUsage(@NotNull LSFPropertyElseActionUsage o) {
        super.visitPropertyElseActionUsage(o);
        checkIndirectUsage(o);
        checkVoidActionUsageInExpression(o);
    }

    public void checkIndirectUsage(@NotNull LSFActionOrPropReference o) {
        if (checkReference(o) && !o.isDirect())
            addIndirectProp(o);
    }

    @Override
    public void visitFormPropertyDrawUsage(@NotNull LSFFormPropertyDrawUsage o) {
        super.visitFormPropertyDrawUsage(o);
        checkReference(o);
    }

    @Override
    public void visitPropertyDrawOrPropertyExpr(@NotNull LSFPropertyDrawOrPropertyExpr o) {
        super.visitPropertyDrawOrPropertyExpr(o);
        if (o.getReference() instanceof LSFReference reference) {
            checkReference(reference);
        } else if (o.getNode().findChildByType(LSFTypes.USER) != null) {
            // a USER order / filter requires a property on the form, an arbitrary expression can only be FIXED
            LSFPropertyExpression expression = o.getPropertyExpression();
            if (expression != null) {
                addUnderscoredError(o, expression.getTextRange(), "Unable to resolve user property");
            }
        }
    }

    @Override
    public void visitFormElseNoParamsActionReference(@NotNull LSFFormElseNoParamsActionReference o) {
        super.visitFormElseNoParamsActionReference(o);
        checkReference(o);
    }

    @Override
    public void visitComponentUsage(@NotNull LSFComponentUsage o) {
        super.visitComponentUsage(o);
        checkReference(o);
    }

    @Override
    public void visitFormFormsComponentUsage(@NotNull LSFFormFormsComponentUsage o) {
        super.visitFormFormsComponentUsage(o);
        checkReference(o);
    }

    @Override
    public void visitConcatPropertyDefinition(@NotNull LSFConcatPropertyDefinition o) {
        super.visitConcatPropertyDefinition(o);
        LSFPropertyExpression separatorExpression = o.getPropertyExpression();
        if (separatorExpression != null) {
            LSFExClassSet type = separatorExpression.resolveValueClass(false);
            if (type != null && !(type.classSet instanceof StringClass)) {
                addUnderscoredError(separatorExpression, "Separator should be STRING");
            }
        }
    }

    @Override
    public void visitCustomClassUsage(@NotNull LSFCustomClassUsage o) {
        super.visitCustomClassUsage(o);
        checkReference(o);
    }

    @Override
    public void visitFormUsage(@NotNull LSFFormUsage o) {
        super.visitFormUsage(o);

        checkReference(o);
    }

    @Override
    public void visitTableUsage(@NotNull LSFTableUsage o) {
        super.visitTableUsage(o);

        checkReference(o);
    }

    @Override
    public void visitGroupUsage(@NotNull LSFGroupUsage o) {
        super.visitGroupUsage(o);

        checkReference(o);
    }

    @Override
    public void visitTreeGroupUsage(@NotNull LSFTreeGroupUsage o) {
        super.visitTreeGroupUsage(o);

        checkReference(o);
    }

    @Override
    public void visitIndexedSetting(@NotNull LSFIndexedSetting o) {
        super.visitIndexedSetting(o);
        LSFNonEmptyPropertyOptions options = (LSFNonEmptyPropertyOptions) o.getParent();
        PsiElement propertyStatement = options.getParent();
        if (propertyStatement instanceof LSFPropertyStatement && !((LSFPropertyStatement) propertyStatement).isStoredProperty()) {
            addUnderscoredError(o, "INDEXED property should be materialized");
        }
    }

    @Override
    public void visitWindowUsage(@NotNull LSFWindowUsage o) {
        super.visitWindowUsage(o);

        checkReference(o);
    }

    @Override
    public void visitNavigatorElementUsage(@NotNull LSFNavigatorElementUsage o) {
        super.visitNavigatorElementUsage(o);

        checkReference(o);
    }

    @Override
    public void visitPropertyExprObject(@NotNull LSFPropertyExprObject o) {
        super.visitPropertyExprObject(o);

        LSFPropertyCalcStatement propStatement = o.getPropertyCalcStatement();
        if(propStatement != null) {
            LSFExpressionUnfriendlyPD unfriend = propStatement.getExpressionUnfriendlyPD();
            if(unfriend != null) {
                if(unfriend.getAggrPropertyDefinition() != null || unfriend.getDataPropertyDefinition() != null) {
                    addUnderscoredError(o, "This operator cannot be used in []");
                }                    
            }
        }
    }

    @Override
    public void visitExprParameterNameUsage(@NotNull LSFExprParameterNameUsage o) {
        super.visitExprParameterNameUsage(o);

        checkReference(o);

        LSFClassName className = o.getClassParamDeclare().getClassName();
        if (o.resolveDecl() == o.getClassParamDeclare().getParamDeclare()) {
            if (className != null)
                addImplicitDecl(o);
            else
                addUntypedImplicitDecl(o);
        }

        if (className != null) {
            LSFExprParamReference parentRef = PsiTreeUtil.getParentOfType(o.resolveDecl(), LSFExprParamReference.class);
            if (o != parentRef && !isInMetaDecl(o)) {
                addUnderscoredError(o, "Redefinition of reference '" + o.getNameRef() + "'");
            }
        } else {
            LSFPropertyExprObject pExprObject = PsiTreeUtil.getParentOfType(o, LSFPropertyExprObject.class);
            if(pExprObject != null) {
                LSFExprParamDeclaration decl = o.resolveDecl();
                if(decl != null && isOuter(decl, pExprObject))
                    addOuterRef(o);
            }
        }
    }

    private void addOuterRef(PsiElement element) {
        addWarningAnnotation(element, "Outer param", LSFHighlightingColors.OUTER_PARAM, null);
    }

    public static boolean isOuter(LSFExprParamDeclaration decl, LSFPropertyExprObject pExprObject) {
        if(decl.getTextOffset() < pExprObject.getTextOffset())
            return true;

        if(decl instanceof LSFObjectDeclaration) // если объект то может быть и позже
            return decl.getTextOffset() > pExprObject.getTextOffset() + pExprObject.getTextLength();

        return false;
    }

    public static boolean isOuter(LSFExprParamDeclaration decl, PsiElement pExprObject) {
        if(decl.getTextOffset() < pExprObject.getTextOffset())
            return true;

        return false;
    }

    @Override
    public void visitObjectOrGroupObjectUsage(@NotNull LSFObjectOrGroupObjectUsage o) {
        super.visitObjectOrGroupObjectUsage(o);
        checkReference(o);
    }

    @Override
    public void visitGroupObjectUsage(@NotNull LSFGroupObjectUsage o) {
        super.visitGroupObjectUsage(o);
        checkReference(o);
    }

    @Override
    public void visitGroupSelector(@NotNull LSFGroupSelector o) {
        super.visitGroupSelector(o);
        LSFGroupDeclaration groupStatement = o.getGroupUsage().resolveDecl();
        if(groupStatement instanceof LSFGroupStatement) {
            if (((LSFGroupStatement) groupStatement).getNativeLiteral() != null) {
                addUnderscoredError(o, "Group " + o.getText() + " is NATIVE, group containers are not created for it");
            }
        }
    }

    @Override
    public void visitFilterGroupUsage(@NotNull LSFFilterGroupUsage o) {
        super.visitFilterGroupUsage(o);
        checkReference(o);
    }

    @Override
    public void visitObjectUsage(@NotNull LSFObjectUsage o) {
        super.visitObjectUsage(o);

        checkReference(o);
    }

    @Override
    public void visitSimpleName(@NotNull LSFSimpleName o) {
        super.visitSimpleName(o);

        if (o.getText().contains("##") && !isInMetaDecl(o)) {
            addUnderscoredError(o, "Name '" + o.getText() + "' contains forbidden symbols");
        }
    }

    public static boolean isInMetaUsage(PsiElement o) {
        return PsiTreeUtil.getParentOfType(o, LSFMetaCodeBody.class) != null;
        //&& PsiTreeUtil.getParentOfType(o, LSFMetaCodeStatement.class) == null
    }

    public static LSFMetaCodeDeclarationStatement getMetaDecl(PsiElement o) {
        return PsiTreeUtil.getParentOfType(o, LSFMetaCodeDeclarationStatement.class);
    }

    public static boolean isInMetaDecl(PsiElement o) {
        return getMetaDecl(o) != null;
        //&& PsiTreeUtil.getParentOfType(o, LSFMetaCodeStatement.class) == null
    }

    private void checkVoidActionUsageInExpression(@NotNull LSFPropertyElseActionUsage usage) {
        if (PsiTreeUtil.getParentOfType(usage, LSFJoinPropertyDefinition.class) == null) {
            return;
        }

        LSFActionOrPropDeclaration declaration = usage.resolveDecl();
        if (declaration instanceof LSFStatementActionDeclarationImpl) {
            if (!((LSFStatementActionDeclarationImpl) declaration).hasExplicitReturn()) {
                addUnderscoredErrorWithResolving(usage, format("Action '%s' has no return value", declaration.getDeclName()));
            }
        }
    }

    @Override
    public void visitBooleanLiteral(@NotNull LSFBooleanLiteral o) {
        super.visitBooleanLiteral(o);
        if ("FALSE".equals(o.getText()) && PsiTreeUtil.getParentOfType(o, LSFDesignStatement.class) == null) {
            addFalseToBooleanError(o);
        }
    }

    private void checkMetaNestingUsage(@NotNull PsiElement o) {
        if (MetaNestingLineMarkerProvider.resolveNestingLevel(o) > 1) {
            addSilentInfoAnnotation(o, LSFHighlightingColors.META_NESTING_USAGE);
        }
    }

    @Override
    public void visitMetaCodeStatementHeader(@NotNull LSFMetaCodeStatementHeader o) {
        super.visitMetaCodeStatementHeader(o);

        checkMetaNestingUsage(o);
    }

    @Override
    public void visitMetaCodeStatementSemi(@NotNull LSFMetaCodeStatementSemi o) {
        super.visitMetaCodeStatementSemi(o);

        checkMetaNestingUsage(o);
    }

    @Override
    public void visitMetaCodeBodyLeftBrace(@NotNull LSFMetaCodeBodyLeftBrace o) {
        super.visitMetaCodeBodyLeftBrace(o);

        checkMetaNestingUsage(o);
    }

    @Override
    public void visitMetaCodeBodyRightBrace(@NotNull LSFMetaCodeBodyRightBrace o) {
        super.visitMetaCodeBodyRightBrace(o);

        checkMetaNestingUsage(o);
    }

    @Override
    public void visitMetaCodeStatement(@NotNull LSFMetaCodeStatement o) {
        super.visitMetaCodeStatement(o);

        checkReference(o);
    }
    
    public void visitMetaCodeDeclarationStatement(@NotNull LSFMetaCodeDeclarationStatement o) {
        super.visitMetaCodeDeclarationStatement(o);
        if (o.getMetaDeclIdList() == null || o.getParamCount() == 0) {
            int leftBrace = o.getText().indexOf('(');
            int rightBrace = o.getText().indexOf(')');
            if (rightBrace > leftBrace && leftBrace >= 0) {
                addUnderscoredError(o, new TextRange(o.getTextRange().getStartOffset() + leftBrace, o.getTextRange().getStartOffset() + rightBrace + 1), "Metacode should have at least one parameter");
            }
        }
    }

    @Override
    public void visitActionStatement(@NotNull LSFActionStatement o) {
        super.visitActionStatement(o);

        LSFPropertyDeclaration propertyDecl = o.getPropertyDeclaration();
        LSFPropertyDeclParams propertyDeclParams = propertyDecl.getPropertyDeclParams();
        if(propertyDeclParams == null) {
            LSFListActionPropertyDefinitionBody listActionPropertyDefinitionBody = o.getListActionPropertyDefinitionBody();
            if(listActionPropertyDefinitionBody != null && extendsImplicitContext(listActionPropertyDefinitionBody)) {
                //The same error as on the server.
                //There is also a hack for EXEC on the server (isKeepContext), but in the plugin EXEC is leafKeepContext, not leafExtendContext
                addUnderscoredError(propertyDecl, propertyDecl.getTextRange(), "Action parameters must be defined explicitly");
            }
        }

        checkAlreadyDefined(o);
    }

    // The server passes "the parameters are not declared" on into the actions nested in the ones that keep the context,
    // and fails on the first action there that extends it. CONFIRM and IMPORT start a new context for their DO, so the
    // check stops at them
    private static boolean extendsImplicitContext(PsiElement contextKeepingAction) {
        List<LSFActionPropertyDefinitionBody> nestedActions = new ArrayList<>();
        collectNestedActions(contextKeepingAction, nestedActions);
        for (LSFActionPropertyDefinitionBody action : nestedActions) {
            if (action.getRecursiveExtendContextActionPDB() != null || action.getLeafExtendContextActionPDB() != null) {
                return true;
            }
            for (PsiElement passing : new PsiElement[]{action.getListActionPropertyDefinitionBody(), action.getIfActionPropertyDefinitionBody(),
                    action.getCaseActionPropertyDefinitionBody(), action.getMultiActionPropertyDefinitionBody(), action.getTryActionPropertyDefinitionBody(),
                    action.getApplyActionPropertyDefinitionBody(), action.getNewSessionActionPropertyDefinitionBody(), action.getRequestActionPropertyDefinitionBody(),
                    action.getNewThreadActionPropertyDefinitionBody(), action.getNewExecutorActionPropertyDefinitionBody(),
                    action.getNewConnectionActionPropertyDefinitionBody()}) {
                if (passing != null && extendsImplicitContext(passing)) {
                    return true;
                }
            }
        }
        return false;
    }

    // the actions right inside the element, not the ones nested in them
    private static void collectNestedActions(PsiElement element, List<LSFActionPropertyDefinitionBody> result) {
        for (PsiElement child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof LSFActionPropertyDefinitionBody action) {
                result.add(action);
            } else {
                collectNestedActions(child, result);
            }
        }
    }
    
    @Override
    public void visitPropertyStatement(@NotNull LSFPropertyStatement o) {
        super.visitPropertyStatement(o);

        checkAlreadyDefined(o);

        if (o.isStoredProperty()) {
            if (o.resolveDuplicateColumns()) {
                addDuplicateColumnNameError(o.getNameIdentifier(), o.getTableName(), o.getColumnName());
            }
        }

        LSFPropertyDeclParams propertyDeclParams = o.getPropertyDeclaration().getPropertyDeclParams();
        if(propertyDeclParams != null) {
            LSFPropertyCalcStatement propertyCalcStatement = o.getPropertyCalcStatement();
            LSFExpressionUnfriendlyPD expressionUnfriendlyPD = propertyCalcStatement.getExpressionUnfriendlyPD();
            if (expressionUnfriendlyPD != null) {
                List<LSFParamDeclaration> declareParams = LSFPsiImplUtil.resolveParams(propertyDeclParams.getClassParamDeclareList());
                Pair<List<LSFParamDeclaration>, Map<PsiElement, Pair<LSFClassSet, LSFClassSet>>> incorrect = expressionUnfriendlyPD.checkValueParamClasses(declareParams);

                //disable for formula
                if(propertyCalcStatement.getExpressionUnfriendlyPD().getFormulaPropertyDefinition() == null) {
                    for (LSFParamDeclaration incParam : incorrect.first) {
                        addUnderscoredError(incParam, "Not used / No implementation found");
                    }
                }

                for (Map.Entry<PsiElement, Pair<LSFClassSet, LSFClassSet>> incBy : incorrect.second.entrySet()) {
                    addUnderscoredError(incBy.getKey(), incBy.getValue() != null ?
                            String.format("Incorrect param implementation: required %s; found %s", incBy.getValue().second, incBy.getValue().first) :
                            "No param for this implementation found");
                }
            } else {
                LSFPropertyExpression propertyExpression = propertyCalcStatement.getPropertyExpression();
                List<LSFParamDeclaration> declareParams = LSFPsiImplUtil.resolveParams(propertyDeclParams.getClassParamDeclareList());
                Set<String> usedParameter = new ExprsContextModifier(propertyExpression).resolveAllParams();
                for(LSFParamDeclaration declareParam : declareParams)
                    if(!usedParameter.contains(declareParam.getName())) {
                        addWarningAnnotation(declareParam, "Parameter is not used");
                    }
            }
        }
    }

    @Override
    public void visitNavigatorElementDeclaration(@NotNull LSFNavigatorElementDeclaration o) {
        super.visitNavigatorElementDeclaration(o);

        checkAlreadyDefined(o);
    }

    @Override
    public void visitNewNavigatorElementStatement(@NotNull LSFNewNavigatorElementStatement o) {
        super.visitNewNavigatorElementStatement(o);

        checkNavigatorParentIsFolder(o, o.getNavigatorElementDescription());
    }

    @Override
    public void visitMoveNavigatorElementStatement(@NotNull LSFMoveNavigatorElementStatement o) {
        super.visitMoveNavigatorElementStatement(o);

        checkNavigatorParentIsFolder(o, o.getNavigatorElementSelector());
    }

    @Override
    public void visitSetupNavigatorElementStatement(@NotNull LSFSetupNavigatorElementStatement o) {
        super.visitSetupNavigatorElementStatement(o);

        // an element edited in place is put into its parent only when a position (BEFORE, AFTER, FIRST, LAST) is given
        LSFNavigatorElementOptions options = o.getNavigatorElementOptions();
        if (options != null && !options.getNavigatorElementInsertPositionList().isEmpty()) {
            checkNavigatorParentIsFolder(o, o.getNavigatorElementSelector());
        }
    }

    // NEW, MOVE and a positioned edit put the element into the one whose body they are written in, and only a folder has
    // children; the body of NAVIGATOR itself is the root folder
    private void checkNavigatorParentIsFolder(PsiElement statement, PsiElement errorElement) {
        LSFNavigatorElementStatementBody body = PsiTreeUtil.getParentOfType(statement, LSFNavigatorElementStatementBody.class);
        PsiElement owner = body != null ? body.getParent() : null;
        LSFNewNavigatorElementStatement parent = null;
        if (owner instanceof LSFNewNavigatorElementStatement newStatement) {
            parent = newStatement;
        } else if (owner instanceof LSFMoveNavigatorElementStatement moveStatement) {
            parent = resolveNavigatorElement(moveStatement.getNavigatorElementSelector());
        } else if (owner instanceof LSFSetupNavigatorElementStatement setupStatement) {
            parent = resolveNavigatorElement(setupStatement.getNavigatorElementSelector());
        }
        if (errorElement != null && parent != null && parent.getNavigatorElementDescription().getNode().findChildByType(LSFTypes.FOLDER) == null) {
            addUnderscoredErrorWithResolving(errorElement, format("Element '%s' can't be a parent element because it's not a navigator folder", parent.getDeclName()));
        }
    }

    // the NEW statement that declares the element, null if it does not resolve (the root folder is not declared in lsf)
    private static LSFNewNavigatorElementStatement resolveNavigatorElement(LSFNavigatorElementSelector selector) {
        Object declaration = selector != null ? selector.getNavigatorElementUsage().resolveDecl() : null;
        return declaration instanceof LSFNewNavigatorElementStatement statement ? statement : null;
    }

    @Override
    public void visitWindowDeclaration(@NotNull LSFWindowDeclaration o) {
        super.visitWindowDeclaration(o);

        checkAlreadyDefined(o);
    }

    @Override
    public void visitGroupDeclaration(@NotNull LSFGroupDeclaration o) {
        super.visitGroupDeclaration(o);

        checkAlreadyDefined(o);
    }

    @Override
    public void visitClassDeclaration(@NotNull LSFClassDeclaration o) {
        super.visitClassDeclaration(o);

        checkAlreadyDefined(o);
    }

    @Override
    public void visitStaticObjectReference(@NotNull LSFStaticObjectReference o) {
        super.visitStaticObjectReference(o);

        checkReference(o);
    }

    @Override
    public void visitRelationalPE(@NotNull LSFRelationalPE o) {
        super.visitRelationalPE(o);

        checkRelationalPE(o);
    }

    @Override
    public void visitPostfixUnaryPE(@NotNull LSFPostfixUnaryPE o) {
        super.visitPostfixUnaryPE(o);
        
        checkPostfixPE(o);
    }

    @Override
    public void visitEqualityPE(@NotNull LSFEqualityPE o) {
        super.visitEqualityPE(o);

        checkEqualityPE(o);
    }

    @Override
    public void visitFormDeclaration(@NotNull LSFFormDeclaration o) {
        super.visitFormDeclaration(o);

        checkAlreadyDefined(o);
    }

    @Override
    public void visitTableDeclaration(@NotNull LSFTableDeclaration o) {
        super.visitTableDeclaration(o);

        checkAlreadyDefined(o);
    }

    @Override
    public void visitMetaDeclaration(@NotNull LSFMetaDeclaration o) {
        super.visitMetaDeclaration(o);

        checkAlreadyDefined(o);
    }

    @Override
    public void visitClassExtend(@NotNull LSFClassExtend o) {
        super.visitClassExtend(o);

        checkAlreadyDefined(o);
        checkRecursiveExtend(o);
    }

    private void checkAlreadyDefined(@NotNull LSFExtend o) {
        for (LSFDeclaration duplicate : (Set<LSFDeclaration>) o.resolveDuplicates()) {
            addAlreadyDefinedError(duplicate);
        }
    }

    private void checkRecursiveExtend(@NotNull LSFExtend o) {
        LSFFullNameDeclaration decl = o.resolveDecl();
        if(decl instanceof LSFClassDeclaration) {

            Set<LSFValueClass> classes = new HashSet<>();

            if(checkRecursiveExtend((LSFClassDeclaration) decl, classes)) {
                addUnderscoredError(o, "Recursive EXTEND CLASS");
            }
        }
    }

    private boolean checkRecursiveExtend(LSFClassDeclaration decl, Set<LSFValueClass> classes) {
        for (LSFClassDeclaration parent : CustomClassSet.getParents(decl)) {
            if (!classes.contains(parent)) {
                classes.add(parent);
                return checkRecursiveExtend(parent, classes);
            } else {
                return true;
            }
        }
        return false;
    }

    @Override
    public void visitFormStatement(@NotNull LSFFormStatement o) {
        super.visitFormStatement(o);

        checkAlreadyDefined(o);
    }

    @Override
    public void visitExternalActionPropertyDefinitionBody(@NotNull LSFExternalActionPropertyDefinitionBody o) {
        super.visitExternalActionPropertyDefinitionBody(o);

        //todo: remove in 7.0
        if(o.getText().startsWith("EXTERNAL SQL 'LOCAL'")) {
            LSFPropertyExpression expr = o.getPropertyExpressionList().getFirst();
            addErrorAnnotation(expr, expr.getTextRange(), "Use INTERNAL DB instead");
        }
    }

    @Override
    public void visitDesignStatement(@NotNull LSFDesignStatement o) {
        super.visitDesignStatement(o);

        checkAlreadyDefined(o);
    }

    @Override
    public void visitNonEmptyClassParamDeclareList(@NotNull LSFNonEmptyClassParamDeclareList o) {
        super.visitNonEmptyClassParamDeclareList(o);

        java.util.List<LSFClassParamDeclare> params = o.getClassParamDeclareList();
        for (int i = 0; i < params.size(); i++) {
            LSFParamDeclare param1 = params.get(i).getParamDeclare();
            for (int j = i+1; j < params.size(); j++) {
                LSFParamDeclare param2 = params.get(j).getParamDeclare();
                if (BaseUtils.nullEquals(param1.getDeclName(), param2.getDeclName())) {
                    addAlreadyDefinedError(param2);
                    break;
                }
            }
        }
    }

    @Override
    public void visitLocalPropDeclaration(@NotNull LSFLocalPropDeclaration o) {
        super.visitLocalPropDeclaration(o);

        checkAlreadyDefined(o);
    }

    @Override
    public void visitChangeInputPropertyCustomView(@NotNull LSFChangeInputPropertyCustomView changeInputPropertyCustomView) {
        super.visitChangeInputPropertyCustomView(changeInputPropertyCustomView);

        // the grammar takes INPUT ... CUSTOM without a function, the platform does not
        LSFStringLiteral changeFunction = changeInputPropertyCustomView.getStringLiteral();
        if (changeFunction == null || changeFunction.getValue().isEmpty())
            addUnderscoredError(changeInputPropertyCustomView, "Wrong custom CHANGE function definition. 'changeFunction' can't be empty.");
    }

    @Override
    public void visitRenderPropertyCustomView(@NotNull LSFRenderPropertyCustomView renderPropertyCustomView) {
        super.visitRenderPropertyCustomView(renderPropertyCustomView);
        if (renderPropertyCustomView.getStringLiteral().getValue().isEmpty())
            addUnderscoredError(renderPropertyCustomView, "Wrong custom render function definition. 'renderFunction' can't be empty. Expected: CUSTOM 'renderFunction'");
    }

    @Override
    public void visitRoundPropertyDefinition(@NotNull LSFRoundPropertyDefinition o) {
        super.visitRoundPropertyDefinition(o);

        List<LSFPropertyExpression> expressionList = o.getPropertyExpressionList();

        LSFPropertyExpression prop = expressionList.get(0);
        LSFExClassSet propClass = prop.resolveValueClass(false);
        if(propClass != null && !(propClass.classSet instanceof IntegralClass)) {
            addUnderscoredError(prop, "ROUND is supported only for NUMERIC, INTEGER, LONG and DOUBLE");
        }

        if(expressionList.size() > 1) {
            expressionList.size();
            LSFPropertyExpression scaleProp = expressionList.get(1);
            LSFExClassSet scalePropClass = scaleProp.resolveValueClass(false);
            if (scalePropClass != null && !(scalePropClass.classSet instanceof IntegerClass)) {
                addUnderscoredError(scaleProp, "ROUND scale param should be INTEGER");
            }
        }
    }

    @Override
    public void visitChangePropertyCustomView(@NotNull LSFChangePropertyCustomView changePropertyCustomView) {
        super.visitChangePropertyCustomView(changePropertyCustomView);

        // CHANGE without a function is the platform's default editor
        LSFStringLiteral changeFunction = changePropertyCustomView.getStringLiteral();
        if (changeFunction != null && changeFunction.getValue().isEmpty())
            addUnderscoredError(changePropertyCustomView, "Wrong custom change function definition. 'changeFunction' can't be empty. Expected:" +
                    (changePropertyCustomView.getParent().getChildren().length > 1 ? "" : "CUSTOM ") + "CHANGE 'changeFunction'");
    }

    @Override
    public void visitJavaClassStringUsage(@NotNull LSFJavaClassStringUsage o) {
        super.visitJavaClassStringUsage(o);

        if(!isInMetaDecl(o)) {
            String elementText = o.getText();
            TextRange elementRange = o.getTextRange();

            for (PsiReference reference : o.getReferences()) {
                PsiElement resolved = reference.resolve();
                TextRange refRange = reference.getRangeInElement();
                TextRange refFileRange = TextRange.from(elementRange.getStartOffset() + refRange.getStartOffset(), refRange.getLength());
                if (resolved == null) {
                    addErrorAnnotation(o, refFileRange, "Can't resolve " + refRange.substring(elementText));
                } else if (refRange.getEndOffset() == elementRange.getLength() - 1) {
                    //последний компонент должен быть ActionProperty
                    boolean correctClass = resolved instanceof PsiClass && hasSuperClass((PsiClass) resolved, ACTION_FQN);
                    if (!correctClass) {
                        addErrorAnnotation(o, refFileRange, "Class " + elementText + " should extend Action");
                    }
                }
            }
        }
    }

    public void visitStringValueLiteral(@NotNull LSFStringValueLiteral o) {
        super.visitStringValueLiteral(o);
        checkNonMetacodeStringLiteral(o);
        if (!LSFStringUtils.isRawLiteral(o.getText())) {
            checkEscapeSequences(o, "nrt'\\");
        }
    }

    public void visitLocalizedStringValueLiteral(@NotNull LSFLocalizedStringValueLiteral o) {
        super.visitLocalizedStringValueLiteral(o);
        checkNonMetacodeStringLiteral(o);
        if (!o.isRawLiteral()) {
            checkEscapeSequences(o, "nrt'\\{}$");
            checkLocalizedStringFormat(o);

            if (!o.needToBeLocalized() && !o.getValue().isEmpty()) {
                addLocalizationWarnings(o, o);
            }
        }
    }

    private void checkNonMetacodeStringLiteral(@NotNull PsiElement literal) {
        if (!isInMetaDecl(literal) && literal.getNode().getFirstChildNode().getElementType() == LSFTypes.ID) {
            addUnderscoredError(literal, "String literal expected");
        }
    }

    public void visitMetacodeStringValueLiteral(@NotNull LSFMetacodeStringValueLiteral o) {
        visitStringValueLiteral(o);
        if (!LSFStringUtils.isRawLiteral(o.getText())) {
            addLocalizationWarnings(o, o);
        }
    }

    private void addLocalizationWarnings(PsiElement element, LSFPropertiesFileValueGetter o) {
        Module module = ModuleUtil.findModuleForPsiElement(element);
        LSFResourceBundleUtils.ScopeData scopeData = LSFResourceBundleUtils.getScopeData(module, false);
        if(scopeData != null) {
            Map<String, Map<String, PropertiesFile>> propertiesFilesMap = scopeData.propertiesFiles;
            String currentLang = LSFResourceBundleUtils.getLsfStrLiteralsLanguage(module, false);
            if (currentLang != null) {

                List<IntentionAction> fixes = new ArrayList<>();

                for (Map.Entry<String, Map<String, PropertiesFile>> resourceBundleEntry : propertiesFilesMap.entrySet()) {

                    String resourceBundleName = resourceBundleEntry.getKey();
                    Map<String, PropertiesFile> propertiesFiles = resourceBundleEntry.getValue();

                    PropertiesFile currentPropertiesFile = propertiesFiles.get(currentLang);
                    String currentKey = currentPropertiesFile != null ? LSFResourceBundleUtils.getReverseMapValue(currentPropertiesFile.getVirtualFile().getPath(), o.getPropertiesFileValue().trim()) : null;

                    List<PropertiesFile> allPropertiesFiles = new ArrayList<>(propertiesFiles.values());
                    List<PropertiesFile> existingPropertiesFiles = new ArrayList<>();

                    //search current key in each properties file
                    for (PropertiesFile propFile : propertiesFiles.values()) {
                        boolean contains = LSFResourceBundleUtils.getOrdinaryMapValue(propFile.getVirtualFile().getPath(), currentKey) != null;
                        if (contains) {
                            existingPropertiesFiles.add(propFile);
                        }
                    }

                    if (existingPropertiesFiles.isEmpty()) {
                        fixes.add(getCreatePropertyFix(currentLang, resourceBundleName, allPropertiesFiles, LSFResourceBundleUtils.getDefaultBundleKey(o.getPropertiesFileValue()), element, o));
                    } else if (existingPropertiesFiles.size() < propertiesFiles.size()) {
                        fixes.clear();
                        fixes.add(getCreatePropertyFix(currentLang, resourceBundleName, allPropertiesFiles.stream().filter(f -> !existingPropertiesFiles.contains(f)).collect(Collectors.toList()), currentKey, element, o));
                        break;
                    } else {
                        fixes.clear();
                        break;
                    }
                }

                if (!fixes.isEmpty()) {
                    addWarningResourceBundleAnnotation(element, fixes);
                }
            }
        }
    }

    public void visitExpressionStringValueLiteral(@NotNull LSFExpressionStringValueLiteral o) {
        super.visitExpressionStringValueLiteral(o);
        visitLocalizedStringValueLiteral(o);
    }

    private IntentionAction getCreatePropertyFix(String currentLang, String resourceBundleName, List<PropertiesFile> propertiesFiles, String defaultKey, PsiElement element, LSFPropertiesFileValueGetter o) {
        return new IntentionAction() {
            @Override
            public void invoke(@NotNull Project project, Editor editor, PsiFile file) throws IncorrectOperationException {
                String defaultValue = o.getPropertiesFileValue();
                CreatePropertyFixDialog dialog = new CreatePropertyFixDialog(project, currentLang, propertiesFiles, defaultKey, defaultValue);
                if (dialog.showAndGet()) {
                    Collection<PropertiesFile> selectedPropertiesFiles = Collections.singletonList(dialog.getPropertiesFilesField());
                    String key = dialog.getKey();
                    String value = dialog.getValue();

                    for (PropertiesFile selectedFile : selectedPropertiesFiles) {
                        if (!FileModificationService.getInstance().prepareFileForWrite(selectedFile.getContainingFile()))
                            return;
                    }
                    UndoUtil.markPsiFileForUndo(file);

                    ApplicationManager.getApplication().runWriteAction(() -> CommandProcessor.getInstance().executeCommand(project, () -> I18nUtil.createProperty(project, selectedPropertiesFiles, key, value), "I18n", project));

                    element.accept(LSFReferenceAnnotator.this);
                }
            }

            @Override
            public @IntentionName
            @NotNull
            String getText() {
                return "Create property for " + element.getText() + " in " + resourceBundleName;
            }

            @Override
            public @NotNull
            @IntentionFamilyName String getFamilyName() {
                return getText();
            }

            @Override
            public boolean isAvailable(@NotNull Project project, Editor editor, PsiFile file) {
                return true;
            }

            @Override
            public boolean startInWriteAction() {
                return false;
            }
        };
    }

    private void checkEscapeSequences(PsiElement element, final String escapedSymbols) {
        String text = element.getText();
        for (int i = 0; i < text.length(); ++i) {
            char curCh = text.charAt(i);
            if (curCh == '\\') {
                if (i + 1 < text.length() && !escapedSymbols.contains(text.substring(i + 1, i + 2))) {
                    addUnderscoredError(element, createRange(element, i, 2), "Wrong escape sequence " + text.substring(i, i + 2));
                } else {
                    ++i;
                }
            }
        }
    }

    //based on server checkLocalizedStringFormat
    //the server checks an expression literal only after cutting out its interpolation blocks and inline sequences, so they are skipped here
    //(in other literals, e.g. captions, '$' is an ordinary character)
    //The specifics of escaping are not fully taken into account
    private void checkLocalizedStringFormat(PsiElement element) {
        char OPEN_CH = '{';
        char CLOSE_CH = '}';

        String error = null;
        String s = element.getText();
        List<LSFStringUtils.SpecialBlock> skippedBlocks = new ArrayList<>();
        for (LSFStringUtils.SpecialBlock block : LSFStringUtils.specialBlockList(s, element instanceof LSFExpressionStringValueLiteral)) {
            if (block.type != LSFStringUtils.StringSpecialBlockType.LOCALIZATION) {
                skippedBlocks.add(block);
            }
        }
        int nextSkippedBlock = 0;
        boolean insideKey = false;
        boolean keyIsEmpty = true;
        int i;
        for (i = 0; i < s.length(); i++) {
            if (nextSkippedBlock < skippedBlocks.size() && skippedBlocks.get(nextSkippedBlock).start == i) {
                i = skippedBlocks.get(nextSkippedBlock++).end;
                continue;
            }
            char ch = s.charAt(i);
            if (ch == '\\') {
                if (i + 1 == s.length()) {
                    error = "wrong escape sequence at the end of the string";
                    break;
                }
                //this check is now in checkEscapeSequences
                /*char nextCh = s.charAt(i + 1);
                if (nextCh != '\\' && nextCh != OPEN_CH && nextCh != CLOSE_CH) {
                    error = String.format("wrong escape sequence: '%s'", nextCh);
                    break;
                }*/
                if (insideKey) {
                    keyIsEmpty = false;
                }
                ++i;
            } else if (ch == CLOSE_CH) {
                if (!insideKey) {
                    error = String.format("invalid character '%c', should be escaped with '\\'", CLOSE_CH);
                    break;
                } else if (keyIsEmpty) {
                    error = "empty key is forbidden";
                    break;
                } else {
                    insideKey = false;
                }
            } else if (ch == OPEN_CH) {
                if (insideKey) {
                    error = String.format("invalid character '%c', should be escaped with '\\'", OPEN_CH);
                    break;
                } else {
                    insideKey = true;
                    keyIsEmpty = true;
                }
            } else if (insideKey && Character.isWhitespace(ch)) {
                error = "any whitespace is forbidden inside key";
                break;
            } else if (insideKey) {
                keyIsEmpty = false;
            }
        }
        if (error == null && insideKey) {
            error = String.format("key was not closed with '%c'", CLOSE_CH);
        }

        if (error != null) {
            addErrorAnnotation(element, new TextRange(element.getTextOffset() + i, element.getTextOffset() + i + 1), error, LSFHighlightingColors.ERROR_UNDERSCORED);
        }
    }

    private TextRange createRange(PsiElement element, int pos, int len) {
        int start = element.getTextRange().getStartOffset();
        return TextRange.create(start + pos, start + pos + len);
    }

    private boolean checkReference(LSFReference reference) {
        LSFResolvingError errorAnnotation = reference.resolveErrorAnnotation(myHolder);
        if (errorAnnotation != null) { // !isInMetaDecl(reference)
            if(!errorAnnotation.deprecated)
                addErrorWithResolving(reference, errorAnnotation, () -> getRequireModuleFixes(reference)); // since in meta usage there can be total different resolved references
            return false;
        }
        return true;
    }

    // Every candidate lookup below is a stub index query over the whole module-with-dependencies scope, so it is only
    // worth doing when the fixes are actually going to be shown - see addErrorAnnotation, which is where this is called
    // from. Inside a META declaration the errors are reported as info annotations without fixes, and the unresolvable
    // ### parameter placeholders there would otherwise account for most of the queries in a metacode-heavy file.
    private List<IntentionAction> getRequireModuleFixes(LSFReference reference) {
        LSFResolveResult resolveResult = reference instanceof LSFReferenceImpl<?> referenceImpl ? referenceImpl.multiResolveDecl(true) : null;
        List<IntentionAction> candidates = new ArrayList<>();
        if ((resolveResult != null && resolveResult.errorAnnotator instanceof LSFResolveResult.NotFoundErrorAnnotator)
                && (reference instanceof LSFFullNameReferenceImpl<?, ?> fullNameReference)) {
            LSFModuleDeclaration currentModule = LSFRequireModuleFix.findModuleDeclaration(fullNameReference.getLSFFile());
            if (currentModule != null) {
                Set<VirtualFile> requiredFiles = LSFGlobalResolver.getRequireModules(currentModule);
                for (LSFFullNameDeclaration declaration : fullNameReference.findDeclarationsInScope(fullNameReference.getLSFFile().getScope())) {
                    LSFFile declarationFile = declaration.getLSFFile();
                    VirtualFile declarationVirtualFile = declarationFile.getVirtualFile();
                    if (declarationVirtualFile != null && !requiredFiles.contains(declarationVirtualFile)) {
                        LSFModuleDeclaration candidateModule = declarationFile.getModuleDeclaration();
                        if (candidateModule != null) {
                            String candidateModuleName = candidateModule.getGlobalName();
                            if (candidateModuleName != null && !candidateModuleName.equals(currentModule.getGlobalName())) {
                                candidates.add(new LSFRequireModuleFix(currentModule, candidateModuleName));
                            }
                        }
                    }
                }
            }
        }
        return candidates;
    }

    private void checkRelationalPE(LSFRelationalPE relationalPE) {
        List<LSFLikePE> children = relationalPE.getLikePEList();
        if (children.size() == 2) {
            checkComparisonWithNull(relationalPE, children.get(0), children.get(1));
            LSFClassSet class1 = getLSFClassSet(children.get(0));
            LSFClassSet class2 = getLSFClassSet(children.get(1));
            if (class1 != null && class2 != null && !class1.isCompatible(class2)) {
                addUnderscoredErrorWithResolving(relationalPE, String.format("Type mismatch: can't compare %s and %s", class1, class2)); // since in meta usage there can be total different resolved references
            }
        }
    }
    
    private void checkPostfixPE(LSFPostfixUnaryPE relationalPE) {
        LSFTypePropertyDefinition type = relationalPE.getTypePropertyDefinition();
        if (type != null && relationalPE.getChildren().length == 2) {
            LSFClassSet class1 = getLSFClassSet(relationalPE.getSimplePE());
            LSFClassSet class2 = LSFPsiImplUtil.resolveClass(type.getClassName());
            if (class1 != null && class2 != null && !class1.haveCommonChildren(class2, null)) {
                addWarningAnnotation(relationalPE, String.format("Type mismatch: can't cast %s to %s", class1, class2));
            }
        }
    }

    private LSFClassSet getLSFClassSet(LSFLikePE element) {
        return LSFExClassSet.fromEx(element.resolveInferredValueClass(null));
    }

    private void checkEqualityPE(LSFEqualityPE equalityPE) {
        List<LSFRelationalPE> children = equalityPE.getRelationalPEList();
        if (children.size() == 2) {
            checkComparisonWithNull(equalityPE, children.get(0), children.get(1));
            LSFClassSet class1 = getLSFClassSet(children.get(0));
            LSFClassSet class2 = getLSFClassSet(children.get(1));
            if (class1 != null && class2 != null && !class1.isCompatible(class2)) {
                addUnderscoredErrorWithResolving(equalityPE, String.format("Type mismatch: can't compare %s and %s", class1, class2)); // since in meta usage there can be total different resolved references
            }
        }
    }

    private LSFClassSet getLSFClassSet(LSFRelationalPE element) {
        return LSFExClassSet.fromEx(element.resolveInferredValueClass(null));
    }

    private void checkComparisonWithNull(PsiElement comparison, PsiElement left, PsiElement right) {
        // in a metacode NULL may be what a call gives for a parameter. By the context: an interpolated string is a file of its own
        if ((LSFPsiImplUtil.unwrap(left).textMatches("NULL") || LSFPsiImplUtil.unwrap(right).textMatches("NULL"))
                && PsiTreeUtil.getContextOfType(comparison, LSFMetaCodeBody.class, LSFMetaCodeDeclarationStatement.class) == null) {
            addUnderscoredError(comparison, "A comparison with NULL is always NULL: use NOT x to check that x is NULL, x itself to check that it is not");
        }
    }

    private LSFClassSet getLSFClassSet(LSFSimplePE element) {
        return LSFExClassSet.fromEx(element.resolveInferredValueClass(null));
    }

    private void checkAlreadyDefined(LSFDeclaration declaration) {
        if (declaration.getName() != null && declaration.resolveDuplicates()) {
            addAlreadyDefinedError(declaration);
        }
    }

    private void addDuplicateColumnNameError(PsiElement element, String tableName, String columnName) {
        addUnderscoredErrorWithResolving(element, "The property has duplicate column name. Table: " + tableName + ", column: " + columnName);
    }

    //error annotations

    private void addAlreadyDefinedError(LSFDeclaration decl) {
        PsiElement element = decl.getDuplicateElement();
        addUnderscoredErrorWithResolving(element, element.getTextRange(), "'" + decl.getPresentableText() + "' is already defined");
    }

    private void addHighlightErrorWithResolving(PsiElement element, String message) {
        addErrorWithResolving(element, new LSFResolvingError(element, message, false));
    }
    private void addUnderscoredErrorWithResolving(PsiElement element, TextRange range, String message) {
        addErrorWithResolving(element, new LSFResolvingError(element, range, message, true));
    }
    private void addUnderscoredErrorWithResolving(PsiElement element, String message) {
        addErrorWithResolving(element, new LSFResolvingError(element, message, true));
    }
    private void addErrorWithResolving(PsiElement element, LSFResolvingError error) {
        addErrorWithResolving(element, error, null);
    }
    private void addErrorWithResolving(PsiElement element, LSFResolvingError error, Supplier<List<IntentionAction>> fixes) {
        addError(element, error, true, fixes);
    }
    private void addUnderscoredError(PsiElement element, TextRange range, String message) {
        addError(element, new LSFResolvingError(element, range, message, true));
    }
    private void addUnderscoredError(PsiElement element, String message) {
        addError(element, new LSFResolvingError(element, message, true));
    }
    private void addUnderscoredError(PsiElement element, String message, Supplier<List<IntentionAction>> fixes) {
        addError(element, new LSFResolvingError(element, message, true), false, fixes);
    }
    private void addError(PsiElement element, LSFResolvingError error) {
        addError(element, error, false, null);
    }
    private void addError(PsiElement element, LSFResolvingError error, boolean hasResolving, Supplier<List<IntentionAction>> fixes) {
        if (isInMetaDecl(element) && hasResolving) {
            addInfoAnnotation(element, error.range, error.text, error.underscored ? LSFHighlightingColors.META_ERROR_UNDERSCORED : LSFHighlightingColors.META_ERROR);
        } else {
            addErrorAnnotation(element, error.range, error.text, error.underscored ? LSFHighlightingColors.ERROR_UNDERSCORED : LSFHighlightingColors.ERROR, fixes);
        }
    }

    private void addErrorAnnotation(PsiElement element, TextRange range, String text) {
        addErrorAnnotation(element, range, text, LSFHighlightingColors.ERROR);
    }

    private void addErrorAnnotation(PsiElement element, TextRange range, String text, TextAttributesKey textAttributes) {
        addErrorAnnotation(element, range, text, textAttributes, null);
    }

    // The META background is not merged in here any more: it is painted by the per-leaf annotations of visitElement,
    // and the editor combines the layers itself (this annotation sets the foreground / effect, that one the background).
    private void addErrorAnnotation(PsiElement element, TextRange range, String text, TextAttributesKey textAttributes, Supplier<List<IntentionAction>> fixes) {
        if (errorsSearchMode) {
            if (searchMessageConsumer != null) {
                searchMessageConsumer.accept(element, text, LSFErrorLevel.ERROR);
            } else {
                ShowErrorsAction.showErrorMessage(element, text, LSFErrorLevel.ERROR);
            }
        } else {
            // evaluated before newAnnotation(): the lookup queries the stub index and can throw
            // ProcessCanceledException, which must not abandon a registered AnnotationBuilder
            List<IntentionAction> fixList = fixes != null ? fixes.get() : null;
            AnnotationBuilder annotationBuilder = myHolder.newAnnotation(HighlightSeverity.ERROR, text);
            if (range != null) {
                annotationBuilder = annotationBuilder.range(range);
            }
            annotationBuilder = annotationBuilder.textAttributes(textAttributes);
            if (fixList != null) {
                for (IntentionAction fix : fixList) {
                    annotationBuilder = annotationBuilder.withFix(fix);
                }
            }
            annotationBuilder.create();
        }
    }

    //warning annotations

    private void addWarningResourceBundleAnnotation(PsiElement element, List<IntentionAction> fixes) {
        addWarningAnnotation(element, "Missing " + element.getText() + " in resource bundle", LSFHighlightingColors.WARNING_UNDERSCORED, fixes);
    }

    private void addWarningAnnotation(PsiElement element, String text) {
        addWarningAnnotation(element, text, null, null);
    }

    private void addWarningAnnotation(PsiElement element, String text, TextAttributesKey textAttributesKey, List<IntentionAction> fixes) {
        if (warningsSearchMode) {
            if (searchMessageConsumer != null) {
                searchMessageConsumer.accept(element, text, LSFErrorLevel.WARNING);
            } else {
                ShowErrorsAction.showErrorMessage(element, text, LSFErrorLevel.WARNING);
            }
        } else if (!errorsSearchMode) {
            AnnotationBuilder builder = myHolder.newAnnotation(HighlightSeverity.WARNING, text).range(element);
            if (textAttributesKey != null) {
                builder = builder.textAttributes(textAttributesKey);
            }
            if (fixes != null) {
                for (IntentionAction fix : fixes) {
                    builder = builder.withFix(fix);
                }
            }
            builder.create();
        }
    }

    //info annotations

    private void addInfoAnnotation(PsiElement element, String text, TextAttributesKey textAttributes) {
        addInfoAnnotation(element, element.getTextRange(), text, textAttributes);
    }

    private void addInfoAnnotation(PsiElement element, TextRange range, String text, TextAttributesKey textAttributes) {
        if(!errorsSearchMode) {
            AnnotationBuilder builder = myHolder.newAnnotation(HighlightSeverity.INFORMATION, text);
            if(range != null) {
                builder = builder.range(range);
            }
            builder.textAttributes(textAttributes).create();
        }
    }

    private void addSilentInfoAnnotation(PsiElement element, TextAttributesKey textAttributes) {
        addSilentInfoAnnotation(element.getTextRange(), textAttributes);
    }

    private void addSilentInfoAnnotation(TextRange range, TextAttributesKey textAttributes) {
        if(!errorsSearchMode) {
            myHolder.newSilentAnnotation(HighlightSeverity.INFORMATION)
                    .range(range)
                    .textAttributes(textAttributes)
                    .create();
        }
    }

    // the background every leaf of a META declaration / usage gets; the schemes define only BACKGROUND for these keys
    private TextAttributesKey getMetaBackground(PsiElement element) {
        boolean inMetaUsage = isInMetaUsage(element);
        boolean inMetaDecl = isInMetaDecl(element);
        if (inMetaUsage) {
            return inMetaDecl ? LSFHighlightingColors.META_DECL_USAGE : LSFHighlightingColors.META_USAGE;
        }
        return inMetaDecl ? LSFHighlightingColors.META_DECL : null;
    }

    private void addIndirectProp(PsiElement element) {
        addInfoAnnotation(element, "Indirect usage", LSFHighlightingColors.IMPLICIT_DECL);
    }

    private void addImplicitDecl(PsiElement element) {
        addInfoAnnotation(element, "Implicit parameter declaration", LSFHighlightingColors.IMPLICIT_DECL);
    }

    private void addUntypedImplicitDecl(PsiElement element) {
        addInfoAnnotation(element, "Untyped implicit parameter declaration", LSFHighlightingColors.UNTYPED_IMPLICIT_DECL);
    }

    @Override
    public void visitOverridePropertyStatement(@NotNull LSFOverridePropertyStatement element) {
        LSFPropertyUsage propertyUsage = element.getMappedPropertyClassParamDeclare().getPropertyUsageWrapper().getPropertyUsage();
        if (LSFPsiImplUtil.isNonAbstractOverrideActionOrProperty(propertyUsage)) {
            addUnderscoredErrorWithResolving(element, "Property '" + propertyUsage.getNameRef() + "' is not abstract");
        }

        Result<LSFClassSet> required = new Result<>();
        Result<LSFClassSet> found = new Result<>();
        if (!LSFPsiImplUtil.checkOverrideValue(element, required, found)) {
            String requiredClass = required.getResult() instanceof LSFValueClass ? ((LSFValueClass) required.getResult()).getCaption() : required.getResult().getCanonicalName();
            String foundClass = found.getResult() instanceof LSFValueClass ? ((LSFValueClass) found.getResult()).getCaption() : found.getResult().getCanonicalName();
            addUnderscoredErrorWithResolving(element, "Wrong value class. Required: " + requiredClass + ", found: " + foundClass);
        }

        if (!LSFPsiImplUtil.checkNonRecursiveOverride(element)) {
            addUnderscoredErrorWithResolving(element, "Recursive implement");
        }
    }
    @Override
    public void visitOverrideActionStatement(@NotNull LSFOverrideActionStatement element) {
        LSFActionUsage actionUsage = element.getMappedActionClassParamDeclare().getActionUsageWrapper().getActionUsage();
        if (LSFPsiImplUtil.isNonAbstractOverrideActionOrProperty(actionUsage)) {
            addUnderscoredErrorWithResolving(element, "Action '" + actionUsage.getNameRef() + "' is not abstract");
        }

        if (!LSFPsiImplUtil.checkNonRecursiveOverride(element)) {
            addUnderscoredErrorWithResolving(element, "Recursive implement");
        }
    }


    @Override
    public void visitAssignActionPropertyDefinitionBody(@NotNull LSFAssignActionPropertyDefinitionBody o) {
        LSFChangePropertyBody changeBody = o.getChangePropertyBody();
        if (changeBody != null) {
            LSFPropertyUsage propertyUsage = changeBody.getPropertyUsage();
            LSFPropDeclaration declaration = LSFPsiImplUtil.resolveApplicableDecl(propertyUsage);
            if (declaration != null) {
                if (!LSFPsiImplUtil.canBeAssigned(declaration))
                    addComputedPropertyChangeError(o, propertyUsage);

                if (declaration instanceof LSFPropertyStatement || declaration instanceof LSFLocalPropertyDeclarationNameImpl)
                    checkTypeMismatch(o, declaration);
            }
        }
    }

    // CHANGE of INPUT and DIALOG : the property to change, the initial value by default
    private void checkInputChange(LSFPropertyExpression changeExpression, LSFPropertyExpression initialExpression) {
        LSFPropertyExpression expression = changeExpression != null ? changeExpression : initialExpression;
        if (expression != null && !LSFPsiImplUtil.canBeAssigned(expression))
            addComputedPropertyChangeError(expression, LSFPsiImplUtil.getIdentityUsage(expression));
    }

    private static boolean isChange(PsiElement input) {
        return input.getNode().findChildByType(LSFTypes.CHANGE) != null && input.getNode().findChildByType(LSFTypes.NOCHANGE) == null;
    }

    @Override
    public void visitDialogActionPropertyDefinitionBody(@NotNull LSFDialogActionPropertyDefinitionBody o) {
        super.visitDialogActionPropertyDefinitionBody(o);

        LSFFormSingleActionObject singleObject = o.getFormSingleActionObject();
        if (singleObject != null)
            checkDialogObjectChange(singleObject.getObjectInProps(), singleObject.getObjectInputProps());
        LSFFormActionObjectList objectList = o.getFormActionObjectList();
        if (objectList != null)
            for (LSFFormActionObjectUsage object : objectList.getFormActionObjectUsageList())
                checkDialogObjectChange(object.getObjectInProps(), object.getObjectInputProps());
    }

    private void checkDialogObjectChange(LSFObjectInProps inProps, LSFObjectInputProps inputProps) {
        LSFChangeInput change = inputProps != null ? inputProps.getChangeInput() : null;
        if (change != null && isChange(change))
            checkInputChange(change.getPropertyExpression(), inProps != null ? inProps.getPropertyExpression() : null);
    }

    private void checkTypeMismatch(LSFAssignActionPropertyDefinitionBody o, LSFPropDeclaration declaration) {
        LSFClassSet leftClass = declaration.resolveValueClass();
        List<LSFPropertyExpression> rightPropertyExpressionList = o.getPropertyExpressionList();
        if (!rightPropertyExpressionList.isEmpty()) {
            LSFPropertyExpression rightPropertyExpression = rightPropertyExpressionList.get(0);
            LSFClassSet rightClass = LSFExClassSet.fromEx(rightPropertyExpression.resolveValueClass(false));
            if (leftClass != null && rightClass != null) {
                if (!leftClass.isCompatible(rightClass)) {
                    addTypeMismatchError(o, rightClass, leftClass);
                }
            }
        }
    }

    private void addFalseToBooleanError(PsiElement o) {
        addUnderscoredError(o, "use NULL instead of FALSE", () -> Collections.singletonList(new LSFReplaceFix(o, "FALSE", "NULL")));
    }

    // the usage is null for an expression that is no property by itself, such as name(customer(i))
    private void addComputedPropertyChangeError(PsiElement o, LSFActionOrPropReference<?, ?> propertyUsage) {
        addUnderscoredErrorWithResolving(o, o.getTextRange(), propertyUsage != null ?
                "property '" + propertyUsage.getNameRef() + "' can't be changed, its value is computed: change what it is computed from" :
                "the expression can't be changed by CHANGE: assign the value in DO"); // uses resolving
    }

    private void addTypeMismatchError(LSFAssignActionPropertyDefinitionBody o, LSFClassSet class1, LSFClassSet class2) {
        addUnderscoredErrorWithResolving(o, String.format("Type mismatch: can't cast %s to %s", class1.getCanonicalName(), class2.getCanonicalName())); // uses resolving
    }

    @Override
    public void visitNewWhereActionPropertyDefinitionBody(@NotNull LSFNewWhereActionPropertyDefinitionBody o) {
        super.visitNewWhereActionPropertyDefinitionBody(o);

        LSFPropertyExpression where = o.getPropertyExpression();
        LSFMappedPropertyExprParam to = o.getMappedPropertyExprParam();
        if (where == null || to == null)
            return;

        // an object is created for every set of the WHERE parameters, so TO takes each of them once and nothing else
        List<LSFExprParamDeclaration> whereParams = LSFPsiUtils.resolveParams(where, LSFPsiUtils.getContextParams(o, new LSFLocalSearchScope(o), false, false));
        Set<LSFExprParamDeclaration> toParams = new HashSet<>();
        for (LSFExprParameterUsage param : to.getExprParameterUsageList().getExprParameterUsageList()) {
            LSFExprParamDeclaration decl = param.getExprParameterNameUsage().resolveDecl();
            if (decl == null)
                continue;
            if (!whereParams.contains(decl))
                addUnderscoredErrorWithResolving(param, param.getTextRange(), "TO clause should use only local parameters introduced in WHERE clause");
            else if (!toParams.add(decl))
                addUnderscoredErrorWithResolving(param, param.getTextRange(), "names of parameters should be distinct");
        }
        for (LSFExprParamDeclaration whereParam : whereParams)
            if (!toParams.contains(whereParam))
                addUnderscoredErrorWithResolving(to, to.getTextRange(), format("local param '%s' introduced in WHERE clause must be used in TO clause", whereParam.getDeclName()));

        LSFPropertyUsage toProperty = to.getPropertyUsage();
        if (toProperty.resolveDecl() instanceof LSFPropertyStatement toDecl) {
            LSFExpressionUnfriendlyPD unfriendlyPD = toDecl.getPropertyCalcStatement().getExpressionUnfriendlyPD();
            // NATIVE and the form properties (FILTER, SELECT PROPERTY) may be data properties, so they are not reported
            if (unfriendlyPD == null || unfriendlyPD.getAbstractPropertyDefinition() != null || unfriendlyPD.getFormulaPropertyDefinition() != null
                    || unfriendlyPD.getGroupPropertyDefinition() != null || unfriendlyPD.getAggrPropertyDefinition() != null || unfriendlyPD.getReflectionPropertyDefinition() != null)
                addUnderscoredErrorWithResolving(toProperty, toProperty.getTextRange(), format("'%s' is only allowed to be DATA property", toProperty.getCompoundID().getText()));
        }
    }

    @Override
    public void visitPropertyCustomView(@NotNull LSFPropertyCustomView o) {
        LSFStringLiteral selectType = o.getStringLiteral();
        if(selectType != null) {
            checkSelect(o, selectType.getText());
        }
    }

    @Override
    public void visitSetObjectPropertyStatement(@NotNull LSFSetObjectPropertyStatement o) {
        String text = o.getText();
        if (text != null && text.contains("=")) {
            String property = text.substring(0, text.indexOf("=")).trim();

            LSFComponentPropertyValue element = o.getComponentPropertyValue();
            Object valueClass = null;
            if (element != null && !isInMetaDecl(element)) {
                if (element.getBooleanLiteral() != null) {
                    valueClass = LogicalClass.instance;
                } else if (element.getContainerTypeLiteral() != null) {
                    valueClass = element.getContainerTypeLiteral();
                } else if (element.getDesignCalcPropertyObject() != null) {
                    LSFDesignCalcPropertyObject calcValue = element.getDesignCalcPropertyObject();
                    if (calcValue != null) {
                        LSFPropertyExpression propertyExpression = calcValue.getFormCalcPropertyObject().getFormExprDeclaration().getPropertyExpression();
                        LSFExClassSet classSet = LSFPsiImplUtil.resolveInferredValueClass(propertyExpression, null);
                        if (classSet != null) {
                            valueClass = classSet.classSet;
                        }
                    }
                } else if (element.getDimensionLiteral() != null) {
                    valueClass = element.getDimensionLiteral();
                } else if (element.getFlexAlignmentLiteral() != null) {
                    valueClass = element.getFlexAlignmentLiteral();
                } else if (element.getTbooleanLiteral() != null) {
                    valueClass = LogicalClass.threeStateInstance;
                }

                Class<?> componentClass = ASTCompletionContributor.resolveDesignComponentClass(o);
                Map<String, Class> scopedProperties = componentClass != null ? ASTCompletionContributor.DESIGN_PROPERTIES_BY_TYPE.get(componentClass) : null;
                Class<?> cls = scopedProperties != null ? scopedProperties.get(property) : ASTCompletionContributor.DESIGN_PROPERTIES.get(property);
                if (cls == null) {
                    addHighlightErrorWithResolving(o, "Can't resolve property " + property); // design property can be meta parameter
                } else if(valueClass != null) {
                    Class<?> mismatchClass = null;
                    if ((cls == Integer.class || cls == int.class) && !(valueClass instanceof IntegerClass)) {
                        mismatchClass = cls;
                    } else if ((cls == Double.class || cls == double.class) && !(valueClass instanceof IntegerClass) && !(valueClass instanceof DoubleClass)) {
                        mismatchClass = cls;
                    } else if (cls == String.class && !(valueClass instanceof AStringClass)) {
                        mismatchClass = cls;
                    } else if (cls == Color.class && !(valueClass instanceof ColorClass)) {
                        mismatchClass = cls;
                    } else if ((cls == FontInfo.class || cls == KeyStroke.class) && !(valueClass instanceof StringClass)) {
                        mismatchClass = StringClass.class;
                    } else if (cls == Dimension.class && !(valueClass instanceof LSFDimensionLiteral)) {
                        mismatchClass = Dimension.class;
                    } else if (cls == FlexAlignment.class && !(valueClass instanceof LSFFlexAlignmentLiteral)) {
                        mismatchClass = FlexAlignment.class;
                    } else if (cls == ContainerType.class && !(valueClass instanceof LSFContainerTypeLiteral)) {
                        mismatchClass = ContainerType.class; //deprecated in 5.2, removed in 6.0
                    }
                    if (mismatchClass != null) {
                        addUnderscoredError(element, String.format("Type mismatch: can't cast %s to %s", valueClass, mismatchClass));
                    }
                }
            }

            if (element != null && !element.getText().equals("NULL")) {
                switch (property) {
                    case "fontStyle":
                        checkFontStyle(element, element.getText());
                        break;
                    case "select":
                        checkSelect(element, element.getText());
                        break;
                    case "defaultCompare":
                        checkDefaultCompare(element, element.getText());
                        break;
                }
            }


        }
    }

    // the server's ComponentViewProxy.setFontStyle takes exactly these strings
    private static final List<String> allowedFontStyles = Arrays.asList("", "bold", "italic", "bold italic", "italic bold");
    private void checkFontStyle(LSFComponentPropertyValue element, String fontStyle) {
        if (!allowedFontStyles.contains(LSFStringUtils.unquoteLiteral(fontStyle))) {
            addUnderscoredError(element, "fontStyle value must be a combination of strings bold and italic");
        }
    }

    private static final List<String> supportedSelects = Arrays.asList("button", "buttonGroup", "dropdown", "input", "list");
    private void checkSelect(PsiElement element, String select) {
        if (!supportedSelects.contains(LSFStringUtils.unquoteLiteral(select))) {
            addUnderscoredError(element, format("%s is not supported select value, use one of: %s", select, supportedSelects));
        }
    }

    private void checkDefaultCompare(LSFComponentPropertyValue element, String defaultCompare) {
        defaultCompare = LSFStringUtils.unquoteLiteral(defaultCompare);
        if (!LSFProblemsVisitor.supportedDefaultCompares.contains(defaultCompare) && !LSFProblemsVisitor.supportedDefaultCompares5.contains(defaultCompare)) {
            addUnderscoredError(element, format("'%s' is not supported defaultCompare, use one of: %s", defaultCompare, LSFProblemsVisitor.supportedDefaultCompares));
        }
    }

    @Override
    public void visitTypeMult(@NotNull LSFTypeMult o) {
        for (PsiElement child : o.getParent().getChildren()) {
            if (child instanceof LSFUnaryMinusPE) {
                LSFClassSet classSet = LSFExClassSet.fromEx(((LSFUnaryMinusPE) child).resolveInferredValueClass(null));
                if (classSet != null && !(classSet instanceof IntegralClass)) {
                    addUnderscoredErrorWithResolving(child, "Can't multiply / divide " + classSet + " value"); // uses resolving
                }
            }
        }
    }

    @Override
    public void visitAdditiveORPE(@NotNull LSFAdditiveORPE o) {
        List<LSFAdditivePE> additivePEList = o.getAdditivePEList();
        if (additivePEList.size() > 1) {
            for (LSFAdditivePE child : additivePEList) {
                LSFClassSet classSet = LSFExClassSet.fromEx(child.resolveInferredValueClass(null));
                if (classSet != null && !(classSet instanceof IntegralClass)) {
                    addUnderscoredErrorWithResolving(child, "Can't add / subtract " + classSet + " value"); // uses resolving
                }
            }
        }
    }

    private static final List<String> supportedAnnotations = Arrays.asList("api", "nopolicy", "noauth", "ui", "noui", "inputlist", "noinputlist", "deprecated");
    @Override
    public void visitAnnotationSetting(@NotNull LSFAnnotationSetting annotation) {
        LSFSimpleName simpleName = annotation.getSimpleName();
        String name = simpleName.getName();
        if(!supportedAnnotations.contains(name)) {
            addErrorAnnotation(annotation, annotation.getTextRange(), format("'%s' is not supported annotation, use one of: %s", name, supportedAnnotations));
        } else if("deprecated".equals(name)) {
            addSilentInfoAnnotation(new TextRange(annotation.getTextRange().getStartOffset(), simpleName.getTextRange().getEndOffset()), LSFHighlightingColors.DEPRECATED_ANNOTATION);
        }
    }

    @Override
    public void visitModuleUsage(@NotNull LSFModuleUsage moduleUsage) {
        checkReference(moduleUsage);
    }

    @Override
    public void visitJoinPropertyDefinition(@NotNull LSFJoinPropertyDefinition o) {
        LSFPropertyExprObject propertyExprObject = o.getPropertyExprObject();
        if(propertyExprObject != null) {
            LSFPropertyCalcStatement propertyCalcStatement = propertyExprObject.getPropertyCalcStatement();
            if (propertyCalcStatement != null) {
                LSFExpressionUnfriendlyPD expressionUnfriendlyPD = propertyCalcStatement.getExpressionUnfriendlyPD();
                if (expressionUnfriendlyPD != null) {
                    LSFGroupPropertyDefinition groupPropertyDefinition = expressionUnfriendlyPD.getGroupPropertyDefinition();
                    if (groupPropertyDefinition != null) {
                        LSFNonEmptyPropertyExpressionList leftPropertyExpressionList = groupPropertyDefinition.getGroupPropertyBy().getNonEmptyPropertyExpressionList();
                        if (leftPropertyExpressionList != null) {
                            List<LSFClassSet> leftClassList = new ArrayList<>();
                            List<LSFClassSet> rightClassList = new ArrayList<>();

                            for (LSFPropertyExpression propertyExpression : leftPropertyExpressionList.getPropertyExpressionList()) {
                                leftClassList.add(LSFExClassSet.fromEx(propertyExpression.resolveValueClass(false)));
                            }

                            LSFPropertyExpressionList propertyExpressionList = o.getPropertyExpressionList();
                            if (propertyExpressionList != null) {
                                LSFNonEmptyPropertyExpressionList rightPropertyExpressionList = propertyExpressionList.getNonEmptyPropertyExpressionList();
                                if (rightPropertyExpressionList != null) {
                                    for(LSFPropertyExpression propertyExpression : rightPropertyExpressionList.getPropertyExpressionList()) {
                                        rightClassList.add(LSFExClassSet.fromEx(propertyExpression.resolveValueClass(false)));
                                    }
                                }
                            }

                            if(!isCompatible(leftClassList, rightClassList)) {
                                addTypeMismatchError(o, leftClassList, rightClassList);
                            }
                        }
                    }
                }
            }
        }
    }

    private boolean isCompatible(List<LSFClassSet> leftClassList, List<LSFClassSet> rightClassList) {
        boolean compatible = leftClassList.size() == rightClassList.size();
        if(compatible) {
            for (int i = 0; i < leftClassList.size(); i++) {
                LSFClassSet leftClass = leftClassList.get(i);
                LSFClassSet rightClass = rightClassList.get(i);
                if (leftClass != null && rightClass != null && !leftClass.isCompatible(rightClass)) {
                    compatible = false;
                    break;
                }
            }
        }
        return compatible;
    }

    private void addTypeMismatchError(LSFJoinPropertyDefinition o, List<LSFClassSet> leftClassList, List<LSFClassSet> rightClassList) {
        addUnderscoredErrorWithResolving(o, "Type mismatch. Expected params: " +
                leftClassList.stream().map(lsfClassSet -> lsfClassSet != null ? lsfClassSet.getCanonicalName() : null).collect(Collectors.joining(", ")) + "; got: " +
                rightClassList.stream().map(lsfClassSet -> lsfClassSet != null ? lsfClassSet.getCanonicalName() : null).collect(Collectors.joining(", "))); // uses resolving
    }

    @Override
    public void visitInputActionPropertyDefinitionBody(@NotNull LSFInputActionPropertyDefinitionBody o) {
        if (LSFPsiImplUtil.isMultipleInput(o)) {
            LSFClassSet classSet = o.resolveClass();
            if (classSet != null && !(classSet instanceof FileClass)) {
                PsiElement multiKeyword = o.getNode().findChildByType(LSFTypes.MULTI).getPsi();
                addUnderscoredError(multiKeyword, "INPUT MULTI is currently supported only for file-based input types");
            }
        }

        if (isChange(o))
            checkInputChange(o.getPropertyExpression(), o.getClassOrExpression() != null ? o.getClassOrExpression().getPropertyExpression() : null);

        // Many if-blocks and null checks is needed to add an error in the right place
        LSFListWhereInputProps listWhereInputProps = o.getListWhereInputProps();
        if (listWhereInputProps != null) {
            LSFListInputProp listInputProp = listWhereInputProps.getListInputProp();
            if (listInputProp != null) {
                if (listInputProp.getListActionDefinitionBody() != null) {
                    LSFParamDeclare paramDeclare = o.getParamDeclare();
                    if (paramDeclare != null) {
                        LSFClassSet classSet = paramDeclare.resolveClass();
                        if (classSet != null && !(classSet instanceof DataClass)) {
                            LSFClassOrExpression nextSiblingOfType = PsiTreeUtil.getNextSiblingOfType(paramDeclare, LSFClassOrExpression.class);
                            if (nextSiblingOfType != null)
                                addUnderscoredError(paramDeclare, nextSiblingOfType.getTextRange(), "Action in LIST can only be used for built-in types");
                        }
                    }
                }
            }
        }
    }

    @Override
    public void visitEditFormDeclaration(@NotNull LSFEditFormDeclaration o) {
        visitEditOrListFormDeclaration(o, o.getObjectUsage(), o.getCustomClassUsage());
    }

    @Override
    public void visitListFormDeclaration(@NotNull LSFListFormDeclaration o) {
        visitEditOrListFormDeclaration(o, o.getObjectUsage(), o.getCustomClassUsage());
    }

    private void visitEditOrListFormDeclaration(PsiElement o, LSFObjectUsage objectUsage, LSFCustomClassUsage customClassUsage) {
        if(objectUsage != null) {
            LSFObjectDeclaration objectUsageDecl = objectUsage.resolveDecl();
            if(objectUsageDecl != null) {
                LSFClassSet leftClass = LSFPsiImplUtil.resolveClass(customClassUsage);
                LSFClassSet rightClass = objectUsageDecl.resolveClass();
                if (leftClass != null && rightClass != null && !leftClass.haveCommonChildren(rightClass, null)) {
                    addWarningAnnotation(o, String.format("Type mismatch: can't cast %s to %s", leftClass, rightClass));
                }
            }
        }
    }

    private static final List<String> supportedMapTileProviders = Arrays.asList("openStreetMap", "google", "yandex", "twoGis");
    @Override
    public void visitMapOptions(@NotNull LSFMapOptions o) {
        super.visitMapOptions(o);
        String option = o.getFirstChild().getText();
        if (!supportedMapTileProviders.contains(LSFStringUtils.unquoteLiteral(option))) {
            addUnderscoredError(o, format("%s is not supported map option definition, use one of: %s", option, supportedMapTileProviders));
        }
    }

    @Override
    public void visitJsStringUsage(@NotNull LSFJsStringUsage o) {
        if (o.getParent().getChildren().length > 1) {
            String text = o.getFirstChild().getText();
            PsiElement lastChild = o.getParent().getLastChild();
            if (lastChild.getText().length() > 2 && (text.contains(".js") || text.contains(".css")))
                addUnderscoredError(lastChild, "Calling '.js' or '.css' file should not have arguments");
        }
        super.visitJsStringUsage(o);
    }

    @Override
    public void visitPredefinedFormPropertyName(@NotNull LSFPredefinedFormPropertyName o) {
        @Nullable LSFPredefinedAddPropertyName predefinedAdd = o.getPredefinedAddPropertyName();
        @Nullable LSFExplicitPropClass explicitPropClass = o.getExplicitPropClass();
        if (predefinedAdd != null && !isInMetaDecl(predefinedAdd)) {
            if (predefinedAdd.getPredefinedNewPropertyName() != null && (explicitPropClass == null || isAbstractClass(LSFPsiImplUtil.resolveClass(explicitPropClass.getClassName())))) {
                @Nullable LSFFormMappedNamePropertiesList formMappedNamePropertiesList = PsiTreeUtil.getParentOfType(o, LSFFormMappedNamePropertiesList.class);
                if (formMappedNamePropertiesList != null) {
                    @Nullable LSFObjectUsageList objectUsageList = formMappedNamePropertiesList.getObjectUsageList();
                    if (objectUsageList != null) {
                        LSFNonEmptyObjectUsageList nonEmptyObjectUsageList = objectUsageList.getNonEmptyObjectUsageList();
                        if (nonEmptyObjectUsageList != null) {
                            for (LSFObjectUsage objectUsage : nonEmptyObjectUsageList.getObjectUsageList()) {
                                if (isAbstractClass(objectUsage.resolveClass())) {
                                    addUnderscoredError(o, o.getText() + " for ABSTRACT class is not supported");
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private boolean isAbstractClass(LSFClassSet classSet) {
        if (classSet instanceof CustomClassSet) {
            Set<LSFClassDeclaration> classes = ((CustomClassSet) classSet).getClasses();
            if (classes.size() == 1) {
                LSFClassDeclaration cls = classes.iterator().next();
                if (cls instanceof LSFClassDeclImpl && ((LSFClassDeclImpl) cls).getAbstractLiteral() != null) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public void visitSeekObjectActionPropertyDefinitionBody(@NotNull LSFSeekObjectActionPropertyDefinitionBody o) {
        super.visitSeekObjectActionPropertyDefinitionBody(o);
        PsiElement firstChild = o.getFirstChild();
        if (firstChild != null) {
            checkSeekAppliedForm(o, firstChild, firstChild.getText());
        }
    }

    private void checkSeekAppliedForm(@NotNull LSFSeekObjectActionPropertyDefinitionBody seekBody, @NotNull PsiElement seekKeyword, @NotNull String actionKeyword) {
        if(PsiTreeUtil.getParentOfType(seekBody, LSFDialogActionPropertyDefinitionBody.class, true) == null) {
            LSFFormDeclaration seekFormDecl = seekBody.resolveFormDecl();
            FormContext appliedFormContext = PsiTreeUtil.getParentOfType(seekBody, FormContext.class, true);
            if (seekFormDecl != null && appliedFormContext != null) {
                LSFFormDeclaration appliedFormDecl = appliedFormContext.resolveFormDecl();
                if (appliedFormDecl != null && !seekFormDecl.equals(appliedFormDecl)) {
                    addUnderscoredError(seekKeyword, format("%s for form '%s' will be ignored in form '%s'",
                            actionKeyword, seekFormDecl.getDeclName(), appliedFormDecl.getDeclName()));
                }
            }
        }
    }
}
