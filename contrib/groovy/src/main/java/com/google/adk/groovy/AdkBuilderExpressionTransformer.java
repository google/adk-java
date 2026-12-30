/*
 * Copyright 2026 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.adk.groovy;

import com.google.adk.groovy.BuilderClassResolver.BuilderSpec;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import org.codehaus.groovy.ast.ClassCodeExpressionTransformer;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.FieldNode;
import org.codehaus.groovy.ast.Parameter;
import org.codehaus.groovy.ast.Variable;
import org.codehaus.groovy.ast.expr.ArgumentListExpression;
import org.codehaus.groovy.ast.expr.BinaryExpression;
import org.codehaus.groovy.ast.expr.ClassExpression;
import org.codehaus.groovy.ast.expr.ClosureExpression;
import org.codehaus.groovy.ast.expr.ConstructorCallExpression;
import org.codehaus.groovy.ast.expr.DeclarationExpression;
import org.codehaus.groovy.ast.expr.Expression;
import org.codehaus.groovy.ast.expr.MethodCallExpression;
import org.codehaus.groovy.ast.expr.PropertyExpression;
import org.codehaus.groovy.ast.expr.TupleExpression;
import org.codehaus.groovy.ast.expr.VariableExpression;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.syntax.Types;
import org.jspecify.annotations.Nullable;

/**
 * Rewrites Groovy builder-DSL expressions targeting ADK and Google GenAI classes into standard
 * {@code builder(...).tap(closure).build()} calls.
 */
final class AdkBuilderExpressionTransformer extends ClassCodeExpressionTransformer {

  /** Sentinel pushed on {@link #activeBuilders} for non-builder closures (e.g., callbacks). */
  private static final ClassNode NO_BUILDER = new ClassNode(Object.class);

  private final SourceUnit sourceUnit;
  private final BuilderClassResolver resolver;
  private final Deque<ClassNode> activeBuilders = new ArrayDeque<>();
  private @Nullable ClassNode enclosingClass;

  AdkBuilderExpressionTransformer(SourceUnit sourceUnit, BuilderClassResolver resolver) {
    this.sourceUnit = sourceUnit;
    this.resolver = resolver;
  }

  @Override
  protected SourceUnit getSourceUnit() {
    return sourceUnit;
  }

  @Override
  public void visitClass(ClassNode node) {
    ClassNode previousClass = this.enclosingClass;
    this.enclosingClass = node;
    try {
      super.visitClass(node);
    } finally {
      this.enclosingClass = previousClass;
    }
  }

  @Override
  public @Nullable Expression transform(@Nullable Expression exp) {
    if (exp == null) {
      return null;
    }

    // ClassCodeExpressionTransformer.transform() does not recurse into a ClosureExpression's code
    // block by default; visit it explicitly with NO_BUILDER so nested builder calls inside
    // arbitrary closures are transformed while outer builder sugar stays isolated.
    if (exp instanceof ClosureExpression closure) {
      visitClosureWithBuilder(closure, NO_BUILDER);
      return closure;
    }

    if (exp instanceof MethodCallExpression call) {
      Expression rewritten = tryTransformMethodCall(call);
      if (rewritten != null) {
        return rewritten;
      }
      return super.transform(exp);
    }

    // Never rewrite DeclarationExpression (`def x = ...`), which extends BinaryExpression.
    if (exp instanceof BinaryExpression bin && !(exp instanceof DeclarationExpression)) {
      Expression rewritten = tryTransformAssignment(bin);
      if (rewritten != null) {
        return rewritten;
      }
      return super.transform(exp);
    }

    return super.transform(exp);
  }

  private @Nullable Expression tryTransformMethodCall(MethodCallExpression call) {
    if (!(call.getArguments() instanceof TupleExpression tuple)) {
      return null;
    }
    List<Expression> args = tuple.getExpressions();
    if (args.isEmpty() || !(args.get(args.size() - 1) instanceof ClosureExpression body)) {
      return null;
    }

    String methodName = call.getMethodAsString();
    if (methodName == null || methodName.isEmpty()) {
      return null;
    }

    List<Expression> leadingArgs = args.subList(0, args.size() - 1);

    // Case A: Explicit, parameterized, or qualified builder call (e.g., `LlmAgent { ... }`,
    // `Session("s1") { ... }`, `Question.Choice { ... }`, `com.google.adk.agents.LlmAgent { ... }`).
    ClassNode targetClass = resolveExplicitBuilderTarget(call, methodName);
    if (targetClass != null) {
      BuilderSpec spec = resolver.findBuilderSpec(targetClass, leadingArgs.size());
      if (spec != null) {
        List<Expression> transformedLeadingArgs = new ArrayList<>(leadingArgs.size());
        for (Expression arg : leadingArgs) {
          transformedLeadingArgs.add(transform(arg));
        }
        visitClosureWithBuilder(body, spec.builderType());
        return createBuilderTapBuildCall(spec, transformedLeadingArgs, body, call);
      }
    }

    // Case B: Nested property-closure sugar inside an active builder closure
    // (e.g., `generateContentConfig { temperature 0.2f }`).
    ClassNode currentBuilder = activeBuilder();
    if (currentBuilder != null && call.isImplicitThis() && leadingArgs.isEmpty()) {
      BuilderSpec nestedSpec = resolver.findNestedPropertyBuilderSpec(currentBuilder, methodName);
      if (nestedSpec != null) {
        visitClosureWithBuilder(body, nestedSpec.builderType());
        Expression builtValue =
            createBuilderTapBuildCall(nestedSpec, List.of(), body, call);
        MethodCallExpression setterCall =
            new MethodCallExpression(
                new VariableExpression("this"),
                methodName,
                new ArgumentListExpression(builtValue));
        setterCall.setImplicitThis(true);
        setterCall.setSourcePosition(call);
        return setterCall;
      }
    }

    return null;
  }

