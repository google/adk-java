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

import org.codehaus.groovy.ast.ASTNode;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.ModuleNode;
import org.codehaus.groovy.control.CompilePhase;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.transform.ASTTransformation;
import org.codehaus.groovy.transform.GroovyASTTransformation;

/**
 * Groovy global AST transformation that enables a concise builder DSL for ADK and Google GenAI
 * classes, rewriting calls such as {@code LlmAgent { name "abc" }} into {@code
 * LlmAgent.builder().tap { name "abc" }.build()}.
 */
@GroovyASTTransformation(phase = CompilePhase.CANONICALIZATION)
public class AdkBuilderASTTransformation implements ASTTransformation {

  @Override
  public void visit(ASTNode[] nodes, SourceUnit source) {
    if (source == null || source.getAST() == null) {
      return;
    }

    ModuleNode module = source.getAST();
    ClassLoader classLoader = source.getClassLoader();
    if (classLoader == null) {
      classLoader = Thread.currentThread().getContextClassLoader();
    }
    if (classLoader == null) {
      classLoader = AdkBuilderASTTransformation.class.getClassLoader();
    }

    BuilderClassResolver resolver = new BuilderClassResolver(module, classLoader);
    AdkBuilderExpressionTransformer transformer =
        new AdkBuilderExpressionTransformer(source, resolver);

    for (ClassNode classNode : module.getClasses()) {
      transformer.visitClass(classNode);
    }
  }
}