  private @Nullable Expression tryTransformAssignment(BinaryExpression bin) {
    ClassNode currentBuilder = activeBuilder();
    if (currentBuilder == null || bin.getOperation().getType() != Types.ASSIGN) {
      return null;
    }
    if (!(bin.getLeftExpression() instanceof VariableExpression varExpr)) {
      return null;
    }
    if (isLocalVariableOrParameter(varExpr)) {
      return null;
    }
    String propertyName = varExpr.getName();
    if (!resolver.hasSingleArgBuilderSetter(currentBuilder, propertyName)) {
      return null;
    }

    Expression rhs = transform(bin.getRightExpression());
    MethodCallExpression setterCall =
        new MethodCallExpression(
            new VariableExpression("this"),
            propertyName,
            new ArgumentListExpression(rhs));
    setterCall.setImplicitThis(true);
    setterCall.setSourcePosition(bin);
    return setterCall;
  }

  private @Nullable ClassNode resolveExplicitBuilderTarget(
      MethodCallExpression call, String methodName) {
    if (call.isImplicitThis()) {
      if (!Character.isUpperCase(methodName.charAt(0)) || hasEnclosingMethod(methodName)) {
        return null;
      }
      return resolver.resolveSimpleName(methodName);
    }

    Expression receiver = call.getObjectExpression();
    if (receiver instanceof ClassExpression classExpr) {
      return resolver.resolveInnerClass(classExpr.getType(), methodName);
    }

    if (receiver instanceof PropertyExpression propExpr) {
      String fqcn = flattenQualifiedClassName(propExpr, methodName);
      if (fqcn != null) {
        return resolver.resolveQualifiedName(fqcn);
      }
    }

    return null;
  }

  private static @Nullable String flattenQualifiedClassName(
      PropertyExpression propExpr, String terminalName) {
    List<String> segments = new ArrayList<>();
    segments.add(terminalName);
    Expression current = propExpr;
    while (current instanceof PropertyExpression pe) {
      String prop = pe.getPropertyAsString();
      if (prop == null || prop.isEmpty()) {
        return null;
      }
      segments.add(prop);
      current = pe.getObjectExpression();
    }
    if (!(current instanceof VariableExpression rootVar)) {
      return null;
    }
    Variable accessed = rootVar.getAccessedVariable();
    if (accessed instanceof VariableExpression
        || accessed instanceof Parameter
        || accessed instanceof FieldNode) {
      return null;
    }
    segments.add(rootVar.getName());
    Collections.reverse(segments);
    return String.join(".", segments);
  }

  private boolean hasEnclosingMethod(String methodName) {
    return enclosingClass != null && !enclosingClass.getMethods(methodName).isEmpty();
  }

  private static boolean isLocalVariableOrParameter(VariableExpression varExpr) {
    Variable accessed = varExpr.getAccessedVariable();
    return accessed instanceof VariableExpression || accessed instanceof Parameter;
  }

  private @Nullable ClassNode activeBuilder() {
    ClassNode top = activeBuilders.peek();
    return (top == null || top == NO_BUILDER) ? null : top;
  }

  private void visitClosureWithBuilder(ClosureExpression closure, ClassNode builderType) {
    activeBuilders.push(builderType);
    try {
      visitClosureExpression(closure);
    } finally {
      activeBuilders.pop();
    }
  }

  private static Expression createBuilderTapBuildCall(
      BuilderSpec spec,
      List<Expression> leadingArgs,
      ClosureExpression body,
      Expression sourcePos) {
    ArgumentListExpression factoryArgs =
        leadingArgs.isEmpty()
            ? ArgumentListExpression.EMPTY_ARGUMENTS
            : new ArgumentListExpression(leadingArgs);

    Expression builderCreation;
    if (spec.usesStaticFactory()) {
      MethodCallExpression factoryCall =
          new MethodCallExpression(
              new ClassExpression(spec.targetType()), "builder", factoryArgs);
      factoryCall.setImplicitThis(false);
      factoryCall.setSourcePosition(sourcePos);
      builderCreation = factoryCall;
    } else {
      ConstructorCallExpression ctorCall =
          new ConstructorCallExpression(spec.builderType(), factoryArgs);
      ctorCall.setSourcePosition(sourcePos);
      builderCreation = ctorCall;
    }

    MethodCallExpression tapCall =
        new MethodCallExpression(builderCreation, "tap", new ArgumentListExpression(body));
    tapCall.setImplicitThis(false);
    tapCall.setSourcePosition(sourcePos);

    MethodCallExpression buildCall =
        new MethodCallExpression(tapCall, "build", ArgumentListExpression.EMPTY_ARGUMENTS);
    buildCall.setImplicitThis(false);
    buildCall.setSourcePosition(sourcePos);
    return buildCall;
  }
}
